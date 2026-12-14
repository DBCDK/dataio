package dk.dbc.dataio.harvester.rr.v3;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

class ConfigRunsTest {
    private static final long CONFIG = 42;
    private static final Instant T0 = Instant.parse("2026-12-01T10:00:00Z");
    private static final Duration RETRY_DELAY = Duration.ofSeconds(30);

    private final ConfigRuns runs = new ConfigRuns("Test", RETRY_DELAY);

    @Test
    void configWithoutRunMayStart() {
        assertThat(runs.mayStart(CONFIG, T0), is(true));
    }

    @Test
    void runInProgressBlocksANewStart() {
        runs.started(CONFIG, new CompletableFuture<>());

        runs.collectEnded(T0);

        assertThat(runs.mayStart(CONFIG, T0), is(false));
    }

    @Test
    void endedRunAllowsANewStartAtOnce() {
        runs.started(CONFIG, CompletableFuture.completedFuture(10));

        runs.collectEnded(T0);

        assertThat(runs.mayStart(CONFIG, T0), is(true));
    }

    @Test
    void failedRunHoldsTheConfigBackForTheRetryDelay() {
        runs.started(CONFIG, CompletableFuture.failedFuture(new IllegalStateException("job-store unavailable")));

        runs.collectEnded(T0);

        assertThat("just before the delay ends", runs.mayStart(CONFIG, T0.plus(RETRY_DELAY).minusMillis(1)), is(false));
        assertThat("when the delay ends", runs.mayStart(CONFIG, T0.plus(RETRY_DELAY)), is(true));
    }

    @Test
    void failedStartHoldsTheConfigBackForTheRetryDelay() {
        runs.failedToStart(CONFIG, T0, new IllegalStateException("no data source"));

        assertThat("just before the delay ends", runs.mayStart(CONFIG, T0.plus(RETRY_DELAY).minusMillis(1)), is(false));
        assertThat("when the delay ends", runs.mayStart(CONFIG, T0.plus(RETRY_DELAY)), is(true));
    }

    @Test
    void failureHoldsBackOnlyItsOwnConfig() {
        runs.failedToStart(CONFIG, T0, new IllegalStateException("no data source"));

        assertThat(runs.mayStart(CONFIG + 1, T0), is(true));
    }
}
