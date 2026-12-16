package dk.dbc.dataio.harvester.rr.v3;

import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueProcess;
import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueIngest;
import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueIngest.QueueSource;
import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueRepository;
import dk.dbc.dataio.harvester.types.RRV3HarvesterConfig;
import dk.dbc.dataio.harvester.types.SubmitterFilter;
import dk.dbc.dataio.harvester.types.WorkerKey.Priority;
import dk.dbc.dataio.harvester.utils.rawrepo.RawRepo3Connector;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import jakarta.ejb.DependsOn;
import jakarta.ejb.EJB;
import jakarta.ejb.ScheduleExpression;
import jakarta.ejb.Singleton;
import jakarta.ejb.Startup;
import jakarta.ejb.Timeout;
import jakarta.ejb.TimerConfig;
import jakarta.ejb.TimerService;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Starts the work of every enabled rr-v3 harvester config, every 5 seconds.
 * <p>
 * Every tick reloads the configs and then starts, per config, each of three kinds of run that
 * the config has none of in progress on this instance:
 * </p>
 * <ul>
 *     <li>the harvest queue ingest, which moves rows from the rawrepo queues of the config into
 *     the harvest queue</li>
 *     <li>the harvest queue processing, which takes batches from the harvest queue and creates
 *     their jobs</li>
 *     <li>the next harvest task of the config in the task repository, only while the config has
 *     no pending high priority records</li>
 * </ul>
 * <p>
 * The queue runs continue until they find no more work, until their config is disabled, or until
 * the instance shuts down. A config whose queue run failed is held back for 30 seconds before its
 * next run of that kind. A failed harvest task run is started again on the next tick.
 * </p>
 * <p>
 * Harvest tasks wait for the high priority records of their config, because job-store partitions
 * the jobs of a sink and submitter in the order they were created. A rerun job created just
 * before the job of a high priority record would hold that job back. A record counts as pending
 * until its jobs are created, so a harvest task waits until those jobs exist. A harvest task run
 * that is already going when high priority records arrive runs to its end.
 * </p>
 */
@Singleton
@Startup
@DependsOn({"TaskRepoDatabaseMigrator", "HarvestQueueDatabaseMigrator", "FlowStoreServiceConnectorBean"})
public class ScheduledHarvestBean {
    private static final Logger LOGGER = LoggerFactory.getLogger(ScheduledHarvestBean.class);
    private static final Duration QUEUE_RETRY_DELAY = Duration.ofSeconds(30);

    @Resource(lookup = "jdbc/dataio/harvester/local-queue")
    DataSource dataSource;

    @Resource
    TimerService timerService;

    @EJB
    HarvesterConfigurationBean configs;

    @EJB
    HarvestQueueIngestRunner ingestRunner;

    @EJB
    HarvestQueueProcessRunner processRunner;

    @EJB
    HarvestTaskRunner taskRunner;

    @Inject
    @ConfigProperty(name = "INGEST_BATCH_SIZE", defaultValue = "10000")
    int ingestBatchSize;

    @Inject
    @ConfigProperty(name = "INGEST_PENDING_LIMIT", defaultValue = "2000000")
    int ingestPendingLimit;

    @Inject
    @ConfigProperty(name = "INGEST_RECHECK_INTERVAL", defaultValue = "PT10S")
    Duration ingestRecheckInterval;

    final ConfigRuns ingestRuns = new ConfigRuns("Harvest queue ingest", QUEUE_RETRY_DELAY);
    final ConfigRuns processRuns = new ConfigRuns("Harvest queue processing", QUEUE_RETRY_DELAY);
    final ConfigRuns taskRuns = new ConfigRuns("Harvest task", Duration.ZERO);

    HarvestQueueRepository repository = new HarvestQueueRepository();
    // Kept across runs, as each holds the last pending count per priority, so a new run does not
    // count again before the recheck interval has passed.
    private final Map<Long, HarvestQueueIngest> ingests = new HashMap<>();
    private final Map<ConnectorKey, QueueSource> queueSources = new HashMap<>();
    private volatile Map<Long, RRV3HarvesterConfig> activeConfigs = Map.of();
    private volatile boolean stopping;

    @PostConstruct
    public void start() {
        ScheduleExpression everyFiveSeconds = new ScheduleExpression().second("*/5").minute("*").hour("*");
        TimerConfig timerConfig = new TimerConfig();
        timerConfig.setPersistent(false);
        timerService.createCalendarTimer(everyFiveSeconds, timerConfig);
    }

