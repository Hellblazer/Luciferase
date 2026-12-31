// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.motion;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-026 L1e. Synthetic single-writer loop, one simulated second per sample.
 * E0's prey reach and k (including self), with a leg replacement after every query.
 * Times exclude generating the new leg, checking the answer and reading walk counters.
 */
@Tag("performance")
class MotionCostTest {
    private static final int K = 8;
    private static final double REACH = 84;
    private static final int PERIOD = 50;
    private static final int ROUNDS = 1000 / PERIOD;
    private static final Vec3 ZERO = new Vec3(0, 0, 0);
    private static final Clock CLOCK = Clock.system();
    private static final ThreadMXBean MEMORY = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);

    @Test
    void interleavedNearestAndLegChange() {
        assertNotNull(MEMORY, "requires current-thread allocation counters");
        assertTrue(MEMORY.getCurrentThreadAllocatedBytes() >= 0, "allocation counters unavailable");
        for (int n : new int[]{2000, 10000}) {
            for (boolean crowded : new boolean[]{false, true}) {
                measure(n, crowded);
            }
        }
    }

    private static void measure(int n, boolean crowded) {
        // First replay checks the walk against a scan and warms the code before timing.
        var expected = new long[n * ROUNDS];
        var candidates = new long[expected.length];
        var query = new long[expected.length];
        var change = new long[expected.length];
        var combined = new long[expected.length];
        replay(n, crowded, expected, candidates, null, null);
        replay(n, crowded, expected, candidates, query, change);
        long bytes = replay(n, crowded, expected, candidates, combined, null);

        System.out.printf(Locale.ROOT,
                          "MotionCost n=%d scene=%s seed=42 ops/sim_s=%d scans=%d combined_bytes/sim_s=%d "
                          + "combined_bytes/op=%.1f mean/p50/p95/p99 nearest_ns=%s put_ns=%s combined_ns=%s candidates=%s%n",
                          n, crowded ? "crowded" : "sparse", expected.length, expected.length / 125,
                          bytes, (double) bytes / expected.length, distribution(query), distribution(change),
                          distribution(combined), distribution(candidates));
    }

    private static long replay(int n, boolean crowded, long[] expected, long[] candidates,
                               long[] elapsed, long[] change) {
        var index = MotionIndex.octree(new Grid(ZERO, 2097152, 16));
        var random = new Random(42);
        var ids = new LongEntityID[n];
        var legs = new Leg[n];
        var centres = new Vec3[12];
        Arrays.setAll(centres, i -> uniform(random, 1024));
        for (int i = 0; i < n; i++) {
            var p = crowded ? centres[i % centres.length].plus(gaussian(random, 51.2))
                            : uniform(random, n == 2000 ? 1024 : 2048);
            ids[i] = new LongEntityID(i);
            legs[i] = leg(random, p, 0, 1);
            index.put(ids[i], legs[i]);
        }

        long bytes = 0;
        long previous = 0;
        for (int event = 0; event < expected.length; event++) {
            int i = event % n;
            long t = PERIOD + (long) event * PERIOD / n;
            Vec3 point = legs[i].at(t);
            Leg next = leg(random, point, t, 2 + event / n);
            if (elapsed == null) {
                var hits = index.nearest(point, t, K, REACH);
                // Rotate the sampled observers each round, as both scene sizes divide by 125.
                if (i % 125 == event / n) {
                    checkScan(legs, point, t, hits);
                }
                assertEquals(hits, index.nearest(point, t, K, REACH));
                expected[event] = fingerprint(hits);
                index.put(ids[i], next);
            } else {
                long before = MEMORY.getCurrentThreadAllocatedBytes();
                long start = CLOCK.nanoTime();
                var hits = index.nearest(point, t, K, REACH);
                long middle = change == null ? 0 : CLOCK.nanoTime();
                index.put(ids[i], next);
                long end = CLOCK.nanoTime();
                bytes += MEMORY.getCurrentThreadAllocatedBytes() - before;
                if (change == null) {
                    elapsed[event] = end - start;
                } else {
                    elapsed[event] = middle - start;
                    change[event] = end - middle;
                    long total = index.stats().legsEvaluated();
                    candidates[event] = total - previous;
                    previous = total;
                }
                assertEquals(expected[event], fingerprint(hits));
            }
            legs[i] = next;
        }
        assertEquals((elapsed == null ? 2L : 1L) * expected.length, index.stats().queries());
        assertTrue(index.stats().legsEvaluated() >= index.stats().queries(), "each query contains its observer");
        return bytes;
    }

    // Offset the scene from the world walls. A quarter rest and a quarter burst on each draw.
    private static Vec3 uniform(Random random, int side) {
        return new Vec3(4096 + random.nextDouble() * side, 4096 + random.nextDouble() * side,
                        4096 + random.nextDouble() * side);
    }

    private static Vec3 gaussian(Random random, double scale) {
        return new Vec3(random.nextGaussian(), random.nextGaussian(), random.nextGaussian()).times(scale);
    }

    private static Leg leg(Random random, Vec3 p, long t, long version) {
        Vec3 velocity = switch (random.nextInt(4)) {
            case 0 -> ZERO;
            case 1 -> gaussian(random, 160);
            default -> gaussian(random, 20);
        };
        return new Leg(p, velocity, t, t + 2 * PERIOD, version, List.of());
    }

    private record Entry(int id, double square) {}

    private static void checkScan(Leg[] legs, Vec3 point, long t, List<TimedWalk.Hit<LongEntityID>> hits) {
        var scan = new ArrayList<Entry>();
        for (int i = 0; i < legs.length; i++) {
            double d = point.distanceSquared(legs[i].at(t));
            if (d <= REACH * REACH) {
                scan.add(new Entry(i, d));
            }
        }
        scan.sort(Comparator.comparingDouble(Entry::square).thenComparingInt(Entry::id));
        assertEquals(Math.min(K, scan.size()), hits.size());
        for (int i = 0; i < hits.size(); i++) {
            var e = scan.get(i);
            var hit = hits.get(i);
            assertEquals(e.id(), hit.id().getValue());
            assertEquals(e.square(), hit.distanceSquared());
            assertEquals(legs[e.id()].at(t), hit.position());
        }
    }

    private static long fingerprint(List<TimedWalk.Hit<LongEntityID>> hits) {
        long hash = hits.size();
        for (var hit : hits) {
            hash = 31 * hash + hit.id().getValue();
            hash = 31 * hash + Double.doubleToLongBits(hit.distanceSquared());
            hash = 31 * hash + hit.position().hashCode();
        }
        return hash;
    }

    private static String distribution(long[] samples) {
        Arrays.sort(samples);
        int n = samples.length;
        return String.format(Locale.ROOT, "%.1f/%d/%d/%d", Arrays.stream(samples).average().orElseThrow(),
                             samples[n / 2 - 1], samples[n * 95 / 100 - 1], samples[n * 99 / 100 - 1]);
    }
}
