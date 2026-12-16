package dk.dbc.dataio.harvester.rr.v3.queue;

import dk.dbc.commons.testcontainers.postgres.DBCPostgreSQLContainer;
import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueIngest.QueueSource;
import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueIngest.Settings;
import dk.dbc.dataio.harvester.task.TaskRepoDatabaseMigrator;
import dk.dbc.dataio.harvester.types.WorkerKey.Priority;
import dk.dbc.rawrepo.dto.RecordIdDTO;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class HarvestQueueIngestIT {
    private static final DBCPostgreSQLContainer PG = startContainer();
    private static final long CONFIG = 42;
    private static final Instant T0 = Instant.parse("2026-12-01T10:00:00Z");
    private static final Predicate<Integer> SKIP_NONE = agencyId -> false;
    private static final Duration RECHECK = Duration.ofSeconds(10);

    private final HarvestQueueRepository repository = new HarvestQueueRepository();
    private final MutableClock clock = new MutableClock(T0);
    private final List<Priority> dequeued = new ArrayList<>();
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
    void highIsTakenFirstAndAgainAfterEveryBatch() throws SQLException {
        FakeQueue high = new FakeQueue(Priority.HIGH);
        FakeQueue medium = new FakeQueue(Priority.MEDIUM, id("m1"), id("m2"));
        FakeQueue low = new FakeQueue(Priority.LOW, id("l1"), id("l2"));
        medium.afterFirstDequeue = () -> high.rows.add(id("h1"));

        int taken = ingest(1, 100).run(sources(high, medium, low), SKIP_NONE, () -> true);

        assertThat("rows taken", taken, is(5));
        assertThat("order of the batches", dequeued,
                contains(Priority.MEDIUM, Priority.HIGH, Priority.MEDIUM, Priority.LOW, Priority.LOW));
        assertThat("pending records", count(), is(5L));
    }

    @Test
    void runEndsWhenNoQueueHasRows() throws SQLException {
        int taken = ingest(10, 100).run(sources(new FakeQueue(Priority.HIGH), new FakeQueue(Priority.MEDIUM),
                new FakeQueue(Priority.LOW)), SKIP_NONE, () -> true);

        assertThat(taken, is(0));
    }

    @Test
    void skippedSubmittersNeverBecomePending() throws SQLException {
        FakeQueue low = new FakeQueue(Priority.LOW,
                new RecordIdDTO("a", 870970), new RecordIdDTO("b", 190002), new RecordIdDTO("c", 191919));

        int taken = ingest(10, 100).run(sources(low), agencyId -> agencyId == 190002, () -> true);

        assertThat("rows taken", taken, is(3));
        assertThat("queue drained", low.rows.size(), is(0));
        assertThat("pending records", pendingBibIds(), contains("a", "c"));
    }

    @Test
    void priorityAtPendingLimitIsHeldBackWhileOthersContinue() throws SQLException {
        FakeQueue high = new FakeQueue(Priority.HIGH, id("h1"), id("h2"), id("h3"));
        FakeQueue low = new FakeQueue(Priority.LOW, id("l1"));
        HarvestQueueIngest ingest = ingest(1, 2);

        assertThat("first run", ingest.run(sources(high, low), SKIP_NONE, () -> true), is(3));
        assertThat("high left in rawrepo", high.rows.size(), is(1));
        assertThat("low ingested", low.rows.size(), is(0));

        completeAll(Priority.HIGH);
        clock.advance(RECHECK.minusSeconds(1));
        assertThat("run before the recheck interval", ingest.run(sources(high, low), SKIP_NONE, () -> true), is(0));

        clock.advance(Duration.ofSeconds(1));
        assertThat("run after the recheck interval", ingest.run(sources(high, low), SKIP_NONE, () -> true), is(1));
        assertThat("high drained", high.rows.size(), is(0));
    }

    @Test
    void recountAfterIntervalSeesRecordsOfOtherInstances() throws SQLException {
        FakeQueue high = new FakeQueue(Priority.HIGH, id("h1"));
        HarvestQueueIngest ingest = ingest(1, 3);
        assertThat("first run", ingest.run(sources(high), SKIP_NONE, () -> true), is(1));

        ingestAsOtherInstance(Priority.HIGH, id("o1"), id("o2"));
        high.rows.add(id("h2"));
        clock.advance(RECHECK);

        assertThat("run after the recheck interval", ingest.run(sources(high), SKIP_NONE, () -> true), is(0));
        assertThat("row left in rawrepo", high.rows.size(), is(1));
    }

    @Test
    void failedTasksCommitLeavesRowsInRawrepo() {
        FakeQueue low = new FakeQueue(Priority.LOW, id("l1"));
        HarvestQueueIngest ingest = ingestWith(failingConnections(PG.datasource(),
                (method, args) -> method.getName().equals("commit"), new SQLException("Commit refused")));

        SQLException failure = assertThrows(SQLException.class,
                () -> ingest.run(sources(low), SKIP_NONE, () -> true));

        assertThat("cause", failure.getMessage(), is("Commit refused"));
        assertThat("row left in rawrepo", low.rows.size(), is(1));
    }

    @Test
    void runtimeFailureInTasksDatabaseLeavesRowsInRawrepo() {
        FakeQueue low = new FakeQueue(Priority.LOW, id("l1"));
        HarvestQueueIngest ingest = ingestWith(failingConnections(PG.datasource(),
                (method, args) -> method.getName().equals("prepareStatement")
                        && ((String) args[0]).startsWith("INSERT"),
                new IllegalStateException("Statement refused")));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> ingest.run(sources(low), SKIP_NONE, () -> true));

        assertThat("cause", failure.getMessage(), is("Statement refused"));
        assertThat("row left in rawrepo", low.rows.size(), is(1));
    }

    @Test
    void failingQueueEndsRunWithItsException() {
        QueueSource failing = (limit, consumer) -> {
            throw new SQLException("Queue unavailable");
        };

        SQLException failure = assertThrows(SQLException.class,
                () -> ingest(10, 100).run(Map.of(Priority.LOW, failing), SKIP_NONE, () -> true));

        assertThat(failure.getMessage(), is("Queue unavailable"));
    }

    @Test
    void rowsThatMakeNoRecordPendingAreCountedAsMerged() throws SQLException {
        ingestAsOtherInstance(Priority.LOW, id("x"));
        FakeQueue low = new FakeQueue(Priority.LOW, id("x"), id("y"), id("y"), new RecordIdDTO("z", 190002));

        ingest(10, 100).run(sources(low), agencyId -> agencyId == 190002, () -> true);

        verify(metrics).merged(Priority.LOW, 2);
    }

    @Test
    void lastCountAndOldestPendingCanBeRead() throws SQLException {
        ingestAsOtherInstance(Priority.HIGH, id("h1"), id("h2"));
        HarvestQueueIngest ingest = ingest(10, 100);
        assertThat("before the first count", ingest.pending(Priority.HIGH).isPresent(), is(false));

        ingest.run(sources(new FakeQueue(Priority.HIGH), new FakeQueue(Priority.LOW)), SKIP_NONE, () -> true);

        assertThat("high pending", ingest.pending(Priority.HIGH).getAsInt(), is(2));
        assertThat("high oldest", ingest.oldestPending(Priority.HIGH), is(Optional.of(T0)));
        assertThat("low pending", ingest.pending(Priority.LOW).getAsInt(), is(0));
        assertThat("low oldest", ingest.oldestPending(Priority.LOW), is(Optional.empty()));
        assertThat("medium not read", ingest.pending(Priority.MEDIUM).isPresent(), is(false));
    }

    @Test
    void runStopsBeforeNextDequeueWhenToldTo() throws SQLException {
        FakeQueue low = new FakeQueue(Priority.LOW, id("l1"), id("l2"), id("l3"));
        AtomicInteger checks = new AtomicInteger();

        int taken = ingest(1, 100).run(sources(low), SKIP_NONE, () -> checks.incrementAndGet() <= 2);

        assertThat("rows taken", taken, is(2));
        assertThat("row left in rawrepo", low.rows.size(), is(1));
    }

    private HarvestQueueIngest ingest(int batchSize, int pendingLimit) {
        return new HarvestQueueIngest(CONFIG, PG.datasource(), repository,
                new Settings(batchSize, pendingLimit, RECHECK), clock, metrics);
    }

    private HarvestQueueIngest ingestWith(DataSource dataSource) {
        return new HarvestQueueIngest(CONFIG, dataSource, repository, new Settings(10, 100, RECHECK), clock, metrics);
    }

    private void ingestAsOtherInstance(Priority priority, RecordIdDTO... recordIds) throws SQLException {
        try (Connection connection = PG.createConnection()) {
            connection.setAutoCommit(false);
            repository.ingest(connection, CONFIG, priority, T0, List.of(recordIds));
            connection.commit();
        }
    }

    private static Map<Priority, QueueSource> sources(FakeQueue... queues) {
        Map<Priority, QueueSource> sources = new EnumMap<>(Priority.class);
        for (FakeQueue queue : queues) {
            sources.put(queue.priority, queue);
        }
        return sources;
    }

    private void completeAll(Priority priority) throws SQLException {
        try (Connection batch = PG.createConnection()) {
            batch.setAutoCommit(false);
            repository.complete(batch, CONFIG, repository.lock(batch, CONFIG, priority, 100));
            batch.commit();
        }
    }

    private static long count() throws SQLException {
        try (Connection connection = PG.createConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT count(*) FROM harvest_record")) {
            rs.next();
            return rs.getLong(1);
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

    /**
     * Wraps the data source so that a call on one of its connections that the predicate selects
     * throws the given exception, while every other call passes through.
     */
    private static DataSource failingConnections(DataSource dataSource, BiPredicate<Method, Object[]> fails,
                                                 Exception failure) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    Object result = invoke(method, dataSource, args);
                    if (!(result instanceof Connection connection)) {
                        return result;
                    }
                    return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                            (connectionProxy, connectionMethod, connectionArgs) -> {
                                if (fails.test(connectionMethod, connectionArgs)) {
                                    throw failure;
                                }
                                return invoke(connectionMethod, connection, connectionArgs);
                            });
                });
    }

    private static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private static DBCPostgreSQLContainer startContainer() {
        DBCPostgreSQLContainer container = new DBCPostgreSQLContainer();
        container.start();
        return container;
    }

    /**
     * Behaves like a rawrepo queue read through RawRepo3Connector: rows are removed only when the
     * consumer returns normally, and a consumer that throws leaves them and makes dequeue return 0.
     */
    private final class FakeQueue implements QueueSource {
        private final Priority priority;
        private final Deque<RecordIdDTO> rows = new ArrayDeque<>();
        private Runnable afterFirstDequeue = () -> {
        };

        private FakeQueue(Priority priority, RecordIdDTO... rows) {
            this.priority = priority;
            this.rows.addAll(List.of(rows));
        }

        @Override
        public int dequeue(int limit, Consumer<List<RecordIdDTO>> consumer) {
            List<RecordIdDTO> batch = rows.stream().limit(limit).toList();
            if (batch.isEmpty()) {
                return 0;
            }
            try {
                consumer.accept(batch);
            } catch (RuntimeException e) {
                return 0;
            }
            batch.forEach(row -> rows.removeFirst());
            dequeued.add(priority);
            afterFirstDequeue.run();
            afterFirstDequeue = () -> {
            };
            return batch.size();
        }
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        private MutableClock(Instant now) {
            this.now = now;
        }

        private void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
