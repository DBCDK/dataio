package dk.dbc.dataio.harvester.rr.v3;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

/**
 * Keeps track of the runs of one kind that the harvest schedule has started, at most one per
 * harvester config, and holds a config back for a delay after its run failed.
 * <p>
 * The runs of one kind take at most one thread per config on the EJB container's thread pool.
 * The Dockerfile of the harvester sizes that pool on this bound.
 * </p>
 * <p>
 * Not thread safe. {@link ScheduledHarvestBean} uses it only from its timeout method.
 * </p>
 */
class ConfigRuns {
    private static final Logger LOGGER = LoggerFactory.getLogger(ConfigRuns.class);

    private final String name;
    private final Duration retryDelay;
    private final Map<Long, Future<Integer>> runs = new HashMap<>();
    private final Map<Long, Instant> retryAfter = new HashMap<>();

    /**
     * Creates a tracker with no runs.
     *
     * @param name       what the runs do, for the log
     * @param retryDelay time a config is held back after its run failed
     */
    ConfigRuns(String name, Duration retryDelay) {
        this.name = name;
        this.retryDelay = retryDelay;
    }

    /**
     * Forgets the runs that have ended, logs their results and holds back the configs whose run
     * failed.
     *
     * @param now current time
     */
    void collectEnded(Instant now) {
        Iterator<Map.Entry<Long, Future<Integer>>> iterator = runs.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Long, Future<Integer>> run = iterator.next();
            if (!run.getValue().isDone()) {
                continue;
            }
            iterator.remove();
            try {
                int count = run.getValue().get();
                if (count > 0) {
                    LOGGER.info("{} for config {} handled {} records", name, run.getKey(), count);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException e) {
                LOGGER.error("{} for config {} failed", name, run.getKey(), e.getCause());
                retryAfter.put(run.getKey(), now.plus(retryDelay));
            }
        }
    }

    /**
     * Tells whether a run may start for the config, which is when it has none in progress and is
     * not held back after a failure.
     *
     * @param configId id of the harvester config
     * @param now      current time
     * @return true if a run may start
     */
    boolean mayStart(long configId, Instant now) {
        return !runs.containsKey(configId) && !now.isBefore(retryAfter.getOrDefault(configId, Instant.MIN));
    }

    /**
     * Tells whether the config has a run in progress, as far as the last collection of ended runs
     * knows.
     *
     * @param configId id of the harvester config
     * @return true if a run of the config is in progress
     */
    boolean running(long configId) {
        return runs.containsKey(configId);
    }

    /**
     * Records the run started for the config.
     *
     * @param configId id of the harvester config
     * @param run      result of the run
     */
    void started(long configId, Future<Integer> run) {
        runs.put(configId, run);
    }

    /**
     * Logs a run that could not be started and holds its config back.
     *
     * @param configId id of the harvester config
     * @param now      current time
     * @param cause    why the run could not be started
     */
    void failedToStart(long configId, Instant now, Exception cause) {
        LOGGER.error("Unable to start {} for config {}", name, configId, cause);
        retryAfter.put(configId, now.plus(retryDelay));
    }
}
