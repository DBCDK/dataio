package dk.dbc.dataio.harvester.rr.v3;

import dk.dbc.commons.addi.AddiRecord;
import dk.dbc.dataio.bfs.api.BinaryFile;
import dk.dbc.dataio.bfs.api.BinaryFileStore;
import dk.dbc.dataio.commons.types.AddiMetaData;
import dk.dbc.dataio.commons.types.JobSpecification;
import dk.dbc.dataio.commons.utils.jobstore.JobStoreServiceConnector;
import dk.dbc.dataio.filestore.service.connector.FileStoreServiceConnector;
import dk.dbc.dataio.harvester.rr.v3.queue.Fence;
import dk.dbc.dataio.harvester.rr.v3.queue.LocksLostException;
import dk.dbc.dataio.harvester.rr.v3.queue.PartialBatchException;
import dk.dbc.dataio.harvester.task.TaskRepo;
import dk.dbc.dataio.harvester.types.HarvesterException;
import dk.dbc.dataio.harvester.types.RRV3HarvesterConfig;
import dk.dbc.dataio.harvester.types.SubmitterFilter;
import dk.dbc.dataio.jobstore.types.JobInfoSnapshot;
import dk.dbc.dataio.jobstore.types.JobInputStream;
import dk.dbc.rawrepo.dto.RecordEntryDTO;
import dk.dbc.rawrepo.dto.RecordIdDTO;
import dk.dbc.rawrepo.queue.ConfigurationException;
import dk.dbc.rawrepo.queue.QueueException;
import dk.dbc.rawrepo.record.RecordServiceConnector;
import dk.dbc.rawrepo.record.RecordServiceConnectorException;
import jakarta.persistence.EntityManager;
import org.eclipse.microprofile.metrics.Counter;
import org.eclipse.microprofile.metrics.Metadata;
import org.eclipse.microprofile.metrics.MetricRegistry;
import org.eclipse.microprofile.metrics.Tag;
import org.eclipse.microprofile.metrics.Timer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HarvestOperationBatchTest {
    private static final RecordEntryDTO RECORD = new RecordEntryBuilder().defaults("record", 710100).build();
    private static final RecordIdDTO A = new RecordIdDTO("a", 710100);
    private static final RecordIdDTO B = new RecordIdDTO("b", 710100);
    private static final RecordIdDTO C = new RecordIdDTO("c", 710100);

    private final HarvesterJobBuilderFactory jobBuilderFactory = mock(HarvesterJobBuilderFactory.class);
    private final RecordServiceConnector recordService = mock(RecordServiceConnector.class);
    private final MetricRegistry metricRegistry = mock(MetricRegistry.class);
    private final Map<Integer, HarvesterJobBuilder> jobBuilders = new HashMap<>();
    private final Map<String, List<Integer>> submittersPerBibId = new HashMap<>();
    private final Fence fence = mock(Fence.class);

    @BeforeEach
    void setUp() throws RecordServiceConnectorException, HarvesterException {
        when(recordService.getRecordData(any(RecordIdDTO.class))).thenReturn(RECORD);
        when(recordService.getRecordDataCollectionDataIO(any(RecordIdDTO.class), any(RecordServiceConnector.Params.class)))
                .thenReturn(List.of(RECORD));
        when(jobBuilderFactory.newHarvesterJobBuilder(any(JobSpecification.class), any(Fence.class)))
                .thenAnswer(invocation -> jobBuilders.computeIfAbsent(
                        (int) invocation.getArgument(0, JobSpecification.class).getSubmitterId(),
                        submitter -> jobBuilder()));
        when(metricRegistry.timer(any(Metadata.class), any(Tag.class))).thenReturn(mock(Timer.class));
        when(metricRegistry.counter(any(Metadata.class), any(Tag.class))).thenReturn(mock(Counter.class));
    }

    @Test
    void recordIsReturnedWhenEveryJobItWentIntoWasCreated() {
        submittersPerBibId.put("a", List.of(1, 2));
        submittersPerBibId.put("b", List.of(2));

        List<RecordIdDTO> completed = operation().executeBatch(List.of(A, B));

        assertThat("completed", completed, containsInAnyOrder(A, B));
    }

    @Test
    void recordWithAJobNotCreatedStaysOutWhileARecordInNoJobIsReturned() throws HarvesterException {
        submittersPerBibId.put("a", List.of(1, 2));
        submittersPerBibId.put("b", List.of(3));
        submittersPerBibId.put("c", List.of());
        HarvestOperation operation = operation();
        failBuildOf(2);

        PartialBatchException failure = assertThrows(PartialBatchException.class,
                () -> operation.executeBatch(List.of(A, B, C)));

        assertThat("completed", failure.completed(), contains(C));
        assertThat("jobs created", failure.jobsCreated(), is(1));
        verify(jobBuilders.get(1)).build();
        verify(jobBuilders.get(3), never()).build();
    }

    @Test
    void buildThatCreatesNoJobCountsAsAFailedJob() {
        submittersPerBibId.put("a", List.of(1));
        HarvesterJobBuilder noJob = mock(HarvesterJobBuilder.class);
        when(noJob.build()).thenReturn(Optional.empty());
        jobBuilders.put(1, noJob);

        PartialBatchException failure = assertThrows(PartialBatchException.class,
                () -> operation().executeBatch(List.of(A)));

        assertThat("completed", failure.completed(), is(empty()));
    }

    @Test
    void recordSkippedByTheSubmitterFilterIsReturned() {
        submittersPerBibId.put("a", List.of(1));
        HarvestOperation operation = operation(HarvesterTestUtil.getRRHarvesterConfig(
                HarvesterTestUtil.getRRHarvestConfigContent().withSubmitterFilter(new SubmitterFilter(
                        SubmitterFilter.Type.SKIP_ALL_EXCEPT, List.of(123456)))));

        List<RecordIdDTO> completed = operation.executeBatch(List.of(A));

        assertThat("completed", completed, contains(A));
        assertThat("job builders", jobBuilders.keySet(), is(empty()));
    }

    @Test
    void fenceIsCheckedBeforeEveryJob() throws HarvesterException {
        submittersPerBibId.put("a", List.of(1, 2));

        operation().executeBatch(List.of(A));

        InOrder order = inOrder(fence, jobBuilders.get(1), jobBuilders.get(2));
        order.verify(fence).check();
        order.verify(jobBuilders.get(1)).build();
        order.verify(fence).check();
        order.verify(jobBuilders.get(2)).build();
    }

    @Test
    void jobBuildersGetTheFenceOfTheOperation() throws HarvesterException {
        submittersPerBibId.put("a", List.of(1, 2));

        operation().executeBatch(List.of(A));

        verify(jobBuilderFactory, times(2)).newHarvesterJobBuilder(any(JobSpecification.class), same(fence));
    }

    @Test
    void failingFenceStopsTheJobs() throws HarvesterException {
        submittersPerBibId.put("a", List.of(1));
        submittersPerBibId.put("b", List.of(2));
        doThrow(new HarvesterException("Session gone")).when(fence).check();

        PartialBatchException failure = assertThrows(PartialBatchException.class,
                () -> operation().executeBatch(List.of(A, B)));

        assertThat("completed", failure.completed(), is(empty()));
        assertThat("jobs created", failure.jobsCreated(), is(0));
        verify(jobBuilders.get(1), never()).build();
        verify(jobBuilders.get(2), never()).build();
    }

    @Test
    void locksLostAfterAJobAreTheCauseOfTheFailure() throws HarvesterException {
        submittersPerBibId.put("a", List.of(1));
        submittersPerBibId.put("b", List.of(2));
        LocksLostException lost = new LocksLostException("Session gone", new SQLException("terminated"));
        doNothing().doThrow(lost).when(fence).check();

        PartialBatchException failure = assertThrows(PartialBatchException.class,
                () -> operation().executeBatch(List.of(A, B)));

        assertThat("cause", failure.getCause(), is(sameInstance(lost)));
        assertThat("jobs created", failure.jobsCreated(), is(1));
    }

    @Test
    void jobBuilderChecksTheFenceBeforeTheJobIsCreated() throws Exception {
        BinaryFileStore binaryFileStore = mock(BinaryFileStore.class);
        BinaryFile binaryFile = mock(BinaryFile.class);
        when(binaryFileStore.getBinaryFile(any(Path.class))).thenReturn(binaryFile);
        when(binaryFile.openOutputStream()).thenReturn(mock(OutputStream.class));
        when(binaryFile.openInputStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
        FileStoreServiceConnector fileStore = mock(FileStoreServiceConnector.class);
        when(fileStore.addFile(any(InputStream.class))).thenReturn("1");
        JobStoreServiceConnector jobStore = mock(JobStoreServiceConnector.class);
        Fence builderFence = mock(Fence.class);
        doThrow(new HarvesterException("Session gone")).when(builderFence).check();
        HarvesterJobBuilder jobBuilder = new HarvesterJobBuilder(binaryFileStore, fileStore, jobStore,
                new JobSpecification(), builderFence);
        jobBuilder.addRecord(new AddiRecord("{}".getBytes(StandardCharsets.UTF_8), new byte[0]));

        assertThrows(HarvesterException.class, jobBuilder::build);
        verify(builderFence).check();
        verify(fileStore).addFile(any(InputStream.class));
        verify(jobStore, never()).addJob(any(JobInputStream.class));
    }

    @Test
    void failedFetchGoesIntoTheCatchAllJobAndStaysOutWhenThatJobFails() throws Exception {
        RecordIdDTO dbcRecord = new RecordIdDTO("d", HarvestOperation.DBC_LIBRARY);
        when(recordService.getRecordData(dbcRecord)).thenThrow(new RecordServiceConnectorException("unavailable"));
        HarvestOperation operation = operation();
        failBuildOf(HarvestOperation.DBC_LIBRARY_CATCH_ALL);

        PartialBatchException failure = assertThrows(PartialBatchException.class,
                () -> operation.executeBatch(List.of(dbcRecord)));

        assertThat("completed", failure.completed(), is(empty()));
    }

    @Test
    void failedFetchIsReturnedWhenTheCatchAllJobIsCreated() throws Exception {
        RecordIdDTO dbcRecord = new RecordIdDTO("d", HarvestOperation.DBC_LIBRARY);
        when(recordService.getRecordData(dbcRecord)).thenThrow(new RecordServiceConnectorException("unavailable"));

        List<RecordIdDTO> completed = operation().executeBatch(List.of(dbcRecord));

        assertThat("completed", completed, contains(dbcRecord));
        assertThat("job builders", jobBuilders.keySet(), contains(HarvestOperation.DBC_LIBRARY_CATCH_ALL));
    }

    private static HarvesterJobBuilder jobBuilder() {
        HarvesterJobBuilder jobBuilder = mock(HarvesterJobBuilder.class);
        when(jobBuilder.build()).thenReturn(Optional.of(new JobInfoSnapshot()));
        return jobBuilder;
    }

    private void failBuildOf(int submitter) {
        HarvesterJobBuilder failing = mock(HarvesterJobBuilder.class);
        when(failing.build()).thenThrow(new HarvesterException("job-store unavailable"));
        jobBuilders.put(submitter, failing);
    }

    private HarvestOperation operation() {
        return operation(HarvesterTestUtil.getRRHarvesterConfig());
    }

    /**
     * Creates an operation that unfolds a record into one task per submitter listed for its
     * bibliographic record id, as the IMS and WorldCat operations do, and processes a record whose
     * id is not listed as it is.
     */
    private HarvestOperation operation(RRV3HarvesterConfig config) {
        try {
            return new HarvestOperation("test:0", config, jobBuilderFactory,
                    new TaskRepo(mock(EntityManager.class)), mock(VipCoreConnection.class),
                    HarvestOperationTest.rawRepo3Connector(), recordService, metricRegistry, fence) {
                @Override
                void processRecordHarvestTask(RawRepoRecordHarvestTask task) throws HarvesterException {
                    String bibId = task.getRecordId().getBibliographicRecordId();
                    if (!submittersPerBibId.containsKey(bibId)) {
                        super.processRecordHarvestTask(task);
                        return;
                    }
                    for (int submitter : submittersPerBibId.get(bibId)) {
                        super.processRecordHarvestTask(new RawRepoRecordHarvestTask()
                                .withRecordId(task.getRecordId())
                                .withAddiMetaData(new AddiMetaData()
                                        .withBibliographicRecordId(bibId)
                                        .withSubmitterNumber(submitter)));
                    }
                }
            };
        } catch (QueueException | SQLException | ConfigurationException e) {
            throw new IllegalStateException(e);
        }
    }
}
