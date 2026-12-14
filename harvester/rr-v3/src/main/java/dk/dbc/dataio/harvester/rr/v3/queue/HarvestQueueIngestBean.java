package dk.dbc.dataio.harvester.rr.v3.queue;

import dk.dbc.dataio.harvester.rr.v3.HarvesterConfigurationBean;
import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueIngest.QueueSource;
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
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Starts the harvest queue ingest of every enabled rr-v3 harvester config, once a second.
 * <p>
 * Each config has at most one ingest run at a time on this instance. A run continues until a
 * whole pass over its queues takes no rows, until its config is disabled, or until the instance
 * shuts down. A config whose run failed is started
 * again after a delay.
 * </p>
 */
@Singleton
@Startup
@DependsOn("HarvestQueueDatabaseMigrator")
public class HarvestQueueIngestBean {
    private static final Logger LOGGER = LoggerFactory.getLogger(HarvestQueueIngestBean.class);
    private static final Duration RETRY_DELAY = Duration.ofSeconds(30);

    @Resource(lookup = "jdbc/dataio/harvester/local-queue")
    DataSource dataSource;

    @Resource
    TimerService timerService;

    @EJB
    HarvesterConfigurationBean configs;

    @EJB
    HarvestQueueIngestRunner runner;

    @Inject
    @ConfigProperty(name = "INGEST_BATCH_SIZE", defaultValue = "10000")
    int batchSize;

    @Inject
    @ConfigProperty(name = "INGEST_PENDING_LIMIT", defaultValue = "2000000")
    int pendingLimit;

    @Inject
    @ConfigProperty(name = "INGEST_RECHECK_INTERVAL", defaultValue = "PT10S")
    Duration recheckInterval;

    private final HarvestQueueRepository repository = new HarvestQueueRepository();
    private final Map<Long, Future<Integer>> runs = new HashMap<>();
    private final Map<Long, Instant> retryAfter = new HashMap<>();
    // Kept across runs, as each holds the last pending count per priority, so a new run does not
    // count again before the recheck interval has passed.
    private final Map<Long, HarvestQueueIngest> ingests = new HashMap<>();
    private final Map<ConnectorKey, RawRepo3Connector> connectors = new HashMap<>();
    private volatile Set<Long> activeConfigIds = Set.of();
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
     * Collects the runs that have ended and starts a run for every active config without one.
     */
    @Timeout
    public void startRuns() {
        collectEndedRuns();
        List<RRV3HarvesterConfig> active = configs.get();
        activeConfigIds = active.stream().map(RRV3HarvesterConfig::getId).collect(Collectors.toUnmodifiableSet());
        Instant now = Instant.now();
        for (RRV3HarvesterConfig config : active) {
            long configId = config.getId();
            if (runs.containsKey(configId) || now.isBefore(retryAfter.getOrDefault(configId, Instant.MIN))) {
                continue;
            }
            try {
                runs.put(configId, startRun(config));
            } catch (SQLException | RuntimeException e) {
                LOGGER.error("Unable to start harvest queue ingest for config {}", configId, e);
                retryAfter.put(configId, now.plus(RETRY_DELAY));
            }
        }
    }

    private Future<Integer> startRun(RRV3HarvesterConfig config) throws SQLException {
        long configId = config.getId();
        RRV3HarvesterConfig.Content content = config.getContent();
        HarvestQueueIngest ingest = ingests.computeIfAbsent(configId, id -> new HarvestQueueIngest(id, dataSource,
                repository, new HarvestQueueIngest.Settings(batchSize, pendingLimit, recheckInterval),
                Clock.systemUTC()));
        List<Priority> priorities = content.priorities();
        List<String> workerKeys = content.workerKeys();
        Map<Priority, QueueSource> sources = new EnumMap<>(Priority.class);
        for (int i = 0; i < priorities.size(); i++) {
            RawRepo3Connector connector = connectors.computeIfAbsent(
                    new ConnectorKey(content.getResource(), workerKeys.get(i)),
                    key -> new RawRepo3Connector(key.resource(), key.workerKey()));
            sources.put(priorities.get(i), connector::dequeue);
        }
        return runner.run(content.getId(), ingest, sources, submitterSkip(content),
                () -> !stopping && activeConfigIds.contains(configId));
    }

    private void collectEndedRuns() {
        Iterator<Map.Entry<Long, Future<Integer>>> iterator = runs.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Long, Future<Integer>> run = iterator.next();
            if (!run.getValue().isDone()) {
                continue;
            }
            iterator.remove();
            try {
                int rows = run.getValue().get();
                if (rows > 0) {
                    LOGGER.info("Harvest queue ingest for config {} took {} rows", run.getKey(), rows);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException e) {
                LOGGER.error("Harvest queue ingest for config {} failed", run.getKey(), e.getCause());
                retryAfter.put(run.getKey(), Instant.now().plus(RETRY_DELAY));
            }
        }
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
