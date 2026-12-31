package com.hellblazer.luciferase.simulation.animals.local;

import com.hellblazer.luciferase.lucien.motion.Grid;
import com.hellblazer.luciferase.lucien.motion.Vec3;
import com.hellblazer.luciferase.simulation.animals.local.Behaviour.Kind;
import com.hellblazer.luciferase.simulation.animals.local.Behaviour.Seen;
import com.hellblazer.luciferase.simulation.animals.local.Behaviour.View;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BehaviourTest {
    private static final Grid WORLD = new Grid(new Vec3(-100, -100, -100), 200, 4);
    private static final Vec3 ZERO = new Vec3(0, 0, 0);
    private final Behaviour demo = Behaviour.demo();

    private static View view(Seen self, Seen... neighbours) {
        return new View(42, 3, 200, self, ZERO, List.of(neighbours), WORLD);
    }

    @Test
    void huntNearestPreyBreakingTiesById() {
        var self = new Seen(1, Kind.HUNTER, ZERO);
        var left = new Seen(3, Kind.PREY, new Vec3(-20, 0, 0));
        var right = new Seen(4, Kind.PREY, new Vec3(20, 0, 0));
        var far = new Seen(2, Kind.PREY, new Vec3(0, 30, 0));
        var decoy = new Seen(5, Kind.OTHER, new Vec3(0, 0, 1));
        var decision = demo.decide(view(self, right, decoy, far, left));
        assertEquals(3, decision.track());
        assertTrue(decision.velocity().x() < 0);
        assertEquals(decision, demo.decide(view(self, left, far, decoy, right)));
    }

    @Test
    void fleeNearestHunterWithoutTracking() {
        var self = new Seen(1, Kind.PREY, ZERO);
        var far = new Seen(2, Kind.HUNTER, new Vec3(0, -25, 0));
        var near = new Seen(3, Kind.HUNTER, new Vec3(0, 15, 0));
        var decision = demo.decide(view(self, far, near));
        assertTrue(decision.velocity().y() < 0);
        assertEquals(0, decision.track());
    }

    @Test
    void turnInwardWhenFleeingIntoACorner() {
        var self = new Seen(1, Kind.PREY, new Vec3(-100, 100, -100));
        var decision = demo.decide(view(self, new Seen(2, Kind.HUNTER, ZERO)));
        var v = decision.velocity();
        assertTrue(v.x() > 0 && v.y() < 0 && v.z() > 0);
        WORLD.key(self.position().plus(v.times(decision.duration() / 1000.0)));
    }

    @Test
    void chasePreyBetweenHunterAndWall() {
        var self = new Seen(1, Kind.HUNTER, new Vec3(96, 0, 0));
        var prey = new Seen(2, Kind.PREY, new Vec3(99, 0, 0));
        assertTrue(demo.decide(view(self, prey)).velocity().x() > 0);
    }

    @Test
    void coincidentPreyRemainsATarget() {
        var decision = demo.decide(view(new Seen(1, Kind.HUNTER, ZERO), new Seen(2, Kind.PREY, ZERO)));
        assertEquals(2, decision.track());
        assertTrue(decision.nextDelay() > 0);
    }

    @Test
    void wanderIndependentlyAndReplayFromTheDecisionOrdinal() {
        var delays = new HashSet<Long>();
        var headings = new HashSet<Vec3>();
        for (long id = 1; id <= 16; id++) {
            var view = view(new Seen(id, Kind.PREY, ZERO));
            var decision = demo.decide(view);
            assertEquals(0, decision.track());
            assertTrue(decision.nextDelay() > 0);
            assertTrue(decision.duration() > decision.nextDelay());
            assertTrue(decision.velocity().dot(decision.velocity()) > 0);
            delays.add(decision.nextDelay());
            headings.add(decision.velocity());
            var later = new View(42, 4, 200, view.self(), ZERO, List.of(), WORLD);
            assertNotEquals(decision.velocity(), demo.decide(later).velocity());
            var otherSeed = new View(43, 3, 200, view.self(), ZERO, List.of(), WORLD);
            assertNotEquals(decision.velocity(), demo.decide(otherSeed).velocity());
            assertEquals(decision, demo.decide(view));
        }
        assertTrue(delays.size() > 1);
        assertTrue(headings.size() > 1);
    }

    @Test
    void viewTakesAnImmutableSnapshot() {
        var input = new ArrayList<>(List.of(new Seen(1, Kind.PREY, ZERO)));
        var view = new View(42, 1, 0, new Seen(2, Kind.HUNTER, ZERO), ZERO, input, WORLD);
        input.clear();
        assertEquals(1, view.neighbours().size());
        assertThrows(UnsupportedOperationException.class, () -> view.neighbours().clear());
    }
}
