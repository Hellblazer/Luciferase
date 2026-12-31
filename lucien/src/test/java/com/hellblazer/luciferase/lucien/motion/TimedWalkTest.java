package com.hellblazer.luciferase.lucien.motion;

import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Plane3D;
import org.junit.jupiter.api.Test;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class TimedWalkTest {
    private static final Vec3 ZERO = new Vec3(0, 0, 0);
    private final TimedWalk<Integer> walk = new TimedWalk<>();

    private static Leg leg(Vec3 origin, Vec3 velocity) {
        return new Leg(origin, velocity, 0, 1000, 1, List.of(1L));
    }

    private static List<Integer> ids(List<TimedWalk.Hit<Integer>> hits) {
        return hits.stream().map(TimedWalk.Hit::id).toList();
    }

    @Test
    void sameCellChangesRankWithoutMutationAndWaitsAtEndpoint() {
        walk.put(2, 9, leg(ZERO, new Vec3(10, 0, 0)));
        walk.put(1, 9, leg(new Vec3(10, 0, 0), new Vec3(-10, 0, 0)));
        assertEquals(List.of(2, 1), ids(walk.radius(ZERO, 0, 10)));
        assertEquals(List.of(1), ids(walk.nearest(ZERO, 500, 1, 5)));
        assertEquals(List.of(1, 2), ids(walk.radius(ZERO, 900, 10)));
        assertEquals(List.of(1), ids(walk.radius(ZERO, 1500, 0)));
    }

    @Test
    void squaredDistancesSurviveRootRoundingAndEqualBoundsStayEligible() {
        Vec3 farther = new Vec3(1, 0x1.0p-26, 0);
        assertTrue(farther.distanceSquared(ZERO) > 1);
        assertEquals(1.0, Math.sqrt(farther.distanceSquared(ZERO)));
        walk.put(1, 0, leg(farther, ZERO));
        walk.put(3, 1, leg(new Vec3(1, 0, 0), ZERO));
        walk.put(2, Long.MIN_VALUE, leg(new Vec3(-1, 0, 0), ZERO));
        assertEquals(List.of(2), ids(walk.nearest(ZERO, 0, 1, 2)));
        assertEquals(List.of(2, 3), ids(walk.radius(ZERO, 0, 1)));
    }

    @Test
    void refitAfterTurnRefileStopAndRemovalPrunesDistantSubtrees() {
        for (int i = 0; i < 512; i++) {
            walk.put(i, i, leg(new Vec3(i + 10, 0, 0), ZERO));
        }
        walk.put(511, 511, leg(new Vec3(521, 0, 0), new Vec3(-521, 0, 0)));
        assertEquals(List.of(511), ids(walk.nearest(ZERO, 1000, 1, Double.POSITIVE_INFINITY)));
        assertEquals(1, walk.stats().legsEvaluated());
        assertTrue(walk.stats().nodesVisited() < 32);
        walk.put(511, 511, leg(new Vec3(521, 0, 0), ZERO));
        assertTrue(walk.radius(ZERO, 1000, 1).isEmpty());
        assertEquals(1, walk.stats().cellsVisited());
        walk.put(511, 0, leg(ZERO, ZERO));
        assertEquals(512, walk.radius(ZERO, 0, 1024).size());
        walk.remove(511);
        assertEquals(List.of(0), ids(walk.radius(ZERO, 0, 10)));
        for (int i = 0; i < 512; i++) {
            walk.remove(i);
        }
        assertTrue(walk.radius(ZERO, 0, 1024).isEmpty());
    }

    @Test
    void sectorIncludesApexAndAngularBoundary() {
        var heading = new Vec3(2, 0, 0);
        walk.put(0, 0, leg(ZERO, ZERO));
        walk.put(1, 1, leg(new Vec3(1, 1, 0), ZERO));
        walk.put(2, 2, leg(new Vec3(0, 0, 1), ZERO));
        walk.put(3, 3, leg(new Vec3(-1, 0, 0), ZERO));
        assertEquals(List.of(0, 1), ids(walk.sector(ZERO, 0, heading, Math.PI / 4, 2)));
        assertEquals(List.of(0, 2), ids(walk.sector(ZERO, 0, heading, Math.PI / 2, 1)));
        assertEquals(List.of(0, 2, 3, 1), ids(walk.sector(ZERO, 0, heading, Math.PI, 2)));
        assertThrows(IllegalArgumentException.class, () -> walk.sector(ZERO, 0, ZERO, 1, 1));
    }

    @Test
    void cameraKeepsTouchingPointsAndPrunesOutsideBranches() {
        var camera = new Frustum3D(new Plane3D(0, 0, -1, 0), new Plane3D(0, 0, 1, -1),
                                   new Plane3D(-1, 0, 0, 0), new Plane3D(1, 0, 0, -1),
                                   new Plane3D(0, 1, 0, -1), new Plane3D(0, -1, 0, 0));
        walk.put(1, 1, leg(ZERO, ZERO));
        walk.put(2, 2, leg(new Vec3(2, 1, 1), new Vec3(-1, 0, 0)));
        walk.put(3, 3, leg(new Vec3(2, 1, 1), ZERO));
        assertEquals(List.of(1), ids(walk.frustum(ZERO, 0, camera)));
        assertEquals(List.of(1, 2), ids(walk.frustum(ZERO, 1000, camera)));
        assertEquals(4, walk.stats().legsEvaluated());
    }

    @Test
    void mixedSignedKeysAndSharedLeavesAgreeWithFullScanDuringEdits() {
        var random = new Random(26);
        var live = new HashMap<Integer, Leg>();
        for (int step = 0; step < 1000; step++) {
            int id = random.nextInt(128);
            if (random.nextInt(4) == 0) {
                live.remove(id);
                walk.remove(id);
            } else {
                var leg = leg(new Vec3(id, random.nextInt(10), 1), new Vec3(-40, 1, random.nextInt(10)));
                live.put(id, leg);
                walk.put(id, step % 2 == 0 ? random.nextLong() : id % 4, leg);
            }
            long time = random.nextInt(1200);
            var expected = live.entrySet().stream().map(e -> {
                Vec3 position = e.getValue().at(time);
                return new TimedWalk.Hit<>(e.getKey(), position, position.distanceSquared(ZERO));
            }).filter(h -> h.distanceSquared() <= 400)
              .sorted(Comparator.comparingDouble(TimedWalk.Hit<Integer>::distanceSquared)
                                .thenComparing(TimedWalk.Hit::id)).limit(7).toList();
            assertEquals(expected, walk.nearest(ZERO, time, 7, 20), "step " + step);
        }
    }
}
