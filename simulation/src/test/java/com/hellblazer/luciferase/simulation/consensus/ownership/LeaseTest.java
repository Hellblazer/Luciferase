/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.common.time.Clock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/** A node's lease and a member's watch over the others, each on a clock that the test moves. */
@Timeout(60)
class LeaseTest {

    private static final long RUN = 10;

    /** A clock whose two sides the test can move apart. */
    static final class TwoClocks implements Clock {
        long nanos = -5_000_000_000L;            // a monotonic clock may start anywhere
        long millis = 1_000_000;

        void seconds(double seconds) {
            nanos += (long) (seconds * 1e9);
            millis += (long) (seconds * 1e3);
        }

        @Override
        public long currentTimeMillis() {
            return millis;
        }

        @Override
        public long nanoTime() {
            return nanos;
        }
    }

    private final TwoClocks     clock = new TwoClocks();
    private final OwnershipMaps maps  = new OwnershipMaps();
    private final Lease         lease = new Lease(A, LeaseTimes.DEFAULT, clock);
    private final SilenceWatch  watch = new SilenceWatch(A, LeaseTimes.DEFAULT, clock);
    private       long          height;

    private static Batch batch(Digest node, long run, long sequence, Silent... silent) {
        return new Batch(Batch.FORMAT, new BatchId(node, run, sequence), false, List.of(), null, 0, List.of(), List.of(),
                         List.of(), List.of(), List.of(silent), 0);
    }

    private void apply(Batch batch) {
        maps.apply(batch, ++height);
    }

    private void submitAndApply(long sequence) {
        var batch = batch(A, RUN, sequence);
        lease.submitting(List.of(batch));
        watch.submitting(List.of(batch));
        apply(batch);
    }

    @Test
    void itLastsFromTheFirstSubmissionAndCountsOnceTheBatchIsApplied() {
        var opening = batch(A, RUN, 0);
        lease.submitting(List.of(opening));
        clock.seconds(5);
        assertFalse(lease.held(maps), "not applied yet");
        lease.submitting(List.of(opening));      // again, because the first submission ended
        clock.seconds(5);
        apply(opening);
        assertTrue(lease.held(maps));
        clock.seconds(9.9);
        assertTrue(lease.held(maps));
        clock.seconds(0.2);
        assertFalse(lease.held(maps), "20 seconds after the first submission, 10 after it was applied");
    }

    @Test
    void aBatchThatIsAppliedTooLateRenewsNothingAndALaterOneBringsTheLeaseBack() {
        submitAndApply(0);
        var late = batch(A, RUN, 1);
        lease.submitting(List.of(late));
        clock.seconds(21);
        apply(late);
        assertFalse(lease.held(maps));
        submitAndApply(2);
        assertTrue(lease.held(maps));
    }

    @Test
    void theLatestSubmissionCountsWhateverTheOrderOfTheLog() {
        var first = batch(A, RUN, 1);
        var second = batch(A, RUN, 2);
        apply(batch(A, RUN, 0));
        lease.submitting(List.of(first));
        clock.seconds(10);
        lease.submitting(List.of(second));
        apply(second);
        assertTrue(lease.held(maps));
        apply(first);
        clock.seconds(15);
        assertTrue(lease.held(maps));
    }

    @Test
    void aMachineThatWasSuspendedDoesNotTrustItsMonotonicClock() {
        submitAndApply(0);
        clock.nanos += 1_000_000_000L;
        clock.millis += 60_000;
        assertFalse(lease.held(maps));
        submitAndApply(1);
        assertTrue(lease.held(maps), "a batch submitted since then renews it");
        clock.millis -= 60_000;
        assertFalse(lease.held(maps), "whichever way they come apart");
    }

