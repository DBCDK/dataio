package dk.dbc.dataio.jobstore.service.ejb;

import dk.dbc.dataio.commons.types.Chunk;
import dk.dbc.dataio.commons.types.SinkContent;
import dk.dbc.dataio.jobstore.distributed.ChunkSchedulingStatus;
import dk.dbc.dataio.jobstore.distributed.DependencyTracking;
import dk.dbc.dataio.jobstore.distributed.DependencyTrackingRO;
import dk.dbc.dataio.jobstore.distributed.StatusChangeEvent;
import dk.dbc.dataio.jobstore.distributed.TrackingKey;
import dk.dbc.dataio.jobstore.service.dependencytracking.Acknowledgement;
import dk.dbc.dataio.jobstore.service.dependencytracking.DependencyTrackingService;
import org.eclipse.microprofile.metrics.Counter;
import org.eclipse.microprofile.metrics.MetricRegistry;
import org.eclipse.microprofile.metrics.Tag;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The two sink type sets that decide barrier width, see docs/chunk-scheduling-redesign.md,
 * "Barrier Width - Per-Sink-Type Job Isolation", and the once-only marker on a delivered chunk.
 */
class JobSchedulerBeanTest {
    private static final int JOB_ID = 42;
    private static final int CHUNK_ID = 0;
    private static final int SINK_ID = 7;
    private static final int SUBMITTER = 424242;

    /**
     * Holding a later job's data chunks behind a barrier is meaningless for a sink type that raises
     * no barrier, since there would be no termination chunk for them to wait on. A member of the
     * wider set that is not in the narrower one would close gates that nothing ever reopens.
     */
    @Test
    void fullWidthBarrierIsASubsetOfTerminationChunk() {
        List<SinkContent.SinkType> fullWidthWithoutABarrier = Arrays.stream(SinkContent.SinkType.values())
                .filter(JobSchedulerBean::requiresFullWidthBarrier)
                .filter(sinkType -> !JobSchedulerBean.requiresTerminationChunk(sinkType))
                .toList();

        assertThat("full width sink types that raise no barrier", fullWidthWithoutABarrier, is(List.of()));
    }

    /**
     * Tickle is the only sink type whose job-end work is dataset-wide rather than scoped to its own
     * job, so it is the only one that needs the width the waitingOn barrier has today. Adding a
     * member here holds back every data chunk of every queued job on that sink type, so it is a
     * deliberate decision rather than a default.
     */
    @Test
    void tickleIsTheOnlyFullWidthSinkType() {
        List<SinkContent.SinkType> fullWidth = Arrays.stream(SinkContent.SinkType.values())
                .filter(JobSchedulerBean::requiresFullWidthBarrier)
                .toList();

        assertThat(fullWidth, is(List.of(SinkContent.SinkType.TICKLE)));
    }

    @Test
    void terminationChunkSinkTypesAreUnchanged() {
        List<SinkContent.SinkType> withTermination = Arrays.stream(SinkContent.SinkType.values())
                .filter(JobSchedulerBean::requiresTerminationChunk)
                .toList();

        assertThat(withTermination, is(List.of(SinkContent.SinkType.MARCCONV,
                SinkContent.SinkType.PERIODIC_JOBS, SinkContent.SinkType.TICKLE)));
    }

    /**
     * A chunk that moved on between the query and the write was not rescued, so only the moves the
     * validated status change made are counted.
     */
    @Test
    void rescueChunksLeftReady_countsOnlyTheChunksActuallyMoved() {
        DependencyTrackingService dependencyTrackingService = mock(DependencyTrackingService.class);
        DependencyTrackingRO moved = ready(50, 0, ChunkSchedulingStatus.READY_FOR_DELIVERY);
        DependencyTrackingRO movedOn = ready(50, 1, ChunkSchedulingStatus.READY_FOR_DELIVERY);
        DependencyTrackingRO processing = ready(51, 0, ChunkSchedulingStatus.READY_FOR_PROCESSING);
        when(dependencyTrackingService.getStaleDependencies(eq(ChunkSchedulingStatus.READY_FOR_DELIVERY), any()))
                .thenReturn(List.of(moved, movedOn));
        when(dependencyTrackingService.getStaleDependencies(eq(ChunkSchedulingStatus.READY_FOR_PROCESSING), any()))
                .thenReturn(List.of(processing));
        when(dependencyTrackingService.setValidatedStatus(moved.getKey(), ChunkSchedulingStatus.SCHEDULED_FOR_DELIVERY))
                .thenReturn(Optional.of(mock(StatusChangeEvent.class)));
        when(dependencyTrackingService.setValidatedStatus(movedOn.getKey(), ChunkSchedulingStatus.SCHEDULED_FOR_DELIVERY))
                .thenReturn(Optional.empty());
        when(dependencyTrackingService.setValidatedStatus(processing.getKey(), ChunkSchedulingStatus.SCHEDULED_FOR_PROCESSING))
                .thenReturn(Optional.of(mock(StatusChangeEvent.class)));
        JobSchedulerBean jobSchedulerBean = new JobSchedulerBean(null, null, null, null,
                dependencyTrackingService, null, null);

        JobSchedulerBean.RescueCounts rescued = jobSchedulerBean.rescueChunksLeftReady();

        assertThat(rescued, is(new JobSchedulerBean.RescueCounts(1, 1)));
    }

