package dk.dbc.dataio.harvester.utils.rawrepo;

import dk.dbc.pgqueue.consumer.BasicHarvester;
import dk.dbc.pgqueue.consumer.JobMetaData;
import dk.dbc.pgqueue.consumer.JobStatements;
import dk.dbc.pgqueue.consumer.JobWithMetaData;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

public class BatchFetcherImpl<T> extends JobStatements<T> implements BatchFetcher<T> {
    private final String consumerId;

    public BatchFetcherImpl(String consumerId, BasicHarvester<T> harvester) {
        super(harvester);
        this.consumerId = consumerId;
    }

    /**
     * Takes up to limit jobs in one transaction and commits it when the consumer returns.
     * <p>
     * A consumer that throws a {@link RuntimeException} rolls the transaction back, so the jobs
     * stay in the queue, and the method returns 0. A connection that comes in autocommit mode, as
     * one from a non-XA data source outside a JTA transaction does, has autocommit turned off for
     * the batch and turned on again once the transaction has ended. Without that, the delete that
     * takes the jobs would commit before the consumer runs.
     * </p>
     *
     * @param limit         maximum number of jobs to take
     * @param batchConsumer receives the jobs taken, not called when there are none
     * @return number of jobs taken, 0 when there were none or the consumer threw
     * @throws SQLException on database failure
     */
    @Override
    public int batch(int limit, Consumer<List<T>> batchConsumer) throws SQLException {
        Objects.requireNonNull(batchConsumer);
        try {
            setupConnection();
            boolean autoCommit = connection.getAutoCommit();
            if (autoCommit) {
                connection.setAutoCommit(false);
            }
            try {
                return handle(limit, batchConsumer);
            } catch (RuntimeException e) {
                connection.rollback();
                return 0;
            } catch (SQLException e) {
                rollback(e);
                throw e;
            } finally {
                if (autoCommit) {
                    connection.setAutoCommit(true);
                }
            }
        } finally {
            releaseConnection();
        }
    }

    private void rollback(SQLException cause) {
        try {
            connection.rollback();
        } catch (SQLException e) {
            cause.addSuppressed(e);
        }
    }

    private int handle(int limit, Consumer<List<T>> batchConsumer) throws SQLException {
        List<JobWithMetaData<T>> list = new ArrayList<>();
        try(PreparedStatement ps = getBatchSelectStmt(consumerId, limit);
            ResultSet rs = ps.executeQuery()) {
            while(rs.next()) list.add(new JobWithMetaData<>(rs, 1, harvester.settings.storageAbstraction));
            if(list.isEmpty()) return 0;
            List<T> result = list.stream()
                    .sorted(Comparator.comparing(JobMetaData::getDequeueAfter))
                    .map(JobWithMetaData::getActualJob)
                    .toList();
            batchConsumer.accept(result);
            commit(connection);
            return result.size();
        }
    }
}