    @PreDestroy
    public void stop() {
        stopping = true;
    }

    /**
     * Reloads the configs, collects the runs that have ended and starts the runs every active
     * config is missing.
     */
    @Timeout
    public void scheduleHarvests() {
        Instant now = Instant.now();
        try {
            configs.reload();
        } catch (RuntimeException e) {
            LOGGER.error("Unable to reload the harvester configs", e);
        }
        ingestRuns.collectEnded(now);
        processRuns.collectEnded(now);
        taskRuns.collectEnded(now);
        List<RRV3HarvesterConfig> active = configs.get();
        activeConfigs = active.stream()
                .collect(Collectors.toUnmodifiableMap(RRV3HarvesterConfig::getId, Function.identity()));
        for (RRV3HarvesterConfig config : active) {
            if (ingestRuns.mayStart(config.getId(), now)) {
                try {
                    ingestRuns.started(config.getId(), startIngest(config));
                } catch (SQLException | RuntimeException e) {
                    ingestRuns.failedToStart(config.getId(), now, e);
                }
            }
            if (processRuns.mayStart(config.getId(), now)) {
                try {
                    processRuns.started(config.getId(), startProcessing(config));
                } catch (SQLException | RuntimeException e) {
                    processRuns.failedToStart(config.getId(), now, e);
                }
            }
            if (taskRuns.mayStart(config.getId(), now)) {
                try {
                    if (!hasPendingHighPriorityRecords(config.getId())) {
                        taskRuns.started(config.getId(), taskRunner.run(config));
                    }
                } catch (SQLException | RuntimeException e) {
                    taskRuns.failedToStart(config.getId(), now, e);
                }
            }
        }
    }

    /**
     * Tells whether the config has high priority records in the harvest queue, including records
     * a batch has locked and not yet completed.
     *
     * @param configId id of the harvester config
     * @return true if at least one such record is pending
     * @throws SQLException on failure of the harvest queue database
     */
    boolean hasPendingHighPriorityRecords(long configId) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                return repository.countPending(connection, configId, Priority.HIGH, 1) > 0;
            } finally {
                connection.rollback();
            }
        }
    }

    /**
     * Creates the source of a rawrepo queue.
     *
     * @param resource  JNDI name of the rawrepo data source
     * @param workerKey rawrepo consumer id of the queue
     * @return source that dequeues from the queue
     */
    QueueSource queueSource(String resource, String workerKey) {
        return new RawRepo3Connector(resource, workerKey)::dequeue;
    }

    private Future<Integer> startIngest(RRV3HarvesterConfig config) throws SQLException {
        long configId = config.getId();
        RRV3HarvesterConfig.Content content = config.getContent();
        HarvestQueueIngest ingest = ingests.computeIfAbsent(configId, id -> new HarvestQueueIngest(id, dataSource,
                repository, new HarvestQueueIngest.Settings(ingestBatchSize, ingestPendingLimit, ingestRecheckInterval),
                Clock.systemUTC()));
        List<Priority> priorities = content.priorities();
        List<String> workerKeys = content.workerKeys();
        Map<Priority, QueueSource> sources = new EnumMap<>(Priority.class);
        for (int i = 0; i < priorities.size(); i++) {
            sources.put(priorities.get(i), queueSources.computeIfAbsent(
                    new ConnectorKey(content.getResource(), workerKeys.get(i)),
                    key -> queueSource(key.resource(), key.workerKey())));
        }
        return ingestRunner.run(content.getId(), ingest, sources, submitterSkip(content),
                () -> !stopping && activeConfigs.containsKey(configId));
    }

    private Future<Integer> startProcessing(RRV3HarvesterConfig config) throws SQLException {
        long configId = config.getId();
        Supplier<RRV3HarvesterConfig> current = () -> activeConfigs.getOrDefault(configId, config);
        HarvestQueueProcess processing = new HarvestQueueProcess(configId, dataSource, repository,
                () -> current.get().getContent().getBatchSize());
        return processRunner.run(config.getContent().getId(), current, processing,
                () -> !stopping && activeConfigs.containsKey(configId));
    }

    private static Predicate<Integer> submitterSkip(RRV3HarvesterConfig.Content content) {
        SubmitterFilter submitterFilter = content.getSubmitterFilter();
        if (submitterFilter == null) {
            return agencyId -> false;
        }
        return submitterFilter::shouldSkip;
    }

    private record ConnectorKey(String resource, String workerKey) {
    }
}
