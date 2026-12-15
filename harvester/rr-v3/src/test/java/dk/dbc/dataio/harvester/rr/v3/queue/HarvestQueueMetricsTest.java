package dk.dbc.dataio.harvester.rr.v3.queue;

import dk.dbc.dataio.harvester.types.WorkerKey.Priority;
import org.eclipse.microprofile.metrics.Metadata;
import org.eclipse.microprofile.metrics.MetricFilter;
import org.eclipse.microprofile.metrics.MetricID;
import org.eclipse.microprofile.metrics.MetricRegistry;
import org.eclipse.microprofile.metrics.MetricUnits;
import org.eclipse.microprofile.metrics.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.Supplier;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class HarvestQueueMetricsTest {
    private static final Instant NOW = Instant.parse("2026-12-15T10:00:00Z");
    private static final Tag CONFIG = new Tag("config", "config");
    private static final Tag HIGH = new Tag("priority", "high");

    private final MetricRegistry registry = mock(MetricRegistry.class);
    private final HarvestQueueIngest ingest = mock(HarvestQueueIngest.class);
    private final HarvestQueueMetrics metrics = new HarvestQueueMetrics(registry, Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void pendingGaugesReadTheLastCountOfTheIngest() {
        when(ingest.pending(Priority.HIGH)).thenReturn(OptionalInt.of(5));
        when(ingest.oldestPending(Priority.HIGH)).thenReturn(Optional.of(NOW.minusSeconds(90)));

        metrics.registerPending("config", ingest, List.of(Priority.HIGH));

        assertThat("pending", gauge(HarvestQueueMetrics.PENDING.getName()).get(), is(5));
        assertThat("oldest age", gauge(HarvestQueueMetrics.OLDEST_AGE.getName()).get(), is(90L));
    }

    @Test
    void pendingGaugesAreZeroBeforeTheFirstCount() {
        when(ingest.pending(Priority.HIGH)).thenReturn(OptionalInt.empty());
        when(ingest.oldestPending(Priority.HIGH)).thenReturn(Optional.empty());

        metrics.registerPending("config", ingest, List.of(Priority.HIGH));

        assertThat("pending", gauge(HarvestQueueMetrics.PENDING.getName()).get(), is(0));
        assertThat("oldest age", gauge(HarvestQueueMetrics.OLDEST_AGE.getName()).get(), is(0L));
    }

    @Test
    void rowsInFlightGaugeIsRegisteredOncePerConfigAndPriority() {
        HarvestQueueMetrics.Recorder config = metrics.recorderFor("config");

        config.rowsLocked(Priority.HIGH, 10);
        config.rowsLocked(Priority.HIGH, 5);
        config.rowsReleased(Priority.HIGH, 10);

        assertThat("rows in flight", gauge(HarvestQueueMetrics.ROWS_IN_FLIGHT.getName()).get(), is(5));
        verify(registry, times(1)).gauge(eq(HarvestQueueMetrics.ROWS_IN_FLIGHT), any(Supplier.class), eq(CONFIG), eq(HIGH));
    }

    @Test
    void rowsInFlightGaugeIsRegisteredAgainAfterUnregister() {
        HarvestQueueMetrics.Recorder config = metrics.recorderFor("config");
        config.rowsLocked(Priority.HIGH, 10);

        metrics.unregister("config");
        config.rowsLocked(Priority.HIGH, 1);

        verify(registry, times(2)).gauge(eq(HarvestQueueMetrics.ROWS_IN_FLIGHT), any(Supplier.class), eq(CONFIG), eq(HIGH));
        assertThat("rows in flight", gauge(HarvestQueueMetrics.ROWS_IN_FLIGHT.getName()).get(), is(1));
    }

    @Test
    void onlyTheAgeAndTheLockDurationHaveAUnit() {
        assertThat("pending", HarvestQueueMetrics.PENDING.unit(), is(Optional.empty()));
        assertThat("merged", HarvestQueueMetrics.MERGED.unit(), is(Optional.empty()));
        assertThat("rows in flight", HarvestQueueMetrics.ROWS_IN_FLIGHT.unit(), is(Optional.empty()));
        assertThat("locks lost", HarvestQueueMetrics.LOCKS_LOST.unit(), is(Optional.empty()));
        assertThat("oldest age", HarvestQueueMetrics.OLDEST_AGE.unit(), is(Optional.of(MetricUnits.SECONDS)));
        assertThat("lock duration", HarvestQueueMetrics.LOCK_DURATION.unit(), is(Optional.of(MetricUnits.NANOSECONDS)));
    }

    @Test
    void noMergedRowsCountsNothing() {
        metrics.recorderFor("config").merged(Priority.HIGH, 0);

        verifyNoInteractions(registry);
    }

    @Test
    void unregisterRemovesTheGaugesOfTheConfigOnly() {
        metrics.unregister("config");

        ArgumentCaptor<MetricFilter> filter = ArgumentCaptor.forClass(MetricFilter.class);
        verify(registry).removeMatching(filter.capture());
        assertThat("pending of the config", filter.getValue().matches(
                new MetricID(HarvestQueueMetrics.PENDING.getName(), CONFIG, HIGH), null), is(true));
        assertThat("rows in flight of the config", filter.getValue().matches(
                new MetricID(HarvestQueueMetrics.ROWS_IN_FLIGHT.getName(), CONFIG, HIGH), null), is(true));
        assertThat("pending of another config", filter.getValue().matches(
                new MetricID(HarvestQueueMetrics.PENDING.getName(), new Tag("config", "other"), HIGH), null), is(false));
        assertThat("counter of the config", filter.getValue().matches(
                new MetricID(HarvestQueueMetrics.MERGED.getName(), CONFIG, HIGH), null), is(false));
    }

    /**
     * Returns the supplier of the gauge last registered with the given name.
     */
    @SuppressWarnings("unchecked")
    private Supplier<Number> gauge(String name) {
        ArgumentCaptor<Metadata> metadata = ArgumentCaptor.forClass(Metadata.class);
        ArgumentCaptor<Supplier<Number>> supplier = ArgumentCaptor.forClass(Supplier.class);
        verify(registry, atLeastOnce()).gauge(metadata.capture(), supplier.capture(), any(Tag[].class));
        for (int i = metadata.getAllValues().size() - 1; i >= 0; i--) {
            if (metadata.getAllValues().get(i).getName().equals(name)) {
                return supplier.getAllValues().get(i);
            }
        }
        throw new AssertionError("No gauge " + name);
    }
}
