package dk.dbc.dataio.harvester.rr.v3;

import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueProcess;
import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueIngest;
import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueIngest.QueueSource;
import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueMetrics;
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
import org.eclipse.microprofile.metrics.MetricRegistry;
import org.eclipse.microprofile.metrics.annotation.RegistryType;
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
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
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
 * the instance shuts down. A config whose queue run failed or could not be started is held back
 * for 30 seconds before its next run of that kind. A harvest task run that failed or could not be
 * started is started again on the next tick.
 * </p>
 * <p>
 * Harvest tasks wait for the high priority records of their config, because job-store partitions
 * the jobs of a sink and submitter in the order they were created. A rerun job created just
 * before the job of a high priority record would hold that job back. A record counts as pending
 * until its jobs are created, so a harvest task waits until those jobs exist. A harvest task run
 * that is already going when high priority records arrive runs to its end.
 * </p>
 * <p>
 * All three kinds are {@code @Asynchronous} EJB methods and run on the EJB container's thread
 * pool. A config has at most one run of each kind at a time, so it uses at most three threads,
 * and the number of configs bounds the threads the runs take. The Dockerfile of the harvester
 * lets that pool grow with the runs, since Payara's default runs at most 16 at once, and explains
 * the settings. A run the full pool rejects counts as one that could not be started.
 * </p>
 * <p>
 * On shutdown the queue runs stop before their next ingest batch or process batch. A batch still
 * running when the instance stops is rolled back when its connection closes. Its records stay
 * pending and are fetched again, also those whose jobs it had created, and the order in which
 * record versions reach job-store holds.
 * </p>
 * <p>
 * The pending gauges of a config read the ingest kept for it, and are registered under the
 * config's name. Once a config is disabled or renamed and has no ingest or process run going, its
 * gauges are removed, so no stale value stays.
 * </p>
 * <p>
 * A process batch locks at most the config's batch size of records, capped by
 * {@code PROCESS_MAX_BATCH_SIZE}. The config is edited outside the harvester, and the cap bounds
 * how long a batch holds its transaction and locks and how large its jobs get. A batch size above
 * the cap is logged as a warning when the config's batch size goes above the cap or changes to
 * another value above it.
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
    @RegistryType(type = MetricRegistry.Type.APPLICATION)
    MetricRegistry metricRegistry;

    @Inject
    @ConfigProperty(name = "INGEST_BATCH_SIZE", defaultValue = "10000")
    int ingestBatchSize;

    @Inject
    @ConfigProperty(name = "INGEST_PENDING_LIMIT", defaultValue = "2000000")
    int ingestPendingLimit;

    @Inject
    @ConfigProperty(name = "INGEST_RECHECK_INTERVAL", defaultValue = "PT10S")
    Duration ingestRecheckInterval;

    @Inject
    @ConfigProperty(name = "PROCESS_MAX_BATCH_SIZE", defaultValue = "10000")
    int processMaxBatchSize;

    final ConfigRuns ingestRuns = new ConfigRuns("Harvest queue ingest", QUEUE_RETRY_DELAY);
    final ConfigRuns processRuns = new ConfigRuns("Harvest queue processing", QUEUE_RETRY_DELAY);
    final ConfigRuns taskRuns = new ConfigRuns("Harvest task", Duration.ZERO);

    HarvestQueueRepository repository = new HarvestQueueRepository();
    HarvestQueueMetrics queueMetrics;
    // Kept across runs, as each holds the last pending count per priority, so a new run does not
    // count again before the recheck interval has passed, and the pending gauges read it.
    private final Map<Long, KeptIngest> ingests = new HashMap<>();
    private final Map<ConnectorKey, QueueSource> queueSources = new HashMap<>();
    private final Map<Long, Integer> batchSizesAboveCap = new ConcurrentHashMap<>();
    // Replaced by a new unmodifiable map on every tick and never changed, so volatile publishes it
    // safely. https://sonarqube.dbc.dk/coding_rules?open=java%3AS3077&rule_key=java%3AS3077
    @SuppressWarnings("java:S3077")
    private volatile Map<Long, RRV3HarvesterConfig> activeConfigs = Map.of();
    private volatile boolean stopping;

    @PostConstruct
    public void start() {
        queueMetrics = new HarvestQueueMetrics(metricRegistry, Clock.systemUTC());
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
        dropStaleIngests();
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

    /**
     * Forgets the kept ingest of a config that is no longer active, or whose name changed, and
     * removes its gauges, once the config has no ingest or process run going. A
     * config still active gets a new ingest and new gauges when its next ingest run starts.
     */
    private void dropStaleIngests() {
        Iterator<Map.Entry<Long, KeptIngest>> iterator = ingests.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Long, KeptIngest> kept = iterator.next();
            long configId = kept.getKey();
            RRV3HarvesterConfig config = activeConfigs.get(configId);
            boolean stale = config == null || !kept.getValue().name().equals(config.getContent().getId());
            if (stale && !ingestRuns.running(configId) && !processRuns.running(configId)) {
                queueMetrics.unregister(kept.getValue().name());
                iterator.remove();
            }
        }
    }

    private Future<Integer> startIngest(RRV3HarvesterConfig config) throws SQLException {
        long configId = config.getId();
        RRV3HarvesterConfig.Content content = config.getContent();
        HarvestQueueIngest ingest = ingests.computeIfAbsent(configId, id -> keepIngest(id, content)).ingest();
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
                () -> processBatchSize(current.get()), queueMetrics.recorderFor(config.getContent().getId()));
        return processRunner.run(config.getContent().getId(), current, processing,
                () -> !stopping && activeConfigs.containsKey(configId));
    }

    private KeptIngest keepIngest(long configId, RRV3HarvesterConfig.Content content) {
        HarvestQueueIngest ingest = new HarvestQueueIngest(configId, dataSource, repository,
                new HarvestQueueIngest.Settings(ingestBatchSize, ingestPendingLimit, ingestRecheckInterval),
                Clock.systemUTC(), queueMetrics.recorderFor(content.getId()));
        queueMetrics.registerPending(content.getId(), ingest, content.priorities());
        return new KeptIngest(content.getId(), ingest);
    }

    /**
     * Returns the number of records a process batch of the config locks at most, which is the
     * config's batch size capped by {@code PROCESS_MAX_BATCH_SIZE}, and logs a warning when the
     * config's batch size goes above the cap or changes to another value above it.
     *
     * @param config harvester config, as it is when the batch starts
     * @return maximum number of records in the batch
     */
    int processBatchSize(RRV3HarvesterConfig config) {
        int batchSize = config.getContent().getBatchSize();
        if (batchSize <= processMaxBatchSize) {
            batchSizesAboveCap.remove(config.getId());
            return batchSize;
        }
        if (isNewBatchSizeAboveCap(config.getId(), batchSize)) {
            LOGGER.warn("Config {} has batch size {}, process batches are capped at PROCESS_MAX_BATCH_SIZE {}",
                    config.getContent().getId(), batchSize, processMaxBatchSize);
        }
        return processMaxBatchSize;
    }

    /**
     * Remembers a batch size above the cap for the config and tells whether it differs from the
     * one remembered before.
     *
     * @param configId  id of the harvester config
     * @param batchSize batch size of the config, above the cap
     * @return true if the config had no batch size above the cap before, or another one
     */
    boolean isNewBatchSizeAboveCap(long configId, int batchSize) {
        Integer previous = batchSizesAboveCap.put(configId, batchSize);
        return previous == null || previous != batchSize;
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

    /**
     * Holds the ingest kept for a config, with the name its gauges are registered under.
     */
    private record KeptIngest(String name, HarvestQueueIngest ingest) {
    }
}
