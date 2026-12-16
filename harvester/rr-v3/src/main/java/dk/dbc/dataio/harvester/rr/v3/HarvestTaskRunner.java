package dk.dbc.dataio.harvester.rr.v3;

import dk.dbc.dataio.harvester.rr.v3.queue.Fence;
import dk.dbc.dataio.harvester.types.HarvesterException;
import dk.dbc.dataio.harvester.types.RRV3HarvesterConfig;
import jakarta.ejb.AsyncResult;
import jakarta.ejb.Asynchronous;
import jakarta.ejb.EJB;
import jakarta.ejb.Lock;
import jakarta.ejb.LockType;
import jakarta.ejb.Singleton;
import jakarta.ejb.TransactionAttribute;
import jakarta.ejb.TransactionAttributeType;
import org.slf4j.MDC;

import java.util.concurrent.Future;

/**
 * Runs the next harvest task of a harvester config on a container thread, in a JTA transaction
 * of its own.
 * <p>
 * A singleton, since it holds no state and a singleton is not limited by the stateless bean pool,
 * which holds an instance for the whole call.
 * </p>
 */
@Singleton
public class HarvestTaskRunner {
    @EJB
    HarvestOperationFactoryBean harvestOperationFactory;

    /**
     * Runs the next harvest task of the config in the task repository and creates its jobs.
     * <p>
     * The task is removed from the task repository in the same transaction, so a failure leaves
     * it there for the next run.
     * </p>
     *
     * @param config harvester config
     * @return number of record tasks processed, 0 if the config has no harvest task
     * @throws IllegalStateException on low-level binary file operation failure
     * @throws HarvesterException    on failure to create the jobs
     */
    @Asynchronous
    @Lock(LockType.READ)
    @TransactionAttribute(TransactionAttributeType.REQUIRES_NEW)
    public Future<Integer> run(RRV3HarvesterConfig config) throws HarvesterException {
        MDC.put(LogContext.HARVESTER_ID, config.getContent().getId());
        try (HarvestOperation operation = harvestOperationFactory.createFor(config, Fence.NONE)) {
            return new AsyncResult<>(operation.executeNextTask());
        } finally {
            MDC.remove(LogContext.HARVESTER_ID);
        }
    }
}
