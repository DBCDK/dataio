package dk.dbc.dataio.harvester.rr.v3.queue;

import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueIngest.QueueSource;
import dk.dbc.dataio.harvester.types.WorkerKey.Priority;
import jakarta.ejb.AsyncResult;
import jakarta.ejb.Asynchronous;
import jakarta.ejb.Stateless;
import jakarta.ejb.TransactionAttribute;
import jakarta.ejb.TransactionAttributeType;
import org.slf4j.MDC;

import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * Runs the ingest of one harvester config on a container thread, outside any JTA transaction,
 * since ingest commits the tasks database and rawrepo itself and in a fixed order.
 */
@Stateless
public class HarvestQueueIngestRunner {
    private static final String HARVESTER_MDC_KEY = "HARVESTER_ID";

    /**
     * Runs the ingest until a whole pass over the priorities takes no rows.
     *
     * @param harvesterId   id of the harvester config, for the log context
     * @param ingest        ingest of the config
     * @param sources       rawrepo queue of each priority the config reads
     * @param submitterSkip true for an agency whose records the config does not harvest
     * @param keepGoing     checked before every dequeue, the run ends when it returns false
     * @return number of rows taken from rawrepo
     * @throws SQLException on failure of the tasks database or of a rawrepo queue
     */
    @Asynchronous
    @TransactionAttribute(TransactionAttributeType.NOT_SUPPORTED)
    public Future<Integer> run(String harvesterId, HarvestQueueIngest ingest, Map<Priority, QueueSource> sources,
                               Predicate<Integer> submitterSkip, BooleanSupplier keepGoing) throws SQLException {
        MDC.put(HARVESTER_MDC_KEY, harvesterId);
        try {
            return new AsyncResult<>(ingest.run(sources, submitterSkip, keepGoing));
        } finally {
            MDC.remove(HARVESTER_MDC_KEY);
        }
    }
}
