package dk.dbc.dataio.harvester.rr.v3;

import dk.dbc.dataio.harvester.rr.v3.queue.Fence;
import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueProcess;
import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueProcess.BatchWork;
import dk.dbc.dataio.harvester.types.RRV3HarvesterConfig;
import dk.dbc.rawrepo.dto.RecordIdDTO;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Iterator;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HarvestQueueProcessRunnerTest {
    private static final List<RecordIdDTO> RECORDS = List.of(new RecordIdDTO("a", 710100));

    private final HarvestOperationFactoryBean factory = mock(HarvestOperationFactoryBean.class);
    private final HarvestQueueProcess processing = mock(HarvestQueueProcess.class);

    @Test
    void everyBatchGetsANewOperationFromTheCurrentConfig() throws Exception {
        RRV3HarvesterConfig first = HarvesterTestUtil.getRRHarvesterConfig();
        RRV3HarvesterConfig second = new RRV3HarvesterConfig(first.getId(), 2, first.getContent());
        Iterator<RRV3HarvesterConfig> configs = List.of(first, second).iterator();
        Fence fence = mock(Fence.class);
        HarvestOperation firstOperation = operation(first, fence);
        HarvestOperation secondOperation = operation(second, fence);
        BatchWork work = runAndCaptureWork(configs::next);

        assertThat(work.process(RECORDS, fence), contains(RECORDS.toArray()));
        assertThat(work.process(RECORDS, fence), contains(RECORDS.toArray()));

        verify(firstOperation).executeBatch(RECORDS);
        verify(firstOperation).close();
        verify(secondOperation).executeBatch(RECORDS);
        verify(secondOperation).close();
    }

    private HarvestOperation operation(RRV3HarvesterConfig config, Fence fence) {
        HarvestOperation operation = mock(HarvestOperation.class);
        when(operation.executeBatch(RECORDS)).thenReturn(RECORDS);
        when(factory.createFor(config, fence)).thenReturn(operation);
        return operation;
    }

    private BatchWork runAndCaptureWork(Supplier<RRV3HarvesterConfig> config) throws Exception {
        HarvestQueueProcessRunner runner = new HarvestQueueProcessRunner();
        runner.harvestOperationFactory = factory;
        runner.run("id", config, processing, () -> true);
        ArgumentCaptor<BatchWork> work = ArgumentCaptor.forClass(BatchWork.class);
        verify(processing).run(work.capture(), any(BooleanSupplier.class));
        return work.getValue();
    }
}
