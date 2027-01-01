// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Random;
import java.util.TreeSet;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(value = 60, unit = SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BoxTreeTest {

    /** Six numbers to a box: small ones in a cube of side 100, some of them alike, and a few very far off. */
    private static float[] boxes(Random random, int near, int flat, float... far) {
        var boxes = new float[6 * (near + far.length)];
        for (var i = 0; i < near; i++) {
            for (var k = 0; k < 3; k++) {
                float from = i % 10 == 0 ? random.nextInt(flat) : random.nextFloat() * 100;
                boxes[6 * i + k] = from;
                boxes[6 * i + 3 + k] = from + (i % 10 == 0 ? 0 : random.nextFloat());
            }
        }
        for (var i = 0; i < far.length; i++) {
            for (var k = 0; k < 6; k++) {
                boxes[6 * (near + i) + k] = far[i];
            }
        }
        return boxes;
    }

    private static boolean meets(float[] boxes, int i, float[] region) {
        for (var k = 0; k < 3; k++) {
            if (boxes[6 * i + k] > region[3 + k] || boxes[6 * i + 3 + k] < region[k]) {
                return false;
            }
        }
        return true;
    }

    private static double distance(float[] boxes, int i, float x, float y, float z) {
        var p = new float[] { x, y, z };
        var sum = 0.0;
        for (var k = 0; k < 3; k++) {
            var d = Math.max(Math.max((double) boxes[6 * i + k] - p[k], (double) p[k] - boxes[6 * i + 3 + k]), 0);
            sum += d * d;
        }
        return Math.sqrt(sum);
    }

    @Test
    void visitGivesEachBoxThatMeetsTheRegionOnce() {
        var random = new Random(11);
        var boxes = boxes(random, 3_000, 5, 1e6f, -1e9f, 3e30f, -3e30f, Float.MAX_VALUE);
        var tree = BoxTree.of(boxes);
        assertThat(tree.size()).isEqualTo(3_005);
        for (var query = 0; query < 500; query++) {
            var region = new float[6];
            for (var k = 0; k < 3; k++) {
                region[k] = query % 50 == 0 ? -Float.MAX_VALUE : random.nextFloat() * 110 - 5;
                region[3 + k] = query % 70 == 0 ? Float.POSITIVE_INFINITY : region[k] + random.nextFloat() * 10;
            }
            var expected = new TreeSet<Integer>();
            for (var i = 0; i < tree.size(); i++) {
                if (meets(boxes, i, region)) {
                    expected.add(i);
                }
            }
            var found = new ArrayList<Integer>();
            assertThat(tree.visit(region[0], region[1], region[2], region[3], region[4], region[5], found::add)).isTrue();
            assertThat(found).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(expected);
        }
    }

    @Test
    void visitStopsWhenToldTo() {
        var tree = BoxTree.of(boxes(new Random(3), 100, 3));
        var seen = new int[1];
        assertThat(tree.visit(0, 0, 0, 100, 100, 100, i -> ++seen[0] < 5)).isFalse();
        assertThat(seen[0]).isEqualTo(5);
    }

    @Test
    void nearestIsTheSmallestDistanceAndOfEqualsTheFirst() {
        var random = new Random(12);
        var boxes = boxes(random, 2_000, 4, 1e6f, -3e30f);
        var tree = BoxTree.of(boxes);
        for (var query = 0; query < 500; query++) {
            float x = random.nextInt(4), y = query % 2 == 0 ? random.nextInt(4) : random.nextFloat() * 100,
            z = random.nextInt(4);
            var most = query % 3 == 0 ? 2.0 : Double.POSITIVE_INFINITY;
            var expected = -1;
            var best = most;
            for (var i = 0; i < tree.size(); i++) {
                var d = distance(boxes, i, x, y, z);
                if (d <= best && (expected < 0 || d < best)) {
                    expected = i;
                    best = d;
                }
            }
            assertThat(tree.nearest(x, y, z, most, i -> distance(boxes, i, x, y, z))).isEqualTo(expected);
        }
    }

    /**
     * Boxes very far off take almost the whole of the grid that orders the items, and leave the rest in one cell of it.
     * Those are ordered again over their own extent: a nearest search still looks at few of them.
     */
    @Test
    void boxesFarOffDoNotLeaveTheRestUnordered() {
        var random = new Random(13);
        var boxes = boxes(random, 20_000, 100, 3e30f, -3e30f, 1e9f, 2e38f);
        var tree = BoxTree.of(boxes);
        var measured = 0L;
        for (var query = 0; query < 200; query++) {
            float x = random.nextFloat() * 100, y = random.nextFloat() * 100, z = random.nextFloat() * 100;
            measured += tree.nearest(x, y, z, Double.POSITIVE_INFINITY, i -> distance(boxes, i, x, y, z),
                                     Integer::compare).measured();
        }
        assertThat(measured / 200).as("boxes measured for one search, of 20,004").isLessThan(200);
    }

    /** A box without an end has no middle; it is ordered by its other axes, and so are the rest. */
    @Test
    void boxesWithoutEndsAreStillOrdered() {
        var random = new Random(14);
        var boxes = boxes(random, 20_000, 100);
        for (var i = 0; i < 20_000; i++) {
            boxes[6 * i + 2] = Float.NEGATIVE_INFINITY;
            boxes[6 * i + 5] = Float.POSITIVE_INFINITY;
        }
        var tree = BoxTree.of(boxes);
        var measured = 0L;
        for (var query = 0; query < 200; query++) {
            float x = random.nextFloat() * 100, y = random.nextFloat() * 100;
            measured += tree.nearest(x, y, 0, Double.POSITIVE_INFINITY, i -> distance(boxes, i, x, y, 0),
                                     Integer::compare).measured();
        }
        assertThat(measured / 200).as("boxes measured for one search, of 20,000").isLessThan(200);
    }

    /** As {@link AbstractSpatialIndex#nearestEntity} refuses them. */
    @Test
    void aSearchFromNoPlaceOrWithNoLimitThatIsOneIsRefused() {
        var tree = BoxTree.of(new float[] { 0, 0, 0, Float.POSITIVE_INFINITY, 1, 1 });
        for (var bad : new float[] { Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NaN }) {
            for (var axis = 0; axis < 3; axis++) {
                var at = new float[3];
                at[axis] = bad;
                assertThatThrownBy(() -> tree.nearest(at[0], at[1], at[2], 1, i -> 0))
                .isInstanceOf(IllegalArgumentException.class);
                assertThatThrownBy(() -> BoxTree.of(new float[0]).nearest(at[0], at[1], at[2], 1, i -> 0))
                .isInstanceOf(IllegalArgumentException.class);
            }
        }
        for (var bad : new double[] { Double.NaN, -1, Double.NEGATIVE_INFINITY }) {
            assertThatThrownBy(() -> tree.nearest(0, 0, 0, bad, i -> 0)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void boxesAllAlikeAreAllFound() {
        var boxes = new float[6 * 5_000];
        var tree = BoxTree.of(boxes);
        var found = new ArrayList<Integer>();
        tree.visit(0, 0, 0, 0, 0, 0, found::add);
        assertThat(found).hasSize(5_000);
        assertThat(tree.nearest(1, 1, 1, Double.POSITIVE_INFINITY, i -> 1)).isZero();
    }

    @Test
    void noBoxesHaveNothingNearAndNothingToVisit() {
        var tree = BoxTree.of(new float[0]);
        assertThat(tree.size()).isZero();
        assertThat(tree.visit(0, 0, 0, 1, 1, 1, i -> false)).isTrue();
        assertThat(tree.nearest(0, 0, 0, Double.POSITIVE_INFINITY, i -> 0)).isEqualTo(-1);
    }

    @Test
    void boxesThatAreNoBoxesAreRefused() {
        assertThatThrownBy(() -> BoxTree.of(new float[5])).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BoxTree.of(new float[] { 0, 0, Float.NaN, 1, 1, 1 }))
        .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BoxTree.of(new float[] { 2, 0, 0, 1, 1, 1 }))
        .isInstanceOf(IllegalArgumentException.class);
    }
}
