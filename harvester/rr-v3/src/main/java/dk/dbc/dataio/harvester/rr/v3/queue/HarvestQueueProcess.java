package dk.dbc.dataio.harvester.rr.v3.queue;

import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueRepository.LockedBatch;
import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueRepository.LockedRecord;
import dk.dbc.dataio.harvester.types.HarvesterException;
import dk.dbc.dataio.harvester.types.WorkerKey.Priority;
import dk.dbc.rawrepo.dto.RecordIdDTO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.stream.Collectors;

/**
 * Turns the pending records of one harvester config into jobs, one batch at a time.
 * <p>
 * A batch holds one transaction on the harvest queue from start to end. It locks pending records
 * of the highest priority that has any, hands them to the batch work, which fetches them and
 * creates their jobs, and completes the records whose jobs were all created before it commits. The
 * commit releases the locks, so a record is in at most one batch at a time, and its next fetch
 * follows the creation of its previous job.
 * </p>
 * <p>
 * Before every data file upload and job creation the work checks the fence, which runs
 * {@code SELECT 1} in the batch's transaction. The check fails when the database has ended the
 * session, and with it the locks, so the batch stops before it creates another job.
 * </p>
 * <p>
 * Every batch reports the duration of its lock statement, holds its records in the rows in flight
 * until it has committed or rolled back, and reports locks found lost.
 * </p>
 */
public class HarvestQueueProcess {
    private static final Logger LOGGER = LoggerFactory.getLogger(HarvestQueueProcess.class);

    private final long configId;
    private final DataSource dataSource;
    private final HarvestQueueRepository repository;
    private final IntSupplier batchSize;
    private final HarvestQueueMetrics.Recorder metrics;

    /**
     * Creates the processing of the harvest queue of a harvester config.
     *
     * @param configId   id of the harvester config
     * @param dataSource non-XA data source of the harvest queue
     * @param repository harvest queue statements
     * @param batchSize  read before every batch, the maximum number of records it locks
     * @param metrics    metrics of the config
     */
    public HarvestQueueProcess(long configId, DataSource dataSource, HarvestQueueRepository repository,
                               IntSupplier batchSize, HarvestQueueMetrics.Recorder metrics) {
        this.configId = configId;
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.repository = Objects.requireNonNull(repository, "repository");
        this.batchSize = Objects.requireNonNull(batchSize, "batchSize");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
    }

    /**
     * Runs batches until one locks no record.
     *
     * @param work      fetches the records of a batch and creates their jobs
     * @param keepGoing checked before every batch, the run ends when it returns false
     * @return number of records completed
     * @throws SQLException       on failure of the harvest queue database
     * @throws HarvesterException when a batch could not create its jobs, after the records whose
     *                            jobs were created have been completed
     */
    public int run(BatchWork work, BooleanSupplier keepGoing) throws SQLException, HarvesterException {
        int completed = 0;
        while (keepGoing.getAsBoolean()) {
            OptionalInt batchCompleted = runBatch(work);
            if (batchCompleted.isEmpty()) {
                break;
            }
            completed += batchCompleted.getAsInt();
        }
        return completed;
    }

    private OptionalInt runBatch(BatchWork work) throws SQLException, HarvesterException {
        HarvesterException failure = null;
        int completed;
        Priority heldPriority = null;
        int held = 0;
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                long lockStart = System.nanoTime();
                Optional<LockedBatch> batch = repository.lockHighestPriority(connection, configId, batchSize.getAsInt());
                metrics.lockDuration(Duration.ofNanos(System.nanoTime() - lockStart));
                if (batch.isEmpty()) {
                    connection.rollback();
                    return OptionalInt.empty();
                }
                heldPriority = batch.get().priority();
                held = batch.get().records().size();
                metrics.rowsLocked(heldPriority, held);
                Map<RecordIdDTO, LockedRecord> locked = batch.get().records().stream()
                        .collect(Collectors.toMap(LockedRecord::recordId, Function.identity(),
                                (first, second) -> first, LinkedHashMap::new));
                List<RecordIdDTO> done;
                try {
                    done = work.process(List.copyOf(locked.keySet()), () -> checkSession(connection));
                } catch (PartialBatchException e) {
                    if (e.getCause() instanceof LocksLostException) {
                        metrics.locksLost(e.jobsCreated() > 0);
                    }
                    done = e.completed();
                    failure = e;
                }
                List<LockedRecord> toComplete = done.stream().map(locked::get).filter(Objects::nonNull).toList();
                if (toComplete.isEmpty()) {
                    connection.rollback();
                    completed = 0;
                } else {
                    completed = repository.complete(connection, configId, toComplete);
                    connection.commit();
                }
                LOGGER.info("Batch of {} {} records for config {} completed {}",
                        locked.size(), batch.get().priority(), configId, completed);
            } catch (SQLException | RuntimeException e) {
                // Work that fails before it creates a job may throw the fence's exception as it is
                if (e instanceof LocksLostException) {
                    metrics.locksLost(false);
                }
                if (failure != null) {
                    e.addSuppressed(failure);
                }
                rollback(connection, e);
                throw e;
            }
        } finally {
            if (heldPriority != null) {
                metrics.rowsReleased(heldPriority, held);
            }
        }
        if (failure != null) {
            throw failure;
        }
        return OptionalInt.of(completed);
    }

    private static void checkSession(Connection connection) throws HarvesterException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("SELECT 1");
        } catch (SQLException e) {
            throw new LocksLostException("The batch transaction is gone, its locks may be released", e);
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
     * Fetches the records of a batch and creates their jobs.
     */
    @FunctionalInterface
    public interface BatchWork {
        /**
         * Fetches the given records and creates their jobs, checking the fence before every data
         * file upload and job creation.
         *
         * @param recordIds locked records
         * @param fence     fails when the batch's locks may have been released
         * @return records whose jobs were all created, or that need no job
         * @throws PartialBatchException when a job could not be created, holding the records
         *                               whose jobs were all created before that
         * @throws HarvesterException    on any other failure, no job created
         */
        List<RecordIdDTO> process(List<RecordIdDTO> recordIds, Fence fence) throws HarvesterException;
    }
}
