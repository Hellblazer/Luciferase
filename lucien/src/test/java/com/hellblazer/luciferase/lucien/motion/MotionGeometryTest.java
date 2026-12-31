package com.hellblazer.luciferase.lucien.motion;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class MotionGeometryTest {
    private static final Vec3 ZERO = new Vec3(0, 0, 0);
    private static final Grid GRID = new Grid(ZERO, 8, 3);

    private static Leg leg(Vec3 origin, Vec3 velocity, long end) {
        return new Leg(origin, velocity, 0, end, 1, List.of(8L, 4L));
    }

    @Test
    void legCopiesFrameAndStops() {
        var frame = new ArrayList<>(List.of(12L));
        var leg = new Leg(ZERO, new Vec3(10, 20, 30), 10, 110, 2, frame);
        frame.clear();
        assertEquals(List.of(12L), leg.frame());
        assertEquals(ZERO, leg.at(9));
        assertEquals(new Vec3(1, 2, 3), leg.at(111));
        assertThrows(IllegalArgumentException.class, () -> new Vec3(1, 2, Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> leg(ZERO, ZERO, -1));
    }

    @Test
    void leastIncidentKeyAndClosedWorld() {
        assertEquals(0, GRID.key(new Vec3(1, 1, 1)));
        assertEquals(7, GRID.key(new Vec3(2, 2, 2)));
        assertEquals(511, GRID.key(new Vec3(8, 8, 8)));
        assertThrows(IllegalArgumentException.class, () -> GRID.key(new Vec3(0, 0, Math.nextUp(8d))));
        var translated = new Grid(new Vec3(-4, -4, -4), 8, 3);
        assertEquals(63, translated.key(ZERO));
        assertEquals(118, translated.key(new Vec3(Double.MIN_VALUE, 0, 0)));
    }

    @Test
    void exitsAgreeWithEveryInstantIncludingCornerAndFastMotion() {
        var diagonal = leg(ZERO, new Vec3(1000, 1000, 1000), 8);
        assertEquals(2, GRID.firstExit(diagonal, 0).orElseThrow());
        assertEquals(7, GRID.key(diagonal.at(2)));
        var reverse = leg(new Vec3(2, 2, 2), new Vec3(-1000, -1000, -1000), 2);
        assertEquals(1, GRID.firstExit(reverse, 0).orElseThrow());
        var random = new Random(526);
        for (int i = 0; i < 120; i++) {
            var velocity = new Vec3(random.nextDouble(-40, 40), random.nextDouble(-40, 40),
                                    random.nextDouble(-40, 40));
            var leg = leg(new Vec3(4, 4, 4), velocity, 100);
            OptionalLong next = OptionalLong.empty();
            for (long t = 99; t >= 0; t--) {
                if (GRID.key(leg.at(t)) != GRID.key(leg.at(t + 1))) {
                    next = OptionalLong.of(t + 1);
                }
                assertEquals(next, GRID.firstExit(leg, t));
            }
        }
    }

    @Test
    void routeTestsActualOwnerOrderEvenAtThinCorners() {
        var fast = leg(ZERO, new Vec3(5000, 0, 0), 1);
        assertThrows(IllegalArgumentException.class, () -> GRID.checkRoute(fast, key -> key));
        GRID.checkRoute(fast, key -> key < 8 ? 0 : 1);
        GRID.checkRoute(leg(ZERO, new Vec3(1500, 1500, 0), 1), key -> key);
        var thin = leg(ZERO, new Vec3(1500, Math.nextUp(1500d), 0), 1);
        assertThrows(IllegalArgumentException.class, () -> GRID.checkRoute(thin, key -> key));
        assertThrows(IllegalArgumentException.class, () -> GRID.checkRoute(thin, key -> key == 2 ? 1 : 0));
        var tie = leg(new Vec3(.5, 1.5, 0), new Vec3(1000, -1000, 0), 1);
        assertThrows(IllegalArgumentException.class, () -> GRID.checkRoute(tie, key -> key));
    }

    @Test
    void roundedEndpointsCannotHideAnIntermediateOwner() {
        var first = leg(new Vec3(.75, .75, 0), new Vec3(500, Math.nextUp(500d), 0), 1);
        var second = leg(new Vec3(.5, .5, 0), new Vec3(750, Math.nextUp(750d), 0), 1);
        var clipped = GRID.clip(leg(new Vec3(.75, .75, 0), new Vec3(1000, Math.nextUp(1000d), 0), 10));
        for (var route : List.of(first, second, clipped)) {
            assertThrows(IllegalArgumentException.class, () -> GRID.checkRoute(route, key -> key == 2 ? 1 : 0));
        }
    }

    @Test
    void translatedGridFindsOwnersMissingFromRoundedSamples() {
        double m = 0x1p50;
        var grid = new Grid(new Vec3(m, m, m), 8, 3);
        var route = leg(new Vec3(m + .75, m, m), new Vec3(350, 1200, 0), 2);
        assertEquals(2, grid.key(route.at(1)));
        assertThrows(IllegalArgumentException.class, () -> grid.checkRoute(route, key -> key == 1 ? 1 : 0));
        // Even when no sample leaves the initial cell, the last fraction of the path may do so.
        var shortRoute = leg(route.origin(), new Vec3(350, 0, 0), 1);
        assertEquals(0, grid.key(shortRoute.at(1)));
        assertThrows(IllegalArgumentException.class, () -> grid.checkRoute(shortRoute, key -> key));
        grid.checkRoute(route, key -> 1);
    }

    @Test
    void roundedWallCoordinateIsNotProofOfImpact() {
        double m = 0x1p50;
        var grid = new Grid(new Vec3(m, m, m), 8, 3);
        var origin = new Vec3(m + 7.75, m, m);
        var velocity = new Vec3(150, 0, 0);
        var stop = new Leg.Stop(1, grid.max().minus(new Vec3(0, 8, 8)));
        assertThrows(IllegalArgumentException.class,
                     () -> grid.clip(new Leg(origin, velocity, 0, 1, 1, List.of(), stop)));
        assertNull(grid.clip(leg(origin, velocity, 1)).stop());
        var real = grid.clip(leg(origin, velocity, 2));
        assertEquals(2, real.end());
        assertEquals(5d / 3, real.stop().time());
        assertEquals(real, grid.clip(real));
    }

    @Test
    void wallStopUsesRelativeElapsedEvenWhenAbsoluteTimeLosesTheFraction() {
        long start = 1_000_000_000_000L;
        var wall = new Vec3(8, 0, 0);
        var velocity = new Vec3(1, 1e8, 0);
        assertThrows(IllegalArgumentException.class,
                     () -> new Leg(wall, velocity, start, start, 1, List.of(),
                                   new Leg.Stop(start, new Vec3(8, 4, 0))));
        var atWall = GRID.clip(new Leg(wall, velocity, start, start + 1, 1, List.of()));
        assertEquals(start, atWall.end());
        assertEquals(wall, atWall.at(start));
        var origin = new Vec3(7, 0, 0);
        var hit = GRID.clip(new Leg(origin, new Vec3(1e8, 4e8, 0), start, start + 1, 1, List.of()));
        assertEquals(start + 1, hit.end());
        assertEquals(origin, hit.at((double) start));
        assertEquals(new Vec3(8, 4, 0), hit.at(start + 1));
        assertEquals(hit, GRID.clip(hit));
        var target = new Leg(new Vec3(7.5, 2, 0), ZERO, start, start + 1, 1, List.of());
        var contact = Contact.predict(1, hit, target, start, 0, true).orElseThrow();
        assertEquals(start + 1, contact.due());
        assertEquals(target.origin(), contact.point());
    }

    @Test
    void wallStopMustBeContinuousAndOnAnOutwardFace() {
        var velocity = new Vec3(1000, 0, 0);
        assertThrows(IllegalArgumentException.class,
                     () -> new Leg(ZERO, velocity, 0, 10, 1, List.of(), new Leg.Stop(9.5, ZERO)));
        assertThrows(IllegalArgumentException.class,
                     () -> GRID.clip(new Leg(ZERO, velocity, 0, 4, 1, List.of(), new Leg.Stop(3.5, new Vec3(3.5, 0, 0)))));
        var valid = GRID.clip(leg(new Vec3(7, 1, 1), new Vec3(3000, 3, 3), 10));
        assertEquals(valid, GRID.clip(valid));
    }

    @Test
    void marginUsesEuclideanDistanceAndIncludesEquality() {
        assertEquals(new Vec3(.5, .5, .5), GRID.center(0));
        assertEquals(5, GRID.distance(new Vec3(4, 5, .25), 0));
        var crossing = leg(ZERO, new Vec3(100, 0, 0), 40);
        assertEquals(11, GRID.firstMargin(crossing, 0, 0, 0).orElseThrow());
        assertEquals(15, GRID.firstMargin(crossing, 0, 0, .5).orElseThrow());
        assertTrue(GRID.firstMargin(crossing, 0, 0, 4).isEmpty());
    }

    @Test
    void wallStopsTheWholeLegAtPhysicalHit() {
        var clipped = GRID.clip(leg(new Vec3(7, 0, 0), new Vec3(2000, 1000, 0), 4));
        assertEquals(1, clipped.end());
        assertEquals(new Vec3(7.5, .25, 0), clipped.at(.25));
        assertEquals(new Vec3(8, .5, 0), clipped.at(.75));
        assertEquals(new Vec3(8, .5, 0), clipped.at(4));
        assertEquals(0, GRID.clip(leg(ZERO, new Vec3(-1, 1, 0), 10)).end());
        var target = leg(new Vec3(8, 1.25, 0), new Vec3(0, -1000, 0), 1);
        assertEquals(.75, Contact.predict(7, clipped, target, 0, 0, true).orElseThrow().time());
    }

    @Test
    void contactRetainsEndingEvidenceEvenWhenAlreadyPastAtDelivery() {
        var fast = leg(ZERO, new Vec3(2000, 0, 0), 1);
        var target = new Leg(new Vec3(1, 0, 0), ZERO, 0, 1, 3, fast.frame());
        var hit = Contact.predict(16, fast, target, 0, .125, true).orElseThrow();
        assertEquals(16, hit.interactionId());
        assertEquals(.4375, hit.time());
        assertEquals(1, hit.due());
        assertEquals(new Vec3(.875, 0, 0), hit.point());
        assertEquals(target.origin(), hit.targetPoint());
        assertEquals(3, hit.target().version());
        assertEquals(List.of(8L, 4L), hit.observer().frame());
        assertEquals(hit.observer().frame(), hit.target().frame());
        assertTrue(Contact.separated(fast, target, 1, .125));
    }

    @Test
    void contactsRequireTheSameFramePath() {
        var a = leg(ZERO, ZERO, 10);
        var b = new Leg(ZERO, ZERO, 0, 10, 1, List.of(7L, 4L));
        assertThrows(IllegalArgumentException.class, () -> Contact.predict(1, a, b, 0, 0, true));
        assertThrows(IllegalArgumentException.class, () -> Contact.separated(a, b, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new Contact(1, a, b, 0, 0, ZERO, ZERO));
    }

    @Test
    void restartingPredictionDoesNotRoundTheRelativeDisplacement() {
        var fast = leg(ZERO, new Vec3(300, 0, 0), 10);
        var target = leg(new Vec3(3.5, 0, 0), ZERO, 10);
        assertEquals(10, Contact.predict(1, fast, target, 1, .5, true).orElseThrow().due());
        var slow = leg(ZERO, new Vec3(1, 0, 0), 1000);
        var near = leg(new Vec3(1.5, 0, 0), ZERO, 1000);
        assertEquals(1000, Contact.predict(1, slow, near, 9, .5, true).orElseThrow().due());
        assertTrue(Contact.separated(slow, leg(slow.at(9), ZERO, 1000), 9, 0));
    }

    @Test
    void exactEndpointAndGrazingContacts() {
        var moving = leg(ZERO, new Vec3(300, 0, 0), 10);
        var grazing = leg(new Vec3(1.5, .25, 0), ZERO, 10);
        assertEquals(5, Contact.predict(1, moving, grazing, 0, .25, true).orElseThrow().due());
        var outside = leg(new Vec3(1.5, Math.nextUp(.25), 0), ZERO, 10);
        assertTrue(Contact.predict(1, moving, outside, 0, .25, true).isEmpty());
        var endpoint = leg(new Vec3(3.5, 0, 0), ZERO, 10);
        assertEquals(10, Contact.predict(1, moving, endpoint, 0, .5, true).orElseThrow().due());
    }

    @Test
    void initialOverlapOnlyOnceUntilSeparation() {
        var moving = leg(ZERO, new Vec3(1000, 0, 0), 4);
        var fixed = leg(ZERO, ZERO, 4);
        assertEquals(0, Contact.predict(1, moving, fixed, 0, 1, true).orElseThrow().due());
        assertFalse(Contact.separated(moving, fixed, 1, 1));
        assertTrue(Contact.predict(1, moving, fixed, 1, 1, false).isEmpty());
        var returning = new Leg(moving.at(2), new Vec3(-1000, 0, 0), 2, 4, 2, moving.frame());
        assertEquals(3, Contact.predict(1, returning, fixed, 2, 1, false).orElseThrow().due());
    }
}