    /**
     * A delivery whose delete matched nothing does not reach the gate at all.
     * <p>
     * Two concurrent acknowledgements of one chunk both issue the delete, and only one row goes.
     * The count of the job's delivered data chunks belongs to that one: counted twice, it reaches
     * data_chunks_expected while a data chunk is still in flight, and the gate opens early.
     */
    @Test
    void chunkDeliveringDone_nothingDeleted_doesNotAdvanceTheGate() {
        TrackingKey key = new TrackingKey(JOB_ID, CHUNK_ID);
        DependencyTrackingService dependencyTrackingService = mock(DependencyTrackingService.class);
        JobGateBean jobGateBean = mock(JobGateBean.class);
        when(dependencyTrackingService.acknowledgeDelivery(key))
                .thenReturn(new Acknowledgement<>(Optional.empty(), Optional.empty()));
        JobSchedulerBean jobSchedulerBean = new JobSchedulerBean(null, null, null, null,
                dependencyTrackingService, jobGateBean, null);

        jobSchedulerBean.chunkDeliveringDone(new Chunk(JOB_ID, CHUNK_ID, Chunk.Type.DELIVERED));

        verifyNoInteractions(jobGateBean);
    }

    /**
     * A delivery report for a chunk whose row is back in {@code READY_FOR_DELIVERY} means a
     * dispatch sent the chunk's items and then rolled back. The rescue sends the chunk again, so
     * it is delivered twice but is not stuck.
     */
    @Test
    void chunkDeliveringDone_rowBackInReadyForDelivery_countsNothing() {
        Counter stuckChunks = deliverWithRowFoundIn(ChunkSchedulingStatus.READY_FOR_DELIVERY);

        verify(stuckChunks, never()).inc();
    }

    /**
     * On the direct path the delivery dispatch runs inside the processing callback's transaction,
     * so a rollback after the send leaves the row in the processing half rather than in
     * {@code READY_FOR_DELIVERY}. The stale sweep advances the chunk and sends it again, so it is
     * not stuck either.
     */
    @Test
    void chunkDeliveringDone_rowBackInQueuedForProcessing_countsNothing() {
        Counter stuckChunks = deliverWithRowFoundIn(ChunkSchedulingStatus.QUEUED_FOR_PROCESSING);

        verify(stuckChunks, never()).inc();
    }

    /**
     * A row the stale sweep has sent again belongs to a newer attempt, and the chunk is on its way.
     */
    @Test
    void chunkDeliveringDone_rowSentAgainSince_countsNothing() {
        Counter stuckChunks = deliverWithRowFoundIn(ChunkSchedulingStatus.SCHEDULED_FOR_DELIVERY);

        verify(stuckChunks, never()).inc();
    }

    /**
     * Acknowledges a delivery whose delete removed nothing, against a row the lock found in the
     * given status.
     *
     * @return the stuck chunk counter, for the caller to verify
     */
    private Counter deliverWithRowFoundIn(ChunkSchedulingStatus status) {
        TrackingKey key = new TrackingKey(JOB_ID, CHUNK_ID);
        DependencyTrackingService dependencyTrackingService = mock(DependencyTrackingService.class);
        when(dependencyTrackingService.acknowledgeDelivery(key)).thenReturn(new Acknowledgement<>(
                Optional.empty(), Optional.of(new DependencyTracking(key, SINK_ID, SUBMITTER).setStatus(status))));
        JobGateBean jobGateBean = mock(JobGateBean.class);
        JobSchedulerBean jobSchedulerBean = new JobSchedulerBean(null, null, null, null,
                dependencyTrackingService, jobGateBean, null);
        Counter stuckChunks = mock(Counter.class);
        jobSchedulerBean.metricRegistry = mock(MetricRegistry.class);
        when(jobSchedulerBean.metricRegistry.counter(anyString(), any(Tag[].class))).thenReturn(stuckChunks);

        jobSchedulerBean.chunkDeliveringDone(new Chunk(JOB_ID, CHUNK_ID, Chunk.Type.DELIVERED));

        verifyNoInteractions(jobGateBean);
        return stuckChunks;
    }

    private static DependencyTrackingRO ready(int jobId, int chunkId, ChunkSchedulingStatus status) {
        return new DependencyTracking(new TrackingKey(jobId, chunkId), SINK_ID, SUBMITTER).setStatus(status);
    }
}
