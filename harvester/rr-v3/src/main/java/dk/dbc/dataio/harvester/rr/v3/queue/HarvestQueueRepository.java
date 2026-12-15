package dk.dbc.dataio.harvester.rr.v3.queue;

import dk.dbc.dataio.harvester.types.WorkerKey.Priority;
import dk.dbc.rawrepo.dto.RecordIdDTO;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Stores the records each rr-v3 harvester config has to harvest, one row per config and pending
 * record, in the harvest_record and harvest_lock tables of the harvester tasks database.
 * <p>
 * A record has a row in both tables exactly while it is pending. A batch holds a record by locking
 * its harvest_lock row for the whole length of the batch transaction, so a record is in at most
 * one batch at a time. When the record's job has been created, the batch deletes both rows. Ingest
 * never updates harvest_lock rows and therefore never waits for the lock a batch holds, only for
 * the rows a batch changes when it completes.
 * </p>
 * <p>
 * Every method runs its statements on the given connection and leaves commit and rollback to the
 * caller. The connection must come from a non-XA data source, be used outside any JTA transaction
 * and have autocommit off, since batches hold their locks in a local transaction that can last
 * minutes. Every method throws {@link IllegalStateException} on a connection with autocommit on.
 * End a transaction with an explicit commit or rollback, because closing a pooled connection does
 * not reliably roll it back. Commit right after {@link #complete}, since ingest of the completed
 * records waits for that commit.
 * </p>
 * <p>
 * Locks are taken in an order that rules out deadlocks. Batches lock harvest_lock rows before
 * harvest_record rows. Ingest updates harvest_record rows before it inserts harvest_lock rows, but
 * it never waits for a lock held on a harvest_lock row, only for an insert or delete of one that
 * is not yet committed, and a batch deletes a harvest_lock row only after it holds the record's
 * harvest_record row. Within each table, rows are locked in key order.
 * </p>
 */
public class HarvestQueueRepository {
    // The statements take a set of records as parallel arrays, one per column, each bound as a
    // single parameter. unnest with several arrays zips them into rows by position, so one
    // statement with a fixed number of parameters handles any number of records in one round trip
    // and can sort them by key. Arrays of unequal length are padded with NULL rather than
    // rejected, so every array of a statement is built from the same collection.
    private static final String INSERT_LOCKS = """
            INSERT INTO harvest_lock (config_id, bib_id, agency_id)
            SELECT ?, t.b, t.a FROM unnest(?::text[], ?::int[]) AS t(b, a)
            ORDER BY t.b, t.a
            ON CONFLICT DO NOTHING""";

    private static final String UPSERT_RECORDS = """
            INSERT INTO harvest_record AS r (config_id, bib_id, agency_id, priority, first_queued, seq)
            SELECT ?, t.b, t.a, ?, ?, 1
            FROM unnest(?::text[], ?::int[]) AS t(b, a)
            ORDER BY t.b, t.a
            ON CONFLICT (config_id, bib_id, agency_id) DO UPDATE SET
                priority     = LEAST(r.priority, EXCLUDED.priority),
                first_queued = LEAST(r.first_queued, EXCLUDED.first_queued),
                seq          = r.seq + 1""";

    private static final String LOCK = """
            SELECT r.bib_id, r.agency_id
            FROM harvest_record r
            JOIN harvest_lock l USING (config_id, bib_id, agency_id)
            WHERE r.config_id = ? AND r.priority = ?
            ORDER BY r.first_queued
            LIMIT ?
            FOR UPDATE OF l SKIP LOCKED""";

    private static final String CURRENT_SEQ = """
            SELECT bib_id, agency_id, seq FROM harvest_record
            WHERE config_id = ? AND (bib_id, agency_id) IN (SELECT * FROM unnest(?::text[], ?::int[]))""";

    private static final String LOCK_RECORDS_IN_KEY_ORDER = """
            SELECT count(*) FROM (
                SELECT 1 FROM harvest_record
                WHERE config_id = ? AND (bib_id, agency_id) IN (SELECT * FROM unnest(?::text[], ?::int[]))
                ORDER BY bib_id, agency_id
                FOR UPDATE) locked""";

    private static final String COMPLETE = """
            WITH deleted AS (
                DELETE FROM harvest_record r
                USING unnest(?::text[], ?::int[], ?::bigint[]) AS d(b, a, seq)
                WHERE r.config_id = ? AND r.bib_id = d.b AND r.agency_id = d.a AND r.seq = d.seq
                RETURNING r.config_id, r.bib_id, r.agency_id)
            DELETE FROM harvest_lock l
            USING deleted d
            WHERE (l.config_id, l.bib_id, l.agency_id) = (d.config_id, d.bib_id, d.agency_id)""";

    private static final String COUNT_PENDING = """
            SELECT count(*) FROM (
                SELECT 1 FROM harvest_record
                WHERE config_id = ? AND priority = ?
                LIMIT ?) pending""";

    private static final String OLDEST_PENDING = """
            SELECT min(first_queued) FROM harvest_record
            WHERE config_id = ? AND priority = ?""";

    private static final List<Priority> HIGHEST_PRIORITY_FIRST = List.of(Priority.HIGH, Priority.MEDIUM, Priority.LOW);

    /**
     * Adds records taken from one rawrepo queue to the pending records of a config.
     * <p>
     * A record that is not pending becomes pending with the given priority and ingest time. A
     * pending record keeps its oldest ingest time and the highest priority, and gets a new seq
     * value, so a batch that holds it leaves it pending when it completes.
     * </p>
     * <p>
     * The harvest_record rows are written before the harvest_lock rows, so a batch completing the
     * same record at the same time either commits first, and both rows are inserted fresh, or
     * waits for this ingest and leaves the record pending.
     * </p>
     *
     * @param connection connection with an open transaction
     * @param configId   id of the harvester config
     * @param priority   priority of the queue the records were taken from
     * @param ingested   time of the ingest, which orders pending records within a priority
     * @param recordIds  ids of the queued records, duplicates allowed
     * @return number of records that became pending, which leaves out the records already pending
     * and the duplicates in recordIds
     * @throws SQLException on database failure
     */
    public int ingest(Connection connection, long configId, Priority priority, Instant ingested,
                      Collection<RecordIdDTO> recordIds) throws SQLException {
        requireTransaction(connection);
        if (recordIds.isEmpty()) {
            return 0;
        }
        // The upsert cannot change the same row twice in one statement
        List<RecordIdDTO> distinct = recordIds.stream().distinct().toList();
        try (PreparedStatement upsert = connection.prepareStatement(UPSERT_RECORDS)) {
            upsert.setLong(1, configId);
            upsert.setShort(2, toColumnValue(priority));
            upsert.setObject(3, toTimestamp(ingested));
            upsert.setArray(4, connection.createArrayOf("text", bibIds(distinct)));
            upsert.setArray(5, connection.createArrayOf("int4", agencyIds(distinct)));
            upsert.executeUpdate();
        }
        try (PreparedStatement insertLocks = connection.prepareStatement(INSERT_LOCKS)) {
            insertLocks.setLong(1, configId);
            insertLocks.setArray(2, connection.createArrayOf("text", bibIds(distinct)));
            insertLocks.setArray(3, connection.createArrayOf("int4", agencyIds(distinct)));
            // A record has a harvest_lock row exactly while it is pending, so the rows inserted
            // here are the records that became pending
            return insertLocks.executeUpdate();
        }
    }

    /**
     * Locks up to limit pending records of one priority, oldest first.
     * <p>
     * Records locked by another transaction are skipped and do not count towards the limit. The
     * locks are held until the transaction of the connection ends.
     * </p>
     * <p>
     * The candidates are read at the start of the statement, so the seq value they carry can miss
     * an ingest that commits while the statement runs. A second read, after the locks are taken,
     * returns the seq values current at that point, so such an ingest does not leave the record
     * pending once the batch completes.
     * </p>
     *
     * @param connection connection with an open transaction
     * @param configId   id of the harvester config
     * @param priority   priority of the records to lock
     * @param limit      maximum number of records to lock
     * @return locked records, oldest first, empty if none could be locked
     * @throws SQLException on database failure
     */
    public List<LockedRecord> lock(Connection connection, long configId, Priority priority, int limit)
            throws SQLException {
        requireTransaction(connection);
        List<RecordIdDTO> locked = new ArrayList<>();
        try (PreparedStatement lock = connection.prepareStatement(LOCK)) {
            lock.setLong(1, configId);
            lock.setShort(2, toColumnValue(priority));
            lock.setInt(3, limit);
            try (ResultSet rs = lock.executeQuery()) {
                while (rs.next()) {
                    locked.add(new RecordIdDTO(rs.getString(1), rs.getInt(2)));
                }
            }
        }
        if (locked.isEmpty()) {
            return List.of();
        }
        Map<RecordIdDTO, Long> seqs = new HashMap<>();
        try (PreparedStatement currentSeq = connection.prepareStatement(CURRENT_SEQ)) {
            currentSeq.setLong(1, configId);
            currentSeq.setArray(2, connection.createArrayOf("text", bibIds(locked)));
            currentSeq.setArray(3, connection.createArrayOf("int4", agencyIds(locked)));
            try (ResultSet rs = currentSeq.executeQuery()) {
                while (rs.next()) {
                    seqs.put(new RecordIdDTO(rs.getString(1), rs.getInt(2)), rs.getLong(3));
                }
            }
        }
        return locked.stream()
                .filter(seqs::containsKey)
                .map(recordId -> new LockedRecord(recordId, seqs.get(recordId)))
                .toList();
    }

    /**
     * Locks up to limit pending records of the highest priority that has records to lock, trying
     * high, then medium, then low. All records of the batch have the same priority.
     *
     * @param connection connection with an open transaction
     * @param configId   id of the harvester config
     * @param limit      maximum number of records to lock
     * @return the locked batch, or empty if no record of any priority could be locked
     * @throws SQLException on database failure
     */
    public Optional<LockedBatch> lockHighestPriority(Connection connection, long configId, int limit)
            throws SQLException {
        for (Priority priority : HIGHEST_PRIORITY_FIRST) {
            List<LockedRecord> records = lock(connection, configId, priority, limit);
            if (!records.isEmpty()) {
                return Optional.of(new LockedBatch(priority, records));
            }
        }
        return Optional.empty();
    }

    /**
     * Removes records whose jobs have been created.
     * <p>
     * A record whose seq is unchanged since it was locked is deleted from both tables. A record
     * that was queued again in the meantime stays pending. The harvest_record rows are locked in
     * key order first, so the deletes cannot deadlock with a concurrent ingest.
     * </p>
     *
     * @param connection connection holding the batch's locks
     * @param configId   id of the harvester config
     * @param records    records to complete
     * @return number of records deleted
     * @throws SQLException on database failure
     */
    public int complete(Connection connection, long configId, Collection<LockedRecord> records)
            throws SQLException {
        requireTransaction(connection);
        if (records.isEmpty()) {
            return 0;
        }
        List<RecordIdDTO> recordIds = records.stream().map(LockedRecord::recordId).toList();
        // The DELETE alone would lock its rows in join order, which can deadlock with an ingest
        // locking the same rows in key order. Locking them in key order first leaves the DELETE
        // nothing to wait for. The statement wraps the FOR UPDATE in count(*) so the server locks
        // every row before it returns, even if the driver reads the result with a cursor and a
        // fetch size. The count itself is not used.
        try (PreparedStatement lockRecords = connection.prepareStatement(LOCK_RECORDS_IN_KEY_ORDER)) {
            lockRecords.setLong(1, configId);
            lockRecords.setArray(2, connection.createArrayOf("text", bibIds(recordIds)));
            lockRecords.setArray(3, connection.createArrayOf("int4", agencyIds(recordIds)));
            lockRecords.executeQuery().close();
        }
        try (PreparedStatement complete = connection.prepareStatement(COMPLETE)) {
            complete.setArray(1, connection.createArrayOf("text", bibIds(recordIds)));
            complete.setArray(2, connection.createArrayOf("int4", agencyIds(recordIds)));
            complete.setArray(3, connection.createArrayOf("int8",
                    records.stream().map(LockedRecord::seq).toArray()));
            complete.setLong(4, configId);
            return complete.executeUpdate();
        }
    }

    /**
     * Counts the pending records of one priority, stopping at limit.
     * <p>
     * The count reads harvest_record_pending only as far as the limit, so its cost does not grow
     * with the number of pending records beyond it.
     * </p>
     *
     * @param connection connection with an open transaction
     * @param configId   id of the harvester config
     * @param priority   priority of the records to count
     * @param limit      highest count of interest
     * @return number of pending records, at most limit
     * @throws SQLException on database failure
     */
    public int countPending(Connection connection, long configId, Priority priority, int limit)
            throws SQLException {
        requireTransaction(connection);
        try (PreparedStatement count = connection.prepareStatement(COUNT_PENDING)) {
            count.setLong(1, configId);
            count.setShort(2, toColumnValue(priority));
            count.setInt(3, limit);
            try (ResultSet rs = count.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /**
     * Returns the oldest ingest time of the pending records of one priority.
     * <p>
     * The time is read from the head of harvest_record_pending, so its cost does not grow with the
     * number of pending records.
     * </p>
     *
     * @param connection connection with an open transaction
     * @param configId   id of the harvester config
     * @param priority   priority of the records
     * @return oldest ingest time, or empty if no record of the priority is pending
     * @throws SQLException on database failure
     */
    public Optional<Instant> oldestPending(Connection connection, long configId, Priority priority)
            throws SQLException {
        requireTransaction(connection);
        try (PreparedStatement oldest = connection.prepareStatement(OLDEST_PENDING)) {
            oldest.setLong(1, configId);
            oldest.setShort(2, toColumnValue(priority));
            try (ResultSet rs = oldest.executeQuery()) {
                rs.next();
                return Optional.ofNullable(rs.getObject(1, OffsetDateTime.class)).map(OffsetDateTime::toInstant);
            }
        }
    }

    private static void requireTransaction(Connection connection) throws SQLException {
        if (connection.getAutoCommit()) {
            throw new IllegalStateException("Connection must have autocommit off");
        }
    }

    private static Object[] bibIds(List<RecordIdDTO> recordIds) {
        return recordIds.stream().map(RecordIdDTO::getBibliographicRecordId).toArray();
    }

    private static Object[] agencyIds(List<RecordIdDTO> recordIds) {
        return recordIds.stream().map(RecordIdDTO::getAgencyId).toArray();
    }

    private static short toColumnValue(Priority priority) {
        return switch (priority) {
            case HIGH -> 1;
            case MEDIUM -> 2;
            case LOW -> 3;
        };
    }

    private static OffsetDateTime toTimestamp(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    /**
     * Describes a record locked by a batch.
     *
     * @param recordId id of the record
     * @param seq      value of the record's seq column when it was locked
     */
    public record LockedRecord(RecordIdDTO recordId, long seq) {
    }

    /**
     * Describes the records locked by a batch, all of one priority.
     *
     * @param priority priority of every record in the batch
     * @param records  locked records, oldest first
     */
    public record LockedBatch(Priority priority, List<LockedRecord> records) {
    }
}
