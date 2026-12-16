package dk.dbc.dataio.harvester.rr.v3.queue;

import dk.dbc.dataio.harvester.types.WorkerKey.Priority;
import dk.dbc.rawrepo.dto.RecordIdDTO;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Moves rows from the rawrepo queues of one harvester config into its pending records.
 * <p>
 * A run tries the priorities high, medium and low in that order and ingests one batch from the
 * first queue that has rows, then starts again from high, so a high row waits for at most one
 * ingest batch of a lower priority. The run ends when a whole pass over the priorities takes no
 * rows, or when the caller tells it to stop.
 * </p>
 * <p>
 * Each ingest batch commits the tasks database before the rawrepo transaction of its queue
 * commits. The two are separate transactions without XA, and the order makes delivery at least
 * once. A failure before the tasks commit rolls both back. A failure after it leaves the records
 * pending and rolls back rawrepo, so a later run ingests the rows again and the upsert merges
 * them into the pending records. Either way the rows stay in rawrepo until they are pending.
 * </p>
 * <p>
 * A priority is held back while it has {@link Settings#pendingLimit()} pending records. The
 * instance counts the pending records of a priority in the tasks database at most once per recheck
 * interval, the count stopping at the limit. Between counts it holds the priority back once the
 * last count plus the records it has ingested since reaches the limit. That sum overstates the
 * pending records, since merged and completed records are not subtracted, and it leaves out what
 * other harvester instances ingest, so the pending records of a priority can exceed the limit by
 * what the instances ingest within one interval. Keep one instance per config across runs. An
 * instance is not safe for concurrent runs.
 * </p>
 * <p>
 * Each count also reads the oldest ingest time of the priority. The last count and that time can
 * be read from any thread, for the metrics of the config.
 * </p>
 */
public class HarvestQueueIngest {
    private static final List<Priority> HIGHEST_PRIORITY_FIRST = List.of(Priority.HIGH, Priority.MEDIUM, Priority.LOW);

    private final long configId;
    private final DataSource dataSource;
    private final HarvestQueueRepository repository;
    private final Settings settings;
    private final Clock clock;
    private final HarvestQueueMetrics.Recorder metrics;
    private final Map<Priority, LastCount> lastCounts = new ConcurrentHashMap<>();

    /**
     * Creates the ingest of one harvester config.
     *
     * @param configId   id of the harvester config
     * @param dataSource non-XA data source of the harvester tasks database
     * @param repository repository of the pending records
     * @param settings   ingest settings
     * @param clock      clock giving the ingest time and the time of the counts
     * @param metrics    metrics of the config
     */
    public HarvestQueueIngest(long configId, DataSource dataSource, HarvestQueueRepository repository,
                              Settings settings, Clock clock, HarvestQueueMetrics.Recorder metrics) {
        this.configId = configId;
        this.dataSource = dataSource;
        this.repository = repository;
        this.settings = settings;
        this.clock = clock;
        this.metrics = metrics;
    }

    /**
     * Returns the last count of the pending records of a priority, which stops at the pending
     * limit.
     *
     * @param priority priority of the records
     * @return last count, or empty if the priority has not been counted yet
     */
    public OptionalInt pending(Priority priority) {
        LastCount lastCount = lastCounts.get(priority);
        return lastCount == null ? OptionalInt.empty() : OptionalInt.of(lastCount.pending);
    }

    /**
     * Returns the oldest ingest time of the pending records of a priority, read with the last
     * count.
     *
     * @param priority priority of the records
     * @return oldest ingest time, or empty if nothing was pending or the priority has not been
     * counted yet
     */
    public Optional<Instant> oldestPending(Priority priority) {
        LastCount lastCount = lastCounts.get(priority);
        return lastCount == null ? Optional.empty() : Optional.ofNullable(lastCount.oldest);
    }

    /**
     * Ingests rows until a whole pass over the priorities takes none.
     *
     * @param sources       rawrepo queue of each priority the config reads
     * @param submitterSkip true for an agency whose records the config does not harvest
     * @param keepGoing     checked before every dequeue, the run ends when it returns false
     * @return number of rows taken from rawrepo
     * @throws SQLException on failure of the tasks database or of a rawrepo queue
     */
    public int run(Map<Priority, QueueSource> sources, Predicate<Integer> submitterSkip, BooleanSupplier keepGoing)
            throws SQLException {
        int taken = 0;
        boolean tookRows = true;
        while (tookRows) {
            tookRows = false;
            for (Priority priority : HIGHEST_PRIORITY_FIRST) {
                QueueSource source = sources.get(priority);
                if (source == null) {
                    continue;
                }
                if (!keepGoing.getAsBoolean()) {
                    return taken;
                }
                if (!mayIngest(priority)) {
                    continue;
                }
                int rows = ingestBatch(priority, source, submitterSkip);
                if (rows > 0) {
                    taken += rows;
                    tookRows = true;
                    break;
                }
            }
        }
        return taken;
    }

    private int ingestBatch(Priority priority, QueueSource source, Predicate<Integer> submitterSkip)
            throws SQLException {
        // A RawRepo3Connector rolls back and returns 0 when the consumer throws, without passing
        // the exception on, so the consumer keeps it in an array, as a lambda cannot assign a
        // local variable, and it is thrown once dequeue returns.
        Exception[] failure = new Exception[1];
        int rows = source.dequeue(settings.batchSize(), recordIds -> {
            List<RecordIdDTO> kept = recordIds.stream()
                    .filter(recordId -> !submitterSkip.test(recordId.getAgencyId()))
                    .toList();
            try {
                int added = store(priority, kept);
                lastCounts.get(priority).addIngested((int) kept.stream().distinct().count());
                metrics.merged(priority, kept.size() - added);
            } catch (SQLException | RuntimeException e) {
                failure[0] = e;
                throw new IllegalStateException("Ingest into the tasks database failed", e);
            }
        });
        if (failure[0] instanceof SQLException e) {
            throw e;
        }
        if (failure[0] instanceof RuntimeException e) {
            throw e;
        }
        return rows;
    }

    private int store(Priority priority, List<RecordIdDTO> recordIds) throws SQLException {
        if (recordIds.isEmpty()) {
            return 0;
        }
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                int added = repository.ingest(connection, configId, priority, clock.instant(), recordIds);
                connection.commit();
                return added;
            } catch (SQLException | RuntimeException e) {
                rollback(connection, e);
                throw e;
            }
        }
    }

    private boolean mayIngest(Priority priority) throws SQLException {
        LastCount lastCount = lastCounts.get(priority);
        Instant now = clock.instant();
        if (lastCount == null || lastCount.isDue(now, settings.recheckInterval())) {
            lastCount = count(priority, now);
            lastCounts.put(priority, lastCount);
        }
        return lastCount.pending + lastCount.ingestedSince < settings.pendingLimit();
    }

    private LastCount count(Priority priority, Instant now) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                return new LastCount(repository.countPending(connection, configId, priority, settings.pendingLimit()),
                        repository.oldestPending(connection, configId, priority).orElse(null), now);
            } finally {
                connection.rollback();
            }
        }
    }

    private static void rollback(Connection connection, Exception cause) {
        try {
            connection.rollback();
        } catch (SQLException e) {
            cause.addSuppressed(e);
        }
    }

    /**
     * Takes rows from one rawrepo queue.
     */
    @FunctionalInterface
    public interface QueueSource {
        /**
         * Takes up to limit rows in one transaction and passes their record ids to the consumer.
         * The transaction commits when the consumer returns and rolls back when it throws.
         *
         * @param limit    maximum number of rows to take
         * @param consumer receives the record ids of the rows taken, not called when there are none
         * @return number of rows taken, 0 when there were none or the consumer threw
         * @throws SQLException on database failure
         */
        int dequeue(int limit, Consumer<List<RecordIdDTO>> consumer) throws SQLException;
    }

    /**
     * Holds the ingest settings.
     *
     * @param batchSize       maximum number of rows per rawrepo dequeue
     * @param pendingLimit    number of pending records per priority at which ingest holds it back
     * @param recheckInterval shortest time between two counts of a held back priority
     */
    public record Settings(int batchSize, int pendingLimit, Duration recheckInterval) {
    }

    /**
     * Holds the last count of the pending records of one priority, their oldest ingest time, when
     * the count ran, and the records
     * this instance has ingested for the priority since. {@code mayIngest} puts one in place for a
     * priority before its first ingest batch and replaces it with a new count once the recheck
     * interval has passed. The records ingested since are committed before they are added, so the
     * new count includes those still pending, and starting again from 0 counts none of them twice.
     */
    private static final class LastCount {
        private final int pending;
        // null when nothing was pending
        private final Instant oldest;
        private final Instant countedAt;
        private long ingestedSince;

        private LastCount(int pending, Instant oldest, Instant countedAt) {
            this.pending = pending;
            this.oldest = oldest;
            this.countedAt = countedAt;
        }

        private void addIngested(int records) {
            ingestedSince += records;
        }

        /**
         * Tells whether the recheck interval has passed since the count, counting the moment it
         * ends as passed.
         */
        private boolean isDue(Instant now, Duration recheckInterval) {
            return now.compareTo(countedAt.plus(recheckInterval)) >= 0;
        }
    }
}
