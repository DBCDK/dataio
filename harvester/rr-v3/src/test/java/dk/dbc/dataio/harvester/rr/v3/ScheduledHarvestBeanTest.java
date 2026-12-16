package dk.dbc.dataio.harvester.rr.v3;

import dk.dbc.dataio.common.utils.flowstore.FlowStoreServiceConnector;
import dk.dbc.dataio.common.utils.flowstore.FlowStoreServiceConnectorException;
import dk.dbc.dataio.common.utils.flowstore.ejb.FlowStoreServiceConnectorBean;
import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueProcess;
import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueIngest;
import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueIngest.QueueSource;
import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueMetrics;
import dk.dbc.dataio.harvester.rr.v3.queue.HarvestQueueRepository;
import dk.dbc.dataio.harvester.types.RRV3HarvesterConfig;
import dk.dbc.dataio.harvester.types.WorkerKey.Priority;
import org.eclipse.microprofile.metrics.Metadata;
import org.eclipse.microprofile.metrics.MetricFilter;
import org.eclipse.microprofile.metrics.MetricID;
import org.eclipse.microprofile.metrics.MetricRegistry;
import org.eclipse.microprofile.metrics.Tag;
import org.eclipse.microprofile.metrics.Timer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ScheduledHarvestBeanTest {
    private static final List<RRV3HarvesterConfig> ONE_CONFIG =
            HarvesterTestUtil.getRRHarvesterConfigs(HarvesterTestUtil.getRRHarvestConfigContent());

    private final FlowStoreServiceConnectorBean flowStoreServiceConnectorBean = mock(FlowStoreServiceConnectorBean.class);
    private final FlowStoreServiceConnector flowStore = mock(FlowStoreServiceConnector.class);
    private final HarvestQueueIngestRunner ingestRunner = mock(HarvestQueueIngestRunner.class);
    private final HarvestQueueProcessRunner processRunner = mock(HarvestQueueProcessRunner.class);
    private final HarvestTaskRunner taskRunner = mock(HarvestTaskRunner.class);
    private final HarvestQueueRepository repository = mock(HarvestQueueRepository.class);
    private final MetricRegistry registry = mock(MetricRegistry.class);
    private ScheduledHarvestBean bean;

    @BeforeEach
    void setUp() throws Exception {
        when(flowStoreServiceConnectorBean.getConnector()).thenReturn(flowStore);
        when(flowStore.findEnabledHarvesterConfigsByType(RRV3HarvesterConfig.class)).thenReturn(ONE_CONFIG);
        bean = new ScheduledHarvestBean() {
            @Override
            QueueSource queueSource(String resource, String workerKey) {
                return (limit, consumer) -> 0;
            }
        };
        bean.dataSource = mock(DataSource.class);
        when(bean.dataSource.getConnection()).thenReturn(mock(Connection.class));
        bean.repository = repository;
        bean.ingestRunner = ingestRunner;
        bean.processRunner = processRunner;
        bean.taskRunner = taskRunner;
        bean.configs = new HarvesterConfigurationBean();
        bean.configs.flowStoreServiceConnectorBean = flowStoreServiceConnectorBean;
        bean.processMaxBatchSize = 100;
        bean.queueMetrics = new HarvestQueueMetrics(registry, Clock.systemUTC());
        when(registry.timer(any(Metadata.class), any(Tag[].class))).thenReturn(mock(Timer.class));
        stubRuns(new CompletableFuture<>());
    }

    @Test
    void noConfigStartsNoRun() throws Exception {
        when(flowStore.findEnabledHarvesterConfigsByType(RRV3HarvesterConfig.class)).thenReturn(List.of());

        bean.scheduleHarvests();

        verify(ingestRunner, never()).run(anyString(), any(), any(), any(), any());
        verify(processRunner, never()).run(anyString(), any(), any(), any());
        verify(taskRunner, never()).run(any());
    }

    @Test
    void configGetsOneRunOfEachKind() throws Exception {
        bean.scheduleHarvests();

        verify(ingestRunner).run(anyString(), any(HarvestQueueIngest.class), any(), any(), any());
        verify(processRunner).run(anyString(), any(), any(HarvestQueueProcess.class), any());
        verify(taskRunner).run(ONE_CONFIG.get(0));
    }

    @Test
    void runInProgressIsNotStartedAgain() throws Exception {
        bean.scheduleHarvests();
        bean.scheduleHarvests();

        verifyRunsStarted(1);
    }

    @Test
    void endedRunIsStartedAgainOnTheNextTick() throws Exception {
        stubRuns(CompletableFuture.completedFuture(42));

        bean.scheduleHarvests();
        bean.scheduleHarvests();

        verifyRunsStarted(2);
    }

    @Test
    void failedQueueRunsAreHeldBackAndAFailedHarvestTaskIsNot() throws Exception {
        stubRuns(CompletableFuture.failedFuture(new IllegalStateException("DIED")));

        bean.scheduleHarvests();
        bean.scheduleHarvests();

        verify(ingestRunner, times(1)).run(anyString(), any(), any(), any(), any());
        verify(processRunner, times(1)).run(anyString(), any(), any(), any());
        verify(taskRunner, times(2)).run(any());
    }

    @Test
    void runThatFailsToStartDoesNotStopTheOtherKinds() throws Exception {
        when(ingestRunner.run(anyString(), any(), any(), any(), any())).thenThrow(new IllegalStateException("DIED"));

        bean.scheduleHarvests();

        verify(processRunner).run(anyString(), any(), any(), any());
        verify(taskRunner).run(any());
    }

    @Test
    void queueRunsStopWhenTheirConfigIsDisabled() throws Exception {
        bean.scheduleHarvests();
        BooleanSupplier ingestKeepGoing = ingestKeepGoing();
        BooleanSupplier processKeepGoing = processKeepGoing();
        assertThat("ingest keeps going while enabled", ingestKeepGoing.getAsBoolean(), is(true));
        assertThat("processing keeps going while enabled", processKeepGoing.getAsBoolean(), is(true));

        when(flowStore.findEnabledHarvesterConfigsByType(RRV3HarvesterConfig.class)).thenReturn(List.of());
        bean.scheduleHarvests();

        assertThat("ingest keeps going when disabled", ingestKeepGoing.getAsBoolean(), is(false));
        assertThat("processing keeps going when disabled", processKeepGoing.getAsBoolean(), is(false));
    }

    @Test
    void queueRunsStopWhenTheInstanceStops() throws Exception {
        bean.scheduleHarvests();

        bean.stop();

        assertThat("ingest keeps going", ingestKeepGoing().getAsBoolean(), is(false));
        assertThat("processing keeps going", processKeepGoing().getAsBoolean(), is(false));
    }

    @Test
    void processingSeesTheCurrentConfig() throws Exception {
        bean.scheduleHarvests();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Supplier<RRV3HarvesterConfig>> config = ArgumentCaptor.forClass(Supplier.class);
        verify(processRunner).run(anyString(), config.capture(), any(), any());
        RRV3HarvesterConfig changed = new RRV3HarvesterConfig(ONE_CONFIG.get(0).getId(), 2,
                HarvesterTestUtil.getRRHarvestConfigContent().withBatchSize(5));

        when(flowStore.findEnabledHarvesterConfigsByType(RRV3HarvesterConfig.class)).thenReturn(List.of(changed));
        bean.scheduleHarvests();

        assertThat(config.getValue().get(), is(changed));
    }

    @Test
    void harvestTaskWaitsForPendingHighPriorityRecords() throws Exception {
        long configId = ONE_CONFIG.get(0).getId();
        when(repository.countPending(any(), eq(configId), eq(Priority.HIGH), eq(1))).thenReturn(1);

        bean.scheduleHarvests();

        verify(ingestRunner).run(anyString(), any(), any(), any(), any());
        verify(processRunner).run(anyString(), any(), any(), any());
        verify(taskRunner, never()).run(any());
    }

    @Test
    void harvestTaskStartsOnceNoHighPriorityRecordIsPending() throws Exception {
        long configId = ONE_CONFIG.get(0).getId();
        when(repository.countPending(any(), eq(configId), eq(Priority.HIGH), eq(1))).thenReturn(1, 0);

        bean.scheduleHarvests();
        bean.scheduleHarvests();

        verify(taskRunner).run(ONE_CONFIG.get(0));
    }

    @Test
    void failedCheckForHighPriorityRecordsDoesNotStopTheOtherKinds() throws Exception {
        when(bean.dataSource.getConnection()).thenThrow(new SQLException("DIED"));

        bean.scheduleHarvests();

        verify(ingestRunner).run(anyString(), any(), any(), any(), any());
        verify(processRunner).run(anyString(), any(), any(), any());
        verify(taskRunner, never()).run(any());
    }

    @Test
    void checkForHighPriorityRecordsEndsItsTransaction() throws Exception {
        Connection connection = mock(Connection.class);
        when(bean.dataSource.getConnection()).thenReturn(connection);

        bean.hasPendingHighPriorityRecords(ONE_CONFIG.get(0).getId());

        verify(connection).setAutoCommit(false);
        verify(connection).rollback();
        verify(connection).close();
    }

    @Test
    void processBatchSizeIsTheConfigsBelowTheCap() {
        assertThat(bean.processBatchSize(configWithBatchSize(60)), is(60));
    }

    @Test
    void processBatchSizeIsTheCapAboveIt() {
        RRV3HarvesterConfig config = configWithBatchSize(500);

        assertThat("batch size", bean.processBatchSize(config), is(100));
        assertThat("already warned", bean.isNewBatchSizeAboveCap(config.getId(), 500), is(false));
    }

    @Test
    void processingLocksBatchesOfTheCappedSize() throws Exception {
        RRV3HarvesterConfig config = configWithBatchSize(500);
        when(flowStore.findEnabledHarvesterConfigsByType(RRV3HarvesterConfig.class)).thenReturn(List.of(config));
        when(repository.lockHighestPriority(any(), eq(config.getId()), anyInt())).thenReturn(Optional.empty());
        bean.scheduleHarvests();
        ArgumentCaptor<HarvestQueueProcess> processing = ArgumentCaptor.forClass(HarvestQueueProcess.class);
        verify(processRunner).run(anyString(), any(), processing.capture(), any());

        processing.getValue().run((recordIds, fence) -> List.of(), () -> true);

        verify(repository).lockHighestPriority(any(), eq(config.getId()), eq(100));
    }

    @Test
    void batchSizeAboveTheCapIsNewOncePerValue() {
        assertThat("first", bean.isNewBatchSizeAboveCap(1, 500), is(true));
        assertThat("same value again", bean.isNewBatchSizeAboveCap(1, 500), is(false));
        assertThat("other value", bean.isNewBatchSizeAboveCap(1, 600), is(true));
        assertThat("other config", bean.isNewBatchSizeAboveCap(2, 600), is(true));
    }

    @Test
    void batchSizeAboveTheCapIsNewAgainAfterGoingBelowIt() {
        RRV3HarvesterConfig config = configWithBatchSize(500);
        bean.processBatchSize(config);
        bean.processBatchSize(configWithBatchSize(60));

        assertThat(bean.isNewBatchSizeAboveCap(config.getId(), 500), is(true));
    }

    private static RRV3HarvesterConfig configWithBatchSize(int batchSize) {
        return HarvesterTestUtil.getRRHarvesterConfig(HarvesterTestUtil.getRRHarvestConfigContent().withBatchSize(batchSize));
    }

    @Test
    void pendingGaugesAreRegisteredUnderTheConfigName() throws Exception {
        bean.scheduleHarvests();

        verify(registry).gauge(eq(HarvestQueueMetrics.PENDING), any(Supplier.class),
                eq(new Tag("config", "id")), eq(new Tag("priority", "high")));
    }

    @Test
    void gaugesOfADisabledConfigAreRemovedOnceItsProcessRunHasEnded() throws Exception {
        CompletableFuture<Integer> processRun = new CompletableFuture<>();
        stubRuns(CompletableFuture.completedFuture(0));
        when(processRunner.run(anyString(), any(), any(), any())).thenReturn(processRun);
        bean.scheduleHarvests();
        when(flowStore.findEnabledHarvesterConfigsByType(RRV3HarvesterConfig.class)).thenReturn(List.of());

        bean.scheduleHarvests();
        verify(registry, never()).removeMatching(any());

        processRun.complete(0);
        bean.scheduleHarvests();
        assertRemovedGaugesOf("id", "renamed");
    }

    @Test
    void gaugesOfADisabledConfigStayWhileItsIngestRunIsGoing() throws Exception {
        stubRuns(CompletableFuture.completedFuture(0));
        when(ingestRunner.run(anyString(), any(), any(), any(), any())).thenReturn(new CompletableFuture<>());
        bean.scheduleHarvests();
        when(flowStore.findEnabledHarvesterConfigsByType(RRV3HarvesterConfig.class)).thenReturn(List.of());

        bean.scheduleHarvests();

        verify(registry, never()).removeMatching(any());
    }

    @Test
    void gaugesMoveToTheNewNameOfARenamedConfig() throws Exception {
        stubRuns(CompletableFuture.completedFuture(0));
        bean.scheduleHarvests();
        RRV3HarvesterConfig renamed = new RRV3HarvesterConfig(ONE_CONFIG.get(0).getId(), 2,
                HarvesterTestUtil.getRRHarvestConfigContent().withId("renamed"));
        when(flowStore.findEnabledHarvesterConfigsByType(RRV3HarvesterConfig.class)).thenReturn(List.of(renamed));

        bean.scheduleHarvests();

        assertRemovedGaugesOf("id", "renamed");
        verify(registry).gauge(eq(HarvestQueueMetrics.PENDING), any(Supplier.class),
                eq(new Tag("config", "renamed")), eq(new Tag("priority", "high")));
    }

    private void assertRemovedGaugesOf(String removed, String kept) {
        ArgumentCaptor<MetricFilter> filter = ArgumentCaptor.forClass(MetricFilter.class);
        verify(registry).removeMatching(filter.capture());
        assertThat("gauges of " + removed, filter.getValue().matches(new MetricID(
                HarvestQueueMetrics.PENDING.getName(), new Tag("config", removed)), null), is(true));
        assertThat("gauges of " + kept, filter.getValue().matches(new MetricID(
                HarvestQueueMetrics.PENDING.getName(), new Tag("config", kept)), null), is(false));
    }

    private void stubRuns(Future<Integer> run) throws Exception {
        when(ingestRunner.run(anyString(), any(), any(), any(), any())).thenReturn(run);
        when(processRunner.run(anyString(), any(), any(), any())).thenReturn(run);
        when(taskRunner.run(any())).thenReturn(run);
    }

    private void verifyRunsStarted(int count) throws Exception {
        verify(ingestRunner, times(count)).run(anyString(), any(), any(), any(), any());
        verify(processRunner, times(count)).run(anyString(), any(), any(), any());
        verify(taskRunner, times(count)).run(any());
    }

    @SuppressWarnings("unchecked")
    private BooleanSupplier ingestKeepGoing() throws Exception {
        ArgumentCaptor<BooleanSupplier> keepGoing = ArgumentCaptor.forClass(BooleanSupplier.class);
        verify(ingestRunner).run(anyString(), any(HarvestQueueIngest.class), any(Map.class), any(Predicate.class),
                keepGoing.capture());
        return keepGoing.getValue();
    }

    private BooleanSupplier processKeepGoing() throws Exception {
        ArgumentCaptor<BooleanSupplier> keepGoing = ArgumentCaptor.forClass(BooleanSupplier.class);
        verify(processRunner).run(anyString(), any(), any(), keepGoing.capture());
        return keepGoing.getValue();
    }
}
