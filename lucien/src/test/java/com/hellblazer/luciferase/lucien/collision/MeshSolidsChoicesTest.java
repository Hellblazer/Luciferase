// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.collision.SolidFixtures.Mesh;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import javax.vecmath.Point3d;
import java.util.Arrays;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * The behaviour the owner chose where a mesh's triangles do not settle what is solid (T2
 * {@code mesh-side-test-r3-owner-decision-2026-12-31}). Falling back to open sheets over budget is in
 * {@link MeshSolidsTest}.
 */
@Timeout(60)
class MeshSolidsChoicesTest {

    /** A box given across the joint of two touching blocks reads solid, however it is cut. */
    @Test
    void boxAcrossTheJointOfTouchingBlocksIsSolid() {
        for (var seed = 0; seed < 20; seed++) {
            var r = new Random(seed);
            var mesh = new Mesh().hex(SolidFixtures.boxCorners(0, 0, 0, 2, 2, 2), r)
                                 .hex(SolidFixtures.boxCorners(2, 0, 0, 4, 2, 2), r)
                                 .hex(SolidFixtures.boxCorners(1, .5, .5, 3, 1.5, 1.5), r);
            var solids = MeshSolids.of(mesh.scrambled(r));
            assertThat(solids.inside(new Point3d(1.6, 1.03, .97))).as("seed %d", seed).isTrue();
            assertThat(solids.inside(new Point3d(2.4, 1.03, .97))).as("seed %d", seed).isTrue();
            assertThat(solids.inside(new Point3d(4.5, 1.03, .97))).as("seed %d", seed).isFalse();
        }
    }

    /**
     * A region the triangles do not settle is an overlap only when the evidence for that is 1.5 times the evidence for a
     * gap. This mesh, a blob whose inner faces are given once, is read rightly so and wrongly with 1.2 or less.
     */
    @Test
    void overlapMustOutweighGapByHalfAsMuchAgain() {
        var c = SolidFixtures.further("once-blob", 690);
        var solids = MeshSolids.of(c.mesh());
        for (var p : c.ask()) {
            if (solids.distance(p) > c.clear()) {
                assertThat(solids.inside(p)).as("at %s", p).isEqualTo(c.solid().test(p));
            }
        }
    }

    /** A hollow that lies wholly in two overlapping solids is a hollow in both. */
    @Test
    void hollowInTwoOverlappingSolidsIsAHollowInBoth() {
        var mesh = new Mesh().box(0, 0, 0, 6, 6, 6).box(2, 0, 0, 8, 6, 6).box(3, 2, 2, 5, 4, 4);
        var solids = MeshSolids.of(mesh.data());
        assertThat(solids.inside(new Point3d(4.1, 3.2, 2.9))).isFalse();
        assertThat(solids.inside(new Point3d(2.5, 3.2, 2.9))).isTrue();
        assertThat(solids.inside(new Point3d(5.5, 3.2, 2.9))).isTrue();
        assertThat(solids.inside(new Point3d(1.0, 3.2, 2.9))).isTrue();
        assertThat(solids.inside(new Point3d(7.0, 3.2, 2.9))).isTrue();
        assertThat(solids.inside(new Point3d(9.0, 3.2, 2.9))).isFalse();
    }

    /**
     * The wider match, for a mesh turned after its corners were rounded, is kept where it closes something with depth: a
     * box far out, no thicker than about two float steps of its largest coordinate, with an end face gone, reads solid.
     * Thicker, or where the floats are fine, it is the sheet its triangles make.
     */
    @ParameterizedTest
    @CsvSource({ "0, 0.1, false", "1000000, 0.1, true", "1000000, 0.2, false", "2000000, 0.2, true",
                 "2000000, 0.4, false" })
    void thinBoxWithAnEndGoneIsSolidOnlyWhereThinForItsFloats(double far, double thickness, boolean solid) {
        var mesh = new Mesh().hex(SolidFixtures.boxCorners(far, 0, 0, far + 4, thickness, 4), new Random(1));
        mesh.triangles.removeIf(t -> Arrays.stream(t).allMatch(c -> mesh.corners.get(c).x == (float) far));
        assertThat(mesh.triangles).hasSize(10);
        var solids = MeshSolids.of(mesh.data());
        assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.NONE);
        var inside = new Point3d(far + 2, thickness / 2, 2);
        assertThat(solids.inside(inside)).isEqualTo(solid);
        assertThat(solids.distance(new Point3d(far + 2, thickness + 1, 2))).isCloseTo(1, within(1e-6));
    }
}
