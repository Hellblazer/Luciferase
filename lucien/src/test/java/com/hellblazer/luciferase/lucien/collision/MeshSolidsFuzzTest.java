// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3d;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Many small inputs for the two parts that go round until they are done: the cutting, and the matching of corners within
 * a tolerance. Each input runs under a watchdog, so that one the build does not end on fails and names its seed.
 * {@code -Dmeshsolids.fuzz=100} runs a hundred times as many.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MeshSolidsFuzzTest {

    private static final int TIMES = Integer.getInteger("meshsolids.fuzz", 1);

    @Test
    void cuttingEndsAndAddsUp() {
        try (var watchdog = new Watchdog()) {
            var pieces = 0L;
            for (var seed = 0; seed < 1_000 * TIMES; seed++) {
                var kind = new String[] { "lattice", "flat", "random", "nearplane" }[seed % 4];
                var input = MeetTest.kind(kind, 1_000_000 + seed);
                var at = seed;
                pieces += watchdog.run(60, kind + " seed " + seed,
                                       () -> MeetCheck.check(input.corners(), input.triangles(), kind + " " + at));
            }
            assertThat(pieces).isGreaterThan(1_000);
        }
    }

    /**
     * Boxes whose triangles do not share their corners, each corner moved as much as one float step, near the origin and
     * far out: the matching has to make them one again. Now and then a triangle is split at a place along a side, which
     * then has to be cut there. Moved two steps, most such boxes read open, here as in the design's own harness.
     */
    @Test
    void cornersAFewLastPlacesApartAreMatched() {
        var open = 0;
        var runs = 1_500 * TIMES;
        try (var watchdog = new Watchdog()) {
            for (var seed = 0; seed < runs; seed++) {
                var r = new Random(seed);
                var far = new float[] { 0, 1e3f, 1e5f, 16_777_216f }[r.nextInt(4)];
                var mesh = SolidFixtures.shaken(r, far);
                var centre = new Point3d(far + 8, far + 8, far + 8);
                var solids = watchdog.run(60, "seed " + seed, () -> MeshSolids.of(mesh));
                assertThat(solids.fallback()).as("seed %d", seed).isEqualTo(MeshSolids.Fallback.NONE);
                open += solids.inside(centre) ? 0 : 1;
            }
        }
        // far out, a float step is an eighth of the box: a few stay open
        assertThat(open).as("shaken boxes read open of %d", runs).isLessThanOrEqualTo(runs / 100);
    }
}
