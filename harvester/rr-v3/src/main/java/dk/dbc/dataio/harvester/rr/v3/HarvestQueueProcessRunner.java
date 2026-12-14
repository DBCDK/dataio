package dk.dbc.dataio.harvester.rr.v3;

import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueProcess;
import dk.dbc.dataio.harvester.types.HarvesterException;
import dk.dbc.dataio.harvester.types.RRV3HarvesterConfig;
import jakarta.ejb.AsyncResult;
import jakarta.ejb.Asynchronous;
import jakarta.ejb.EJB;
import jakarta.ejb.Stateless;
import jakarta.ejb.TransactionAttribute;
import jakarta.ejb.TransactionAttributeType;
import org.slf4j.MDC;

import java.sql.SQLException;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Runs the batches of one harvester config on a container thread, outside any JTA transaction,
 * since a batch holds its own transaction on the harvest queue until its jobs are created.
 */
@Stateless
public class HarvestQueueProcessRunner {
    @EJB
    HarvestOperationFactoryBean harvestOperationFactory;

    /**
     * Runs batches for the config until one locks no record.
     * <p>
     * Every batch gets a new harvest operation, created from the config as it is when the batch
     * starts, so changes to the config and to the library rules in VIP apply from the next batch.
     * </p>
     *
     * @param harvesterId id of the harvester config, for the log context
     * @param config      returns the current harvester config
     * @param processing  processing of the harvest queue of the config
     * @param keepGoing   checked before every batch, the run ends when it returns false
     * @return number of records completed
     * @throws SQLException       on failure of the harvest queue database
     * @throws HarvesterException when a batch could not create its jobs
     */
    @Asynchronous
    @TransactionAttribute(TransactionAttributeType.NOT_SUPPORTED)
    public Future<Integer> run(String harvesterId, Supplier<RRV3HarvesterConfig> config, HarvestQueueProcess processing,
                               BooleanSupplier keepGoing) throws SQLException, HarvesterException {
        MDC.put(LogContext.HARVESTER_ID, harvesterId);
        try {
            return new AsyncResult<>(processing.run((recordIds, fence) -> {
                try (HarvestOperation operation = harvestOperationFactory.createFor(config.get(), fence)) {
                    return operation.executeBatch(recordIds);
                }
            }, keepGoing));
        } finally {
            MDC.remove(LogContext.HARVESTER_ID);
        }
    }
}
