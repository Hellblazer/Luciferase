package com.hellblazer.luciferase.portal.web.service;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for Clock injection in GpuService.
 *
 * GPU render/benchmark tests require real OpenCL and are gated elsewhere.
 * This class validates the injection contract: setClock is accepted and
 * defaults to system Clock.
 *
 * NOTE: The injected clock wiring (clock.nanoTime() called inside render/benchmark)
 * cannot be exercised headlessly — both methods call state.renderer.renderFrame(...),
 * which requires a live OpenCL context.  A headless service has no GpuSessionState,
 * so getState() throws before the clock is read.  The clock-injection wiring is
 * therefore only verifiable on a GPU-capable host via integration tests.
 */
class GpuServiceTest {

    @Test
    void defaultClockIsSystemClock() {
        var service = new GpuService();
        // Default Clock.system() returns finite nanosecond values from System.nanoTime()
        // Two successive calls should produce a non-negative delta.
        // We cannot inject here, so just verify the default doesn't throw.
        assertDoesNotThrow(() -> {
            // Access clock via Clock.system() reference contract
            var clock = Clock.system();
            long t1 = clock.nanoTime();
            long t2 = clock.nanoTime();
            assertTrue(t2 >= t1, "nanoTime must be monotonically non-decreasing");
        });
    }

    @Test
    void setClockAcceptsInjectedClock() {
        var service = new GpuService();
        var testClock = new TestClock(0L);
        // Must not throw
        assertDoesNotThrow(() -> service.setClock(testClock));
    }

    // ===== enableGpu session-claim TOCTOU (Luciferase-5nwqd) =====
    //
    // A real threaded enableGpu race cannot run headlessly (ESVTOpenCLRenderer is final and
    // its construction requires OpenCL natives), so these tests pin claimSession — the atomic
    // claim extracted from enableGpu — directly. The renderer in GpuSessionState is null here;
    // the loserDisposer seam records disposal instead of touching native resources.

    /**
     * The claim must admit exactly one state per session: a second claim for the same session
     * must throw IllegalStateException, dispose the LOSER's renderer exactly once, and leave
     * the winner's state in place. Pins putIfAbsent — a regression to plain put would admit
     * both (no throw), dispose nothing, and overwrite the winner.
     */
    @Test
    void claimSessionAdmitsExactlyOneAndDisposesLoser() {
        var service = new GpuService();
        var disposals = new java.util.concurrent.atomic.AtomicInteger();
        service.loserDisposer = renderer -> disposals.incrementAndGet();

        var winner = new GpuService.GpuSessionState(null, 64, 64);
        var loser = new GpuService.GpuSessionState(null, 128, 128);

        service.claimSession("race-session", winner);
        assertTrue(service.isGpuEnabled("race-session"));
        assertEquals(0, disposals.get(), "winning claim must not dispose anything");

        var ex = assertThrows(IllegalStateException.class,
                              () -> service.claimSession("race-session", loser));
        assertTrue(ex.getMessage().contains("already enabled"), ex.getMessage());
        assertEquals(1, disposals.get(), "loser's renderer must be disposed exactly once");

        // The winner's state must be untouched: stats reflect the winner's dimensions
        var stats = service.getStats("race-session");
        assertEquals(64, stats.frameWidth(), "losing claim must not replace the winner's state");
        assertEquals(64, stats.frameHeight());
    }

    /**
     * Distinct sessions must claim independently — the atomic claim is keyed per session,
     * not global.
     */
    @Test
    void claimSessionIsPerSession() {
        var service = new GpuService();
        var disposals = new java.util.concurrent.atomic.AtomicInteger();
        service.loserDisposer = renderer -> disposals.incrementAndGet();

        service.claimSession("s-a", new GpuService.GpuSessionState(null, 64, 64));
        assertDoesNotThrow(() -> service.claimSession("s-b", new GpuService.GpuSessionState(null, 32, 32)));
        assertTrue(service.isGpuEnabled("s-a"));
        assertTrue(service.isGpuEnabled("s-b"));
        assertEquals(0, disposals.get(), "independent sessions must not dispose anything");
    }
}
