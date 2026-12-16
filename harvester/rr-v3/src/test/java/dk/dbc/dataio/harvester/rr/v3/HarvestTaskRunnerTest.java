package dk.dbc.dataio.harvester.rr.v3;

import dk.dbc.dataio.harvester.rr.v3.queue.Fence;
import dk.dbc.dataio.harvester.types.HarvesterException;
import dk.dbc.dataio.harvester.types.RRV3HarvesterConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HarvestTaskRunnerTest {
    private final RRV3HarvesterConfig config = HarvesterTestUtil.getRRHarvesterConfig();
    private final HarvestOperation operation = mock(HarvestOperation.class);
    private final HarvestOperationFactoryBean harvestOperationFactory = mock(HarvestOperationFactoryBean.class);
    private final HarvestTaskRunner runner = new HarvestTaskRunner();

    @BeforeEach
    void setUp() {
        runner.harvestOperationFactory = harvestOperationFactory;
        when(harvestOperationFactory.createFor(config, Fence.NONE)).thenReturn(operation);
    }

    @Test
    void runReturnsTheRecordTasksOfTheNextTask() throws Exception {
        when(operation.executeNextTask()).thenReturn(42);

        assertThat(runner.run(config).get(), is(42));
    }

    @Test
    void operationIsClosedAlsoWhenTheTaskFails() {
        when(operation.executeNextTask()).thenThrow(new HarvesterException("DIED"));

        assertThrows(HarvesterException.class, () -> runner.run(config));

        verify(operation).close();
    }
}