    @Test
    void anEvictedRunRenewsNothing() {
        submitAndApply(0);
        apply(batch(B, 20, 0));
        apply(batch(C, 30, 0));
        clock.seconds(25);
        var late = batch(A, RUN, 1);
        lease.submitting(List.of(late));
        apply(batch(B, 20, 1, new Silent(A, RUN, 1)));
        apply(batch(C, 30, 1, new Silent(A, RUN, 1)));
        apply(late);
        assertFalse(lease.held(maps));
        var opening = batch(A, RUN + 1, 0);
        lease.submitting(List.of(opening));
        apply(opening);
        assertTrue(lease.held(maps));
    }

    @Test
    void aBeatIsDueTwoSecondsAfterTheLastNewBatch() {
        assertTrue(lease.beatDue());
        var batch = batch(A, RUN, 0);
        lease.submitting(List.of(batch));
        assertFalse(lease.beatDue());
        clock.seconds(1.5);
        lease.submitting(List.of(batch));
        clock.seconds(0.5);
        assertTrue(lease.beatDue(), "a repeated batch is no new one");
    }

    @Test
    void timesThatWouldLetTwoNodesRunAnEntityAreRefused() {
        var two = Duration.ofSeconds(2);
        var twenty = Duration.ofSeconds(20);
        var second = Duration.ofSeconds(1);
        assertThrows(IllegalArgumentException.class, () -> new LeaseTimes(two, twenty, twenty, Duration.ZERO));
        assertThrows(IllegalArgumentException.class,
                     () -> new LeaseTimes(two, twenty, Duration.ofSeconds(21), second));
        assertThrows(IllegalArgumentException.class, () -> new LeaseTimes(two, two, twenty, second));
        assertThrows(IllegalArgumentException.class, () -> new LeaseTimes(Duration.ZERO, two, twenty, second));
    }

    @Test
    void aNodeIsSilentAfterTwentyTwoSecondsAndThreeOwnBatchesSinceItsLastBeat() {
        submitAndApply(0);
        apply(batch(B, 20, 0));
        assertEquals(List.of(), watch.silent(maps));
        clock.seconds(23);
        assertEquals(List.of(), watch.silent(maps), "the log may have stood still");
        submitAndApply(1);
        submitAndApply(2);
        assertEquals(List.of(), watch.silent(maps));
        submitAndApply(3);
        assertEquals(List.of(new Silent(B, 20, 1)), watch.silent(maps));
        // A beat starts it all again.
        apply(batch(B, 20, 1));
        assertEquals(List.of(), watch.silent(maps));
        submitAndApply(4);
        submitAndApply(5);
        submitAndApply(6);
        clock.seconds(21.9);
        assertEquals(List.of(), watch.silent(maps));
        clock.seconds(0.1);
        assertEquals(List.of(new Silent(B, 20, 2)), watch.silent(maps));
    }

    @Test
    void ownBatchesSubmittedBeforeTheBeatWasSeenDoNotCount() {
        submitAndApply(0);
        var early = List.of(batch(A, RUN, 1), batch(A, RUN, 2), batch(A, RUN, 3));
        watch.submitting(early);
        apply(batch(B, 20, 0));
        watch.silent(maps);
        clock.seconds(30);
        early.forEach(this::apply);
        assertEquals(List.of(), watch.silent(maps), "a log that stood still goes on");
    }

    @Test
    void whatThisMemberHasSaidOrAnEvictionHasSettledIsNotSaidAgain() {
        submitAndApply(0);
        apply(batch(B, 20, 0));
        apply(batch(C, 30, 0));
        watch.silent(maps);
        clock.seconds(30);
        for (int i = 1; i < 4; i++) {
            submitAndApply(i);
        }
        var b = new Silent(B, 20, 1);
        var c = new Silent(C, 30, 1);
        var both = watch.silent(maps);
        assertEquals(2, both.size());
        assertTrue(both.containsAll(List.of(b, c)));
        apply(batch(A, RUN, 4, b));
        assertEquals(List.of(c), watch.silent(maps));
        // C is there after all and names B too: B is evicted and C has a new beat.
        apply(batch(C, 30, 1, b));
        assertEquals(List.of(), watch.silent(maps));
        assertTrue(maps.ownership().isEvicted(B));
    }
}
