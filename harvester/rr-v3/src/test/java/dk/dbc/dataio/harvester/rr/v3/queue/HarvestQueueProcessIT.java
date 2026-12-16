package dk.dbc.dataio.harvester.rr.v3.queue;

import dk.dbc.commons.testcontainers.postgres.DBCPostgreSQLContainer;
import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueProcess.BatchWork;
import dk.dbc.dataio.harvester.task.TaskRepoDatabaseMigrator;
import dk.dbc.dataio.harvester.types.HarvesterException;
import dk.dbc.dataio.harvester.types.WorkerKey.Priority;
import dk.dbc.rawrepo.dto.RecordIdDTO;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class HarvestQueueProcessIT {
    private static final DBCPostgreSQLContainer PG = startContainer();
    private static final long CONFIG = 42;
    private static final Instant T0 = Instant.parse("2026-12-01T10:00:00Z");

    private final HarvestQueueRepository repository = new HarvestQueueRepository();
    private final List<List<String>> batches = new ArrayList<>();
    private final HarvestQueueMetrics.Recorder metrics = mock(HarvestQueueMetrics.Recorder.class);

    @BeforeAll
    static void migrate() {
        new TaskRepoDatabaseMigrator(PG.datasource()).migrate();
        new HarvestQueueDatabaseMigrator(PG.datasource()).migrate();
    }

    @BeforeEach
    void clearTables() throws SQLException {
        try (Connection connection = PG.createConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("TRUNCATE harvest_record, harvest_lock");
        }
    }

    @Test
    void highIsProcessedBeforeMediumAndLow() throws SQLException {
        ingest(Priority.LOW, id("l1"));
        ingest(Priority.MEDIUM, id("m1"));
        ingest(Priority.HIGH, id("h1"), id("h2"));

        int completed = processing(10).run(completingAll(), () -> true);

        assertThat("completed", completed, is(4));
        assertThat("batches", batches, contains(List.of("h1", "h2"), List.of("m1"), List.of("l1")));
        assertThat("pending", pendingBibIds(), is(empty()));
    }

    @Test
    void returnedRecordsAreCompletedAndTheOthersStayPending() throws SQLException {
        ingest(Priority.LOW, id("a"), id("b"), id("c"));

        int completed = processing(10).run(completing("a", "c"), batchesAllowed(1));

        assertThat("completed", completed, is(2));
        assertThat("pending", pendingBibIds(), contains("b"));
    }

    @Test
    void recordQueuedAgainDuringTheBatchStaysPending() throws SQLException {
        ingest(Priority.LOW, id("a"), id("b"));
        BatchWork work = (recordIds, fence) -> {
            record(recordIds);
            ingestOrFail(Priority.LOW, id("a"));
            return recordIds;
        };

        int completed = processing(10).run(work, batchesAllowed(1));

        assertThat("completed", completed, is(1));
        assertThat("pending", pendingBibIds(), contains("a"));
    }

    @Test
    void nothingReturnedRollsBackAndReleasesTheLocks() throws SQLException {
        ingest(Priority.LOW, id("a"), id("b"));

        int completed = processing(10).run(completing(), batchesAllowed(1));
        int completedNext = processing(10).run(completingAll(), () -> true);

        assertThat("completed", completed, is(0));
        assertThat("completed by the next run", completedNext, is(2));
        assertThat("batches", batches, contains(List.of("a", "b"), List.of("a", "b")));
    }

    @Test
    void partialFailureCompletesTheCreatedRecordsAndThenThrows() throws SQLException {
        ingest(Priority.LOW, id("a"), id("b"));
        BatchWork work = (recordIds, fence) -> {
            record(recordIds);
            throw new PartialBatchException(new HarvesterException("job-store unavailable"), List.of(id("a")), 1);
        };

        assertThrows(PartialBatchException.class, () -> processing(10).run(work, () -> true));

        assertThat("pending", pendingBibIds(), contains("b"));
    }

    @Test
    void otherFailureRollsBackEveryRecord() throws SQLException {
        ingest(Priority.LOW, id("a"), id("b"));
        BatchWork work = (recordIds, fence) -> {
            throw new HarvesterException("tmp file unavailable");
        };

        assertThrows(HarvesterException.class, () -> processing(10).run(work, () -> true));

        assertThat("pending", pendingBibIds(), containsInAnyOrder("a", "b"));
    }

    @Test
    void fenceFailsOnceTheDatabaseHasEndedTheBatchSession() throws SQLException {
        ingest(Priority.LOW, id("a"));
        BatchWork work = (recordIds, fence) -> {
            fence.check();
            terminateIdleInTransactionSessions();
            fence.check();
            return recordIds;
        };

        assertThrows(HarvesterException.class, () -> processing(10).run(work, () -> true));

        assertThat("pending", pendingBibIds(), contains("a"));
        assertThat("lockable by the next batch", processing(10).run(completingAll(), () -> true), is(1));
        verify(metrics).locksLost(false);
    }

    @Test
    void lockedRowsAreHeldUntilTheBatchEnds() throws SQLException {
        ingest(Priority.LOW, id("a"), id("b"), id("c"));

        processing(10).run(checkingHeld(recordIds -> recordIds.subList(0, 1)), batchesAllowed(1));
        verify(metrics).rowsReleased(Priority.LOW, 3);
        clearInvocations(metrics);
        processing(10).run(checkingHeld(recordIds -> List.of()), batchesAllowed(1));
        verify(metrics).rowsReleased(Priority.LOW, 2);
        clearInvocations(metrics);
        assertThrows(HarvesterException.class, () -> processing(10).run(checkingHeld(recordIds -> {
            throw new HarvesterException("tmp file unavailable");
        }), batchesAllowed(1)));
        verify(metrics).rowsReleased(Priority.LOW, 2);
    }

    @Test
    void everyLockStatementIsTimed() throws SQLException {
        ingest(Priority.LOW, id("a"));

        processing(10).run(completingAll(), () -> true);

        verify(metrics, times(2)).lockDuration(any(Duration.class));
    }

    @Test
    void locksLostAfterAJobAreCounted() throws SQLException {
        ingest(Priority.LOW, id("a"));

        assertThrows(Exception.class, () -> processing(10).run(losingLocksAfterJobs(1), () -> true));

        verify(metrics).locksLost(true);
        verify(metrics, never()).locksLost(false);
    }

    @Test
    void locksLostBeforeAnyJobAreCountedApart() throws SQLException {
        ingest(Priority.LOW, id("a"));

        assertThrows(Exception.class, () -> processing(10).run(losingLocksAfterJobs(0), () -> true));

        verify(metrics).locksLost(false);
        verify(metrics, never()).locksLost(true);
    }

    @Test
    void otherFailureCountsNoLostLocks() throws SQLException {
        ingest(Priority.LOW, id("a"));
        BatchWork work = (recordIds, fence) -> {
            throw new PartialBatchException(new HarvesterException("job-store unavailable"), List.of(), 1);
        };

        assertThrows(PartialBatchException.class, () -> processing(10).run(work, () -> true));

        verify(metrics, never()).locksLost(anyBoolean());
    }

    @Test
    void returnedRecordThatWasNotLockedIsIgnored() throws SQLException {
        ingest(Priority.LOW, id("a"));
        BatchWork work = (recordIds, fence) -> {
            record(recordIds);
            List<RecordIdDTO> done = new ArrayList<>(recordIds);
            done.add(id("x"));
            return done;
        };

        int completed = processing(10).run(work, batchesAllowed(1));

        assertThat("completed", completed, is(1));
        assertThat("pending", pendingBibIds(), is(empty()));
    }

    @Test
    void runStopsBeforeTheNextBatchWhenToldTo() throws SQLException {
        ingest(Priority.LOW, id("a"));

        int completed = processing(10).run(completingAll(), () -> false);

        assertThat("completed", completed, is(0));
        assertThat("batches", batches, is(empty()));
    }

    private HarvestQueueProcess processing(int batchSize) {
        return new HarvestQueueProcess(CONFIG, PG.datasource(), repository, () -> batchSize, metrics);
    }

    /**
     * Returns work that checks that its records are counted as locked and not yet released, and
     * then returns what the given function returns for them.
     */
    private BatchWork checkingHeld(UnaryOperator<List<RecordIdDTO>> result) {
        return (recordIds, fence) -> {
            verify(metrics).rowsLocked(Priority.LOW, recordIds.size());
            verify(metrics, never()).rowsReleased(any(), anyInt());
            return result.apply(recordIds);
        };
    }

    /**
     * Returns work that passes the fence, loses the batch's session and then fails the fence, as
     * HarvestOperation does, reporting the given number of jobs created before.
     */
    private static BatchWork losingLocksAfterJobs(int jobsCreated) {
        return (recordIds, fence) -> {
            fence.check();
            terminateIdleInTransactionSessions();
            try {
                fence.check();
            } catch (LocksLostException e) {
                throw new PartialBatchException(e, List.of(), jobsCreated);
            }
            return recordIds;
        };
    }

    private BatchWork completingAll() {
        return (recordIds, fence) -> {
            record(recordIds);
            return recordIds;
        };
    }

    private BatchWork completing(String... bibIds) {
        List<String> completed = List.of(bibIds);
        return (recordIds, fence) -> {
            record(recordIds);
            return recordIds.stream().filter(recordId -> completed.contains(recordId.getBibliographicRecordId())).toList();
        };
    }

    private void record(List<RecordIdDTO> recordIds) {
        batches.add(recordIds.stream().map(RecordIdDTO::getBibliographicRecordId).toList());
    }

    private static BooleanSupplier batchesAllowed(int count) {
        AtomicInteger left = new AtomicInteger(count);
        return () -> left.getAndDecrement() > 0;
    }

    private void ingest(Priority priority, RecordIdDTO... recordIds) throws SQLException {
        try (Connection connection = PG.createConnection()) {
            connection.setAutoCommit(false);
            repository.ingest(connection, CONFIG, priority, T0, List.of(recordIds));
            connection.commit();
        }
    }

    private void ingestOrFail(Priority priority, RecordIdDTO... recordIds) {
        try {
            ingest(priority, recordIds);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Terminates the batch's session, which is the only one idle in a transaction, and waits up
     * to 5 seconds for it to exit.
     */
    private static void terminateIdleInTransactionSessions() {
        try (Connection connection = PG.createConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT pg_terminate_backend(pid, 5000) FROM pg_stat_activity"
                     + " WHERE state = 'idle in transaction' AND pid <> pg_backend_pid()")) {
            List<Boolean> terminated = new ArrayList<>();
            while (rs.next()) {
                terminated.add(rs.getBoolean(1));
            }
            assertThat("sessions terminated", terminated, contains(true));
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> pendingBibIds() throws SQLException {
        try (Connection connection = PG.createConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT bib_id FROM harvest_record ORDER BY bib_id")) {
            List<String> bibIds = new ArrayList<>();
            while (rs.next()) {
                bibIds.add(rs.getString(1));
            }
            return bibIds;
        }
    }

    private static RecordIdDTO id(String bibId) {
        return new RecordIdDTO(bibId, 870970);
    }

    private static DBCPostgreSQLContainer startContainer() {
        DBCPostgreSQLContainer container = new DBCPostgreSQLContainer();
        container.start();
        return container;
    }
}
