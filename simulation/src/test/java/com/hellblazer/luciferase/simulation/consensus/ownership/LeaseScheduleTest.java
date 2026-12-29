/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.common.time.Clock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.*;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * While any member holds a node to be evicted, does that node still run its entities? (RDR-025, "Why no entity runs
 * twice".)
 * <p>
 * Five nodes decide with the real rules on random schedules. Their clocks run at rates up to 1% off. The log delays,
 * loses, repeats and reorders batches and can stand still, a node can be cut off, lag behind or be suspended with its
 * monotonic clock, and an evicted node comes back with a new run. Each broken variant has to be caught, or the
 * search shows nothing.
 */
@Timeout(300)
class LeaseScheduleTest {

    private static final int  SEEDS    = Integer.getInteger("lease.seeds", 60);
    private static final int  STEP     = 200;                              // milliseconds
    private static final long DURATION = 300_000;

    private enum Variant {
        CORRECT,
        /** The lease counts from the moment the node applied the batch. */
        FROM_APPLICATION,
        /** Members lose patience before the lease is over. */
        IMPATIENT,
        /** The wall clock shows nothing of a suspension, so the node cannot notice it. */
        BLIND_TO_SUSPENSION
    }

    static SubmitRule.Decision decide(Digest self, OwnershipMaps maps, Outbox outbox, boolean leased, long freshRun,
                                      boolean beatDue, List<Silent> silent, Set<BatchId> ended) {
        var members = Set.of(A, B, C, P, Q);
        var node = new RunRule.NodeView(true, self, maps, outbox, new HandoverStates(self), new RegionStates(self), Set.of(),
                                        leased);
        return SubmitRule.decide(
        new SubmitRule.Inputs(node, new CreatedEntities(() -> "none").snapshot(), Map.of(), false, List.of(), freshRun,
                              null, 0, List.of(), List.of(), List.of(), null, beatDue,
                              silent, ended, members, members, 8, 1 << 16));
    }

    /** What a search saw. */
    private static final class Seen {
        int evictions, returns, pauses, violations;
    }

    private static final Digest Q = other();

    private static Digest other() {
        var words = P.getLongs().clone();
        words[0] ^= 0x5555;
        return new Digest(com.hellblazer.delos.cryptography.DigestAlgorithm.fromDigestCode(P.digestCode()), words);
    }

    private static final class Node implements Clock {
        final Digest        self;
        final double        rate;
        final Lease         lease;
        final SilenceWatch  watch;
        final OwnershipMaps maps = new OwnershipMaps();
        final Variant       variant;
        Outbox              outbox;
        long                nextRun;
        double              nanos;
        double              millis;
        int                 applied;
        long                suspendedUntil, cutOffUntil, lagsUntil;
        boolean             ran;
        /** For the variant that takes the wrong moment. */
        final Map<BatchId, Batch> own = new HashMap<>();
        final Map<BatchId, Long>  deadlines = new LinkedHashMap<>();

        Node(Digest self, long run, Random random, Variant variant) {
            this.self = self;
            this.variant = variant;
            rate = 0.99 + 0.02 * random.nextDouble();
            nanos = random.nextInt();
            millis = 1e12 + random.nextInt(1000);
            outbox = Outbox.start(run);
            nextRun = run + 1;
            lease = new Lease(self, LeaseTimes.DEFAULT, this);
            var impatient = new LeaseTimes(Duration.ofSeconds(2), Duration.ofSeconds(8), Duration.ofSeconds(10),
                                           Duration.ofSeconds(1));
            watch = new SilenceWatch(self, variant == Variant.IMPATIENT ? impatient : LeaseTimes.DEFAULT, this);
        }

        @Override
        public long nanoTime() {
            return (long) nanos;
        }

        @Override
        public long currentTimeMillis() {
            return (long) millis;
        }

        void pass(long real, boolean suspended) {
            if (!suspended) {
                nanos += real * rate * 1e6;
            }
            if (!suspended || variant != Variant.BLIND_TO_SUSPENSION) {
                millis += real * rate;
            }
        }

        void apply(Batch batch, long height) {
            var result = maps.apply(batch, height);
            outbox = outbox.report(batch.id(), result);
            if (variant == Variant.FROM_APPLICATION && result.status() == ApplyResult.Status.APPLIED
                && own.containsKey(batch.id())) {
                lease.submitting(List.of(batch));
            }
        }

        boolean runs() {
            return outbox.isOpen(self, maps) && lease.held(maps);
        }
    }

    private record Sent(long due, Batch batch) {
    }

    private static void run(long seed, Variant variant, Seen seen) {
        var random = new Random(seed);
        var nodes = new ArrayList<Node>();
        for (var self : List.of(A, B, C, P, Q)) {
            nodes.add(new Node(self, 1 + 1000L * nodes.size(), random, variant));
        }
        var log = new ArrayList<Batch>();
        var sent = new ArrayList<Sent>();
        long standsUntil = 0;
        for (long now = 0; now < DURATION; now += STEP) {
            if (random.nextInt(300) == 0) {
                standsUntil = now + random.nextInt(40_000);
            }
            if (now >= standsUntil) {
                for (var iterator = sent.iterator(); iterator.hasNext(); ) {
                    var next = iterator.next();
                    if (next.due() <= now) {
                        log.add(next.batch());
                        iterator.remove();
                    }
                }
            }
            for (var node : nodes) {
                boolean suspended = now < node.suspendedUntil;
                node.pass(STEP, suspended);
                if (random.nextInt(1500) == 0) {
                    node.suspendedUntil = now + random.nextInt(50_000);
                }
                if (random.nextInt(1000) == 0) {
                    node.cutOffUntil = now + random.nextInt(60_000);
                }
                if (random.nextInt(500) == 0) {
                    node.lagsUntil = now + random.nextInt(25_000);
                }
                if (suspended) {
                    continue;
                }
                if (now >= node.cutOffUntil && now >= node.lagsUntil) {
                    while (node.applied < log.size()) {
                        node.apply(log.get(node.applied), ++node.applied);
                    }
                }
                tick(node, now, random, sent);
            }
            check(nodes, now, seen);
        }
    }

    private static void tick(Node node, long now, Random random, List<Sent> sent) {
        var silent = node.watch.silent(node.maps);
        var ended = new HashSet<BatchId>();
        node.deadlines.forEach((id, deadline) -> {
            if (now >= deadline) {
                ended.add(id);
            }
        });
        var decision = decide(node.self, node.maps, node.outbox, node.lease.held(node.maps), node.nextRun,
                              node.lease.beatDue(), silent, ended);
        if (decision.outbox().run() == node.nextRun) {
            node.nextRun++;
        }
        node.outbox = decision.outbox();
        if (node.variant == Variant.FROM_APPLICATION) {
            decision.submit().forEach(b -> node.own.put(b.id(), b));
        } else {
            node.lease.submitting(decision.submit());
        }
        node.watch.submitting(decision.submit());
        for (var batch : decision.submit()) {
            node.deadlines.put(batch.id(), now + 5_000);
            // A node that is cut off hands its batches to nobody; another one's can be lost, or arrive twice.
            for (int copies = now < node.cutOffUntil ? 0 : random.nextInt(8) == 0 ? random.nextInt(3) : 1; copies > 0;
                 copies--) {
                sent.add(new Sent(now + 200 + random.nextInt(random.nextInt(10) == 0 ? 15_000 : 2_000), batch));
            }
        }
    }

    private static void check(List<Node> nodes, long now, Seen seen) {
        for (var node : nodes) {
            // A suspended node computes nothing; it asks when it wakes up.
            boolean runs = now >= node.suspendedUntil && node.runs();
            if (node.ran && !runs) {
                seen.pauses++;
            } else if (!node.ran && runs) {
                seen.returns++;
            }
            node.ran = runs;
            if (node.maps.ownership().isEvicted(node.self)) {
                seen.evictions++;
            }
            if (runs && nodes.stream()
                             .anyMatch(o -> o.maps.ownership().isClosed(node.self, node.outbox.run()))) {
                seen.violations++;
            }
        }
    }

    private static Seen search(Variant variant) {
        var seen = new Seen();
        for (long seed = 0; seed < SEEDS; seed++) {
            run(seed, variant, seen);
            if (variant == Variant.CORRECT) {
                assertEquals(0, seen.violations, "a node runs that another one holds to be evicted, seed " + seed);
            }
        }
        return seen;
    }

    @Test
    void noNodeRunsWhileAnotherHoldsItToBeEvicted() {
        var seen = search(Variant.CORRECT);
        assertTrue(seen.evictions > 10 && seen.pauses > 50 && seen.returns > 50,
                   "the schedules evict nodes and nodes come back: " + seen.evictions + ", " + seen.pauses + ", "
                   + seen.returns);
    }

    @Test
    void aLeaseThatCountsFromTheApplicationIsCaught() {
        assertTrue(search(Variant.FROM_APPLICATION).violations > 0);
    }

    @Test
    void membersThatLosePatienceBeforeTheLeaseEndsAreCaught() {
        assertTrue(search(Variant.IMPATIENT).violations > 0);
    }

    @Test
    void aSuspensionThatTheNodeCannotNoticeIsCaught() {
        assertTrue(search(Variant.BLIND_TO_SUSPENSION).violations > 0);
    }
}
