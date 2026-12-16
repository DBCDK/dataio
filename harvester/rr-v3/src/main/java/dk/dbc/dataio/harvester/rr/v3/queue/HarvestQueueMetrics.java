package dk.dbc.dataio.harvester.rr.v3.queue;

import dk.dbc.dataio.harvester.types.WorkerKey.Priority;
import org.eclipse.microprofile.metrics.Metadata;
import org.eclipse.microprofile.metrics.MetricRegistry;
import org.eclipse.microprofile.metrics.MetricUnits;
import org.eclipse.microprofile.metrics.Tag;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Holds the metrics of the harvest queue, tagged with the name of the harvester config.
 * <p>
 * The pending records and the age of the oldest come from the database. Every harvester instance
 * reports the same values, so they are read with the maximum over the instances. The merged rows,
 * the rows in flight, the lock duration and the lost locks are counted by each instance for its own
 * work, so they are summed.
 * </p>
 * <p>
 * Only the age and the lock duration have a unit, because the exporter appends a metric's unit to
 * its name. The config tag assumes that config names are unique.
 * </p>
 */
public final class HarvestQueueMetrics {
    public static final Metadata PENDING = Metadata.builder()
            .withName("dataio_harvester_rr_v3_queue_pending")
            .withDescription("Pending records, counted up to the ingest pending limit").build();
    public static final Metadata OLDEST_AGE = Metadata.builder()
            .withName("dataio_harvester_rr_v3_queue_oldest_age")
            .withDescription("Time since the ingest of the oldest pending record")
            .withUnit(MetricUnits.SECONDS).build();
    public static final Metadata MERGED = Metadata.builder()
            .withName("dataio_harvester_rr_v3_queue_merged")
            .withDescription("Rows taken from rawrepo that were merged into a pending record").build();
    public static final Metadata ROWS_IN_FLIGHT = Metadata.builder()
            .withName("dataio_harvester_rr_v3_queue_rows_in_flight")
            .withDescription("Records the batches of this instance hold locked").build();
    public static final Metadata LOCK_DURATION = Metadata.builder()
            .withName("dataio_harvester_rr_v3_queue_lock_duration")
            .withDescription("Duration of the statement that locks the records of a batch")
            .withUnit(MetricUnits.NANOSECONDS).build();
    public static final Metadata LOCKS_LOST = Metadata.builder()
            .withName("dataio_harvester_rr_v3_queue_locks_lost")
            .withDescription("Batches whose locks were found lost, after_job when a job of the batch was created first")
            .build();

    private static final Set<String> GAUGES = Set.of(
            PENDING.getName(), OLDEST_AGE.getName(), ROWS_IN_FLIGHT.getName());

    private final MetricRegistry registry;
    private final Clock clock;
    private final Map<String, Map<Priority, AtomicInteger>> rowsInFlight = new ConcurrentHashMap<>();

    /**
     * Creates the metrics in the given registry.
     *
     * @param registry registry of the application metrics
     * @param clock    clock the age of the oldest pending record is measured with
     */
    public HarvestQueueMetrics(MetricRegistry registry, Clock clock) {
        this.registry = registry;
        this.clock = clock;
    }

    /**
     * Returns a recorder of the metrics of one harvester config.
     *
     * @param name name of the harvester config, the value of its config tag
     * @return recorder that tags what it records with the name
     */
    public Recorder recorderFor(String name) {
        return new Recorder(name);
    }

    /**
     * Registers the gauges of the pending records and of the age of the oldest, for each priority
     * the config reads. The gauges read the last count of the ingest, 0 until it has counted.
     *
     * @param name       name of the harvester config
     * @param ingest     ingest of the config
     * @param priorities priorities the config reads
     */
    public void registerPending(String name, HarvestQueueIngest ingest, List<Priority> priorities) {
        for (Priority priority : priorities) {
            Tag[] tags = tags(name, priority);
            registry.gauge(PENDING, () -> ingest.pending(priority).orElse(0), tags);
            registry.gauge(OLDEST_AGE, () -> ingest.oldestPending(priority)
                    .map(oldest -> Math.max(0, Duration.between(oldest, clock.instant()).toSeconds()))
                    .orElse(0L), tags);
        }
    }

    /**
     * Removes the gauges of a config, for a config that is disabled or renamed. Its counters and
     * timer stay.
     *
     * @param name name of the harvester config
     */
    public void unregister(String name) {
        rowsInFlight.remove(name);
        registry.removeMatching((id, metric) -> GAUGES.contains(id.getName())
                && name.equals(id.getTags().get("config")));
    }

    private static Tag[] tags(String name, Priority priority) {
        return new Tag[]{new Tag("config", name), new Tag("priority", priority.name().toLowerCase(Locale.ROOT))};
    }

    /**
     * Records the metrics of one harvester config, as the ingest and the batches of the config
     * report what they do.
     */
    public final class Recorder {
        private final String name;

        private Recorder(String name) {
            this.name = name;
        }

        /**
         * Counts rows taken from rawrepo that did not make a record pending, because they repeat
         * a row of the same ingest batch or a record already pending.
         *
         * @param priority priority of the rawrepo queue
         * @param rows     number of rows merged
         */
        public void merged(Priority priority, int rows) {
            if (rows > 0) {
                registry.counter(MERGED, tags(name, priority)).inc(rows);
            }
        }

        /**
         * Records the duration of one lock statement of a batch.
         *
         * @param duration duration of the statement
         */
        public void lockDuration(Duration duration) {
            registry.timer(LOCK_DURATION, new Tag("config", name)).update(duration);
        }

        /**
         * Adds records that a batch has locked to the rows in flight.
         *
         * @param priority priority of the batch
         * @param rows     number of records locked
         */
        public void rowsLocked(Priority priority, int rows) {
            inFlight(priority).addAndGet(rows);
        }

        /**
         * Removes records that a batch held from the rows in flight, once it has committed or rolled
         * back.
         *
         * @param priority priority of the batch
         * @param rows     number of records the batch held
         */
        public void rowsReleased(Priority priority, int rows) {
            inFlight(priority).addAndGet(-rows);
        }

        /**
         * Counts a batch whose locks were found lost.
         *
         * @param afterJob true if a job of the batch was created before the loss was found
         */
        public void locksLost(boolean afterJob) {
            registry.counter(LOCKS_LOST, new Tag("config", name), new Tag("after_job", String.valueOf(afterJob))).inc();
        }

        /**
         * Returns the counter of the rows in flight of the config and priority, and creates it with
         * its gauge on first use.
         * <p>
         * The counters live in the shared metrics, not in this recorder, because every process
         * run of a config gets a recorder of its own and all of them must add to the same gauge. A gauge reads its value through the supplier it was registered with, so the
         * counter is created and registered once. After {@link #unregister(String)} has removed
         * the counters and gauges of the config, the next use creates and registers them again.
         * </p>
         *
         * @param priority priority of the batch
         * @return counter the batches of the config and priority add to and subtract from
         */
        private AtomicInteger inFlight(Priority priority) {
            return rowsInFlight.computeIfAbsent(name, key -> new ConcurrentHashMap<>())
                    .computeIfAbsent(priority, key -> {
                        AtomicInteger rows = new AtomicInteger();
                        registry.gauge(ROWS_IN_FLIGHT, rows::get, tags(name, priority));
                        return rows;
                    });
        }
    }
}
