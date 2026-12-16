package dk.dbc.dataio.harvester.rr.v3.queue;

import dk.dbc.commons.testcontainers.postgres.DBCPostgreSQLContainer;
import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueRepository.LockedBatch;
import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueRepository.LockedRecord;
import dk.dbc.dataio.harvester.task.TaskRepoDatabaseMigrator;
import dk.dbc.dataio.harvester.types.WorkerKey.Priority;
import dk.dbc.rawrepo.dto.RecordIdDTO;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HarvestQueueRepositoryIT {
    private static final DBCPostgreSQLContainer PG = startContainer();
    private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool();
    private static final long CONFIG = 42;
    private static final long OTHER_CONFIG = 43;
    private static final RecordIdDTO X = new RecordIdDTO("x", 870970);
    private static final RecordIdDTO Y = new RecordIdDTO("y", 870970);
    private static final RecordIdDTO Z = new RecordIdDTO("z", 191919);
    private static final RecordIdDTO W = new RecordIdDTO("w", 716300);
    private static final Instant T0 = Instant.parse("2026-12-01T10:00:00Z");

    private final HarvestQueueRepository repository = new HarvestQueueRepository();

    @BeforeAll
    static void migrate() {
        new TaskRepoDatabaseMigrator(PG.datasource()).migrate();
        new HarvestQueueDatabaseMigrator(PG.datasource()).migrate();
    }

    @AfterAll
    static void stopExecutor() {
        EXECUTOR.shutdownNow();
    }

    @BeforeEach
    void clearTables() throws SQLException {
        try (Connection connection = PG.createConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("TRUNCATE harvest_record, harvest_lock");
        }
    }

    @Test
    void migrationRunsNextToTaskRepositoryTables() throws SQLException {
        new HarvestQueueDatabaseMigrator(PG.datasource()).migrate();

        assertThat("task repository table", count("task"), is(0L));
        try (Connection connection = PG.createConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT version FROM harvest_queue_version WHERE success ORDER BY installed_rank")) {
            List<String> versions = new ArrayList<>();
            while (rs.next()) {
                versions.add(rs.getString(1));
            }
            assertThat("applied versions", versions, contains("0", "1"));
        }
    }

    @Test
    void ingestMergesRowsOfOneRecordAcrossQueues() throws SQLException {
        assertThat("distinct records", ingest(Priority.LOW, T0.plusSeconds(10), X, X), is(1));
        assertThat("already pending", ingest(Priority.HIGH, T0.plusSeconds(30), X), is(0));

        Row row = read(CONFIG, X);
        assertThat("priority", row.priority(), is(1));
        assertThat("first queued", row.firstQueued(), is(T0.plusSeconds(10)));
        assertThat("seq", row.seq(), is(2L));
    }

    @Test
    void ingestKeepsHighestPriorityOfPendingRecord() throws SQLException {
        ingest(Priority.HIGH, T0, X);
        ingest(Priority.LOW, T0.plusSeconds(1), X);

        assertThat(read(CONFIG, X).priority(), is(1));
    }

    @Test
    void ingestKeepsOldestIngestTimeOfPendingRecord() throws SQLException {
        ingest(Priority.LOW, T0.plusSeconds(10), X);
        ingest(Priority.LOW, T0, X);

        assertThat(read(CONFIG, X).firstQueued(), is(T0));
    }

    @Test
    void lockTakesOldestFirst() throws SQLException {
        ingest(Priority.LOW, T0.plusSeconds(2), X);
        ingest(Priority.LOW, T0.plusSeconds(1), Y);
        ingest(Priority.LOW, T0, Z);
        try (Connection batch = transaction()) {
            assertThat(ids(repository.lock(batch, CONFIG, Priority.LOW, 2)), contains(Z, Y));
        }
    }

    @Test
    void lockSkipsRecordsInAnotherBatch() throws SQLException {
        ingest(Priority.LOW, T0, X);
        ingest(Priority.LOW, T0.plusSeconds(1), Y);
        ingest(Priority.LOW, T0.plusSeconds(2), Z);
        try (Connection batchA = transaction();
             Connection batchB = transaction()) {
            assertThat("batch A", ids(repository.lock(batchA, CONFIG, Priority.LOW, 2)), contains(X, Y));
            assertThat("batch B", ids(repository.lock(batchB, CONFIG, Priority.LOW, 2)), contains(Z));
        }
    }

    @Test
    void closingConnectionReleasesLocks() throws SQLException {
        ingest(Priority.LOW, T0, X);
        try (Connection batchA = transaction();
             Connection batchB = transaction()) {
            assertThat("batch A", ids(repository.lock(batchA, CONFIG, Priority.LOW, 10)), contains(X));
            assertThat("batch B while A is open", repository.lock(batchB, CONFIG, Priority.LOW, 10), is(empty()));
        }
        try (Connection batchC = transaction()) {
            assertThat("batch C", ids(repository.lock(batchC, CONFIG, Priority.LOW, 10)), contains(X));
        }
    }

    @Test
    void lockHighestPriorityNeverMixesPriorities() throws SQLException {
        ingest(Priority.LOW, T0, X);
        ingest(Priority.LOW, T0.plusSeconds(1), Y);
        ingest(Priority.HIGH, T0.plusSeconds(2), Z);
        try (Connection batchA = transaction();
             Connection batchB = transaction();
             Connection batchC = transaction()) {
            LockedBatch high = repository.lockHighestPriority(batchA, CONFIG, 10).orElseThrow();
            assertThat("first batch priority", high.priority(), is(Priority.HIGH));
            assertThat("first batch records", ids(high.records()), contains(Z));

            LockedBatch low = repository.lockHighestPriority(batchB, CONFIG, 10).orElseThrow();
            assertThat("second batch priority", low.priority(), is(Priority.LOW));
            assertThat("second batch records", ids(low.records()), contains(X, Y));

            assertThat("nothing left", repository.lockHighestPriority(batchC, CONFIG, 10).isEmpty(), is(true));
        }
    }

    @Test
    void recordQueuedDuringBatchStaysPending() throws SQLException {
        ingest(Priority.LOW, T0, X, Y);
        try (Connection batch = transaction()) {
            List<LockedRecord> locked = repository.lock(batch, CONFIG, Priority.LOW, 10);

            // Fails with a lock timeout if ingest waits for the batch
            ingest(Priority.HIGH, T0.plusSeconds(5), X);

            int deleted = repository.complete(batch, CONFIG, locked);
            batch.commit();
            assertThat("records deleted", deleted, is(1));
        }
        assertThat("Y deleted", read(CONFIG, Y), is(nullValue()));
        Row x = read(CONFIG, X);
        assertThat("X first queued", x.firstQueued(), is(T0));
        assertThat("X priority", x.priority(), is(1));
        assertThat("lock rows left", count("harvest_lock"), is(1L));
        try (Connection next = transaction()) {
            assertThat("next batch takes X", ids(repository.lock(next, CONFIG, Priority.HIGH, 10)), contains(X));
        }
    }

    @Test
    void completeDeletesRecord() throws SQLException {
        ingest(Priority.MEDIUM, T0, X);
        completeAll(CONFIG, Priority.MEDIUM);

        assertThat("record rows", count("harvest_record"), is(0L));
        assertThat("lock rows", count("harvest_lock"), is(0L));
        try (Connection batch = transaction()) {
            assertThat("nothing to lock", repository.lock(batch, CONFIG, Priority.MEDIUM, 10), is(empty()));
        }
    }

    @Test
    void ingestDuringCompleteLeavesRecordPending() throws Exception {
        ingest(Priority.LOW, T0, X);
        try (Connection batch = transaction();
             Connection ingest = transaction()) {
            List<LockedRecord> locked = repository.lock(batch, CONFIG, Priority.LOW, 10);
            assertThat("deleted", repository.complete(batch, CONFIG, locked), is(1));
            Future<Integer> changed = inBackground(ingest,
                    () -> repository.ingest(ingest, CONFIG, Priority.HIGH, T0.plusSeconds(5), List.of(X)));
            batch.commit();
            assertThat("ingested", changed.get(10, TimeUnit.SECONDS), is(1));
            ingest.commit();
        }
        Row x = read(CONFIG, X);
        assertThat("first queued", x.firstQueued(), is(T0.plusSeconds(5)));
        assertThat("seq", x.seq(), is(1L));
        assertLockable(X);
    }

    @Test
    void completeWaitsForConcurrentIngestAndLeavesRecordPending() throws Exception {
        ingest(Priority.LOW, T0, X);
        try (Connection batch = transaction();
             Connection ingest = transaction()) {
            List<LockedRecord> locked = repository.lock(batch, CONFIG, Priority.LOW, 10);
            repository.ingest(ingest, CONFIG, Priority.HIGH, T0.plusSeconds(5), List.of(X));
            Future<Integer> deleted = inBackground(batch, () -> repository.complete(batch, CONFIG, locked));
            ingest.commit();
            assertThat("deleted", deleted.get(10, TimeUnit.SECONDS), is(0));
            batch.commit();
        }
        assertThat("pending", read(CONFIG, X), is(notNullValue()));
        assertLockable(X);
    }

    @Test
    void configsAreIsolated() throws SQLException {
        ingest(CONFIG, Priority.LOW, T0, X, Y);
        ingest(OTHER_CONFIG, Priority.LOW, T0, X, Y);
        try (Connection batch = transaction();
             Connection otherBatch = transaction()) {
            assertThat("lock in config", ids(repository.lock(batch, CONFIG, Priority.LOW, 2)), contains(X, Y));
            assertThat("lock in other config",
                    ids(repository.lock(otherBatch, OTHER_CONFIG, Priority.LOW, 2)), contains(X, Y));
        }

        completeAll(CONFIG, Priority.LOW);
        assertThat("config deleted", read(CONFIG, X), is(nullValue()));
        assertThat("other config kept", read(OTHER_CONFIG, X), is(notNullValue()));
        assertThat("other config lock rows kept", count("harvest_lock"), is(2L));
    }

    @Test
    void countPendingStopsAtLimitAndCountsPerConfigAndPriority() throws SQLException {
        ingest(Priority.LOW, T0, X, Y, Z);
        ingest(Priority.HIGH, T0, W);
        ingest(OTHER_CONFIG, Priority.LOW, T0, X, Y);
        try (Connection connection = transaction()) {
            assertThat("stopped at limit", repository.countPending(connection, CONFIG, Priority.LOW, 2), is(2));
            assertThat("below limit", repository.countPending(connection, CONFIG, Priority.LOW, 10), is(3));
            assertThat("other priority", repository.countPending(connection, CONFIG, Priority.HIGH, 10), is(1));
            assertThat("other config", repository.countPending(connection, OTHER_CONFIG, Priority.LOW, 10), is(2));
            assertThat("nothing pending", repository.countPending(connection, CONFIG, Priority.MEDIUM, 10), is(0));
        }
    }

    @Test
    void ingestCountsTheRecordsThatBecamePending() throws SQLException {
        ingest(Priority.LOW, T0, X);

        assertThat("one new, one pending", ingest(Priority.LOW, T0, X, Y), is(1));
        completeAll(CONFIG, Priority.LOW);
        assertThat("pending again after completion", ingest(Priority.LOW, T0, X), is(1));
    }

    @Test
    void oldestPendingIsPerConfigAndPriority() throws SQLException {
        ingest(Priority.LOW, T0.plusSeconds(20), X);
        ingest(Priority.LOW, T0.plusSeconds(10), Y);
        ingest(Priority.HIGH, T0, Z);
        ingest(OTHER_CONFIG, Priority.LOW, T0, W);
        try (Connection connection = transaction()) {
            assertThat("oldest low", repository.oldestPending(connection, CONFIG, Priority.LOW),
                    is(Optional.of(T0.plusSeconds(10))));
            assertThat("oldest high", repository.oldestPending(connection, CONFIG, Priority.HIGH), is(Optional.of(T0)));
            assertThat("nothing pending", repository.oldestPending(connection, CONFIG, Priority.MEDIUM),
                    is(Optional.empty()));
        }
    }

    @Test
    void methodsRejectAutocommitConnection() throws SQLException {
        try (Connection connection = PG.createConnection()) {
            assertThrows(IllegalStateException.class,
                    () -> repository.ingest(connection, CONFIG, Priority.LOW, T0, List.of(X)));
            assertThrows(IllegalStateException.class,
                    () -> repository.lock(connection, CONFIG, Priority.LOW, 10));
            assertThrows(IllegalStateException.class,
                    () -> repository.complete(connection, CONFIG, List.of()));
            assertThrows(IllegalStateException.class,
                    () -> repository.countPending(connection, CONFIG, Priority.LOW, 10));
            assertThrows(IllegalStateException.class,
                    () -> repository.oldestPending(connection, CONFIG, Priority.LOW));
        }
    }

    /*
     * Probabilistic: it cannot prove the absence of deadlocks, but a broken lock order makes it
     * fail with SQLState 40P01 on most runs.
     */
    @Test
    void concurrentIngestAndCompleteDoNotDeadlock() throws Exception {
        List<RecordIdDTO> keys = IntStream.range(0, 50).mapToObj(i -> new RecordIdDTO("k" + i, 870970)).toList();
        List<RecordIdDTO> reversed = keys.reversed();
        int rounds = 20;
        CyclicBarrier start = new CyclicBarrier(3);
        List<Future<Void>> workers = new ArrayList<>();
        for (List<RecordIdDTO> order : List.of(keys, reversed)) {
            workers.add(EXECUTOR.submit(() -> {
                start.await();
                for (int round = 0; round < rounds; round++) {
                    ingest(Priority.LOW, T0.plusSeconds(round), order.toArray(RecordIdDTO[]::new));
                }
                return null;
            }));
        }
        workers.add(EXECUTOR.submit(() -> {
            start.await();
            for (int round = 0; round < rounds; round++) {
                try (Connection batch = transaction()) {
                    List<LockedRecord> locked = repository.lock(batch, CONFIG, Priority.LOW, 50).reversed();
                    repository.complete(batch, CONFIG, locked);
                    batch.commit();
                }
            }
            return null;
        }));
        for (Future<Void> worker : workers) {
            worker.get(60, TimeUnit.SECONDS);
        }
    }

    private int ingest(Priority priority, Instant ingested, RecordIdDTO... recordIds) throws SQLException {
        return ingest(CONFIG, priority, ingested, recordIds);
    }

    private int ingest(long configId, Priority priority, Instant ingested, RecordIdDTO... recordIds)
            throws SQLException {
        try (Connection connection = transaction()) {
            int changed = repository.ingest(connection, configId, priority, ingested, List.of(recordIds));
            connection.commit();
            return changed;
        }
    }

    private void completeAll(long configId, Priority priority) throws SQLException {
        try (Connection batch = transaction()) {
            repository.complete(batch, configId, repository.lock(batch, configId, priority, 1000));
            batch.commit();
        }
    }

    private void assertLockable(RecordIdDTO recordId) throws SQLException {
        try (Connection batch = transaction()) {
            assertThat("lockable", ids(repository.lockHighestPriority(batch, CONFIG, 10).orElseThrow().records()),
                    contains(recordId));
        }
    }

    /**
     * Runs the task on another thread and returns once the given connection waits for a lock.
     */
    private static <T> Future<T> inBackground(Connection connection, Callable<T> task) throws Exception {
        int pid = backendPid(connection);
        Future<T> future = EXECUTOR.submit(task);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!waitsForLock(pid)) {
            if (future.isDone() || System.nanoTime() > deadline) {
                throw new AssertionError("Task did not wait for a lock");
            }
            Thread.sleep(10);
        }
        return future;
    }

    private static int backendPid(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT pg_backend_pid()")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static boolean waitsForLock(int pid) throws SQLException {
        try (Connection connection = PG.createConnection();
             PreparedStatement select = connection.prepareStatement(
                     "SELECT count(*) FROM pg_stat_activity WHERE pid = ? AND wait_event_type = 'Lock'")) {
            select.setInt(1, pid);
            try (ResultSet rs = select.executeQuery()) {
                rs.next();
                return rs.getInt(1) > 0;
            }
        }
    }

    private static List<RecordIdDTO> ids(List<LockedRecord> records) {
        return records.stream().map(LockedRecord::recordId).toList();
    }

    /**
     * Opens a connection with autocommit off and a lock timeout, so a test that waits for a lock
     * it should not wait for fails fast with SQLState 55P03 instead of hanging.
     */
    private static Connection transaction() throws SQLException {
        Connection connection = PG.createConnection();
        try (Statement statement = connection.createStatement()) {
            statement.execute("SET lock_timeout = '5s'");
        }
        connection.setAutoCommit(false);
        return connection;
    }

    private static Row read(long configId, RecordIdDTO recordId) throws SQLException {
        try (Connection connection = PG.createConnection();
             PreparedStatement select = connection.prepareStatement(
                     "SELECT priority, first_queued, seq FROM harvest_record"
                             + " WHERE config_id = ? AND bib_id = ? AND agency_id = ?")) {
            select.setLong(1, configId);
            select.setString(2, recordId.getBibliographicRecordId());
            select.setInt(3, recordId.getAgencyId());
            try (ResultSet rs = select.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new Row(rs.getInt(1), rs.getTimestamp(2).toInstant(), rs.getLong(3));
            }
        }
    }

    private static long count(String table) throws SQLException {
        try (Connection connection = PG.createConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT count(*) FROM " + table)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static DBCPostgreSQLContainer startContainer() {
        DBCPostgreSQLContainer container = new DBCPostgreSQLContainer();
        container.start();
        return container;
    }

    private record Row(int priority, Instant firstQueued, long seq) {
    }
}
