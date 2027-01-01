// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.animals.local;

import com.hellblazer.luciferase.lucien.motion.Grid;
import com.hellblazer.luciferase.lucien.motion.Leg;
import com.hellblazer.luciferase.lucien.motion.Vec3;
import com.hellblazer.luciferase.simulation.animals.local.DatedView.Copy;
import com.hellblazer.luciferase.simulation.animals.local.DatedView.Sighting;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class DatedViewTest {
    private static final Grid GRID = new Grid(new Vec3(-100, -100, -100), 200, 4);
    private static final Vec3 ZERO = x(0);
    private static final Leg MOVING = new Leg(ZERO, x(100), 0, 200, 1, List.of());
    private static final Copy INITIAL = new Copy(1, 7, 1, 1, 1, 0, MOVING);
    private final DatedView view = new DatedView(GRID, 50);

    private static Vec3 x(double value) {
        return new Vec3(value, 0, 0);
    }

    private static Leg still(double value) {
        return new Leg(x(value), ZERO, 0, 200, 1, List.of());
    }

    private static List<Sighting> all(DatedView view, long time) {
        return view.observe(time, ZERO, 100, Set.of());
    }

    @Test
    void initialCopiesAreVisibleImmediatelyAndStopAtTheEndpoint() {
        view.admit(INITIAL);
        view.admit(new Copy(2, 7, 1, 1, 1, 0, still(-5)));
        assertEquals(List.of(new Sighting(1, 7, ZERO), new Sighting(2, 7, x(-5))), all(view, 0));
        assertEquals(List.of(new Sighting(2, 7, x(-5)), new Sighting(1, 7, x(20))), all(view, 500));
    }

    @Test
    void turnIsVisibleAtItsDatePlusLatencyInEitherDeliveryOrder() {
        var turn = new Copy(1, 7, 1, 2, 2, 100, new Leg(x(10), x(-100), 100, 200, 2, List.of()));
        for (var delivery : List.of(List.of(INITIAL, turn), List.of(turn, INITIAL))) {
            var peer = new DatedView(GRID, 50);
            delivery.forEach(peer::admit);
            assertEquals(List.of(new Sighting(1, 7, x(5))), all(peer, 150));
            assertTrue(peer.observe(150, x(15), 1, Set.of()).isEmpty());
            assertEquals(List.of(new Sighting(1, 7, MOVING.at(101))), all(peer, 101));
            assertEquals(List.of(new Sighting(1, 7, MOVING.at(149))), all(peer, 149));
        }
    }

    @Test
    void unchangedLegEntersAndLeavesWithRetriesAndStaleSequences() {
        var entry = new Copy(1, 7, 1, 1, 2, 20, MOVING);
        view.admit(new Copy(1, 7, 1, 1, 3, 100, null));
        view.admit(entry);
        view.admit(entry);
        view.admit(new Copy(1, 7, 1, 1, 1, 110, MOVING));
        assertTrue(all(view, 69).isEmpty());
        assertEquals(List.of(new Sighting(1, 7, MOVING.at(70))), all(view, 70));
        assertEquals(List.of(new Sighting(1, 7, MOVING.at(149))), all(view, 149));
        assertTrue(all(view, 150).isEmpty());
        assertTrue(all(view, 160).isEmpty());
    }

    @Test
    void endingUsesThePreviousViewAtTheCurrentPosition() {
        view.admit(INITIAL);
        view.admit(new Copy(1, 7, 1, 2, 2, 100, null));
        assertEquals(List.of(new Sighting(1, 7, ZERO)), view.ending(0, ZERO, 0, Set.of()));
        assertEquals(List.of(new Sighting(1, 7, x(15))), view.ending(150, x(15), 0, Set.of()));
        assertTrue(view.observe(150, x(15), 0, Set.of()).isEmpty());
        assertTrue(view.ending(151, ZERO, 100, Set.of()).isEmpty());
    }

    @Test
    void withdrawalInvalidatesLaterPredictionsOfThePreviousGeneration() {
        view.admit(INITIAL);
        view.admit(new Copy(1, 7, 1, 1, 99, 200, MOVING));
        view.admit(new Copy(1, 7, 1, 2, 2, 100, null));
        assertTrue(all(view, 250).isEmpty());
        assertEquals(List.of(new Sighting(1, 7, x(10))), all(view, 100));
    }

    @Test
    void transferSwitchesExactlyOnceAndSuppressesLocalCopies() {
        var exit = new Copy(1, 7, 1, 2, 2, 100, null);
        var arrival = new Copy(1, 8, 2, 1, 1, 100, MOVING);
        var stale = new Copy(1, 7, 1, 9, 9, 110, still(1));
        for (var delivery : List.of(List.of(INITIAL, exit, arrival, stale), List.of(stale, arrival, exit, INITIAL))) {
            var peer = new DatedView(GRID, 50);
            delivery.forEach(peer::admit);
            assertEquals(List.of(new Sighting(1, 7, MOVING.at(149))), all(peer, 149));
            assertEquals(List.of(new Sighting(1, 8, x(15))), all(peer, 150));
            assertEquals(List.of(new Sighting(1, 8, x(16))), all(peer, 160));
            assertTrue(peer.observe(150, ZERO, 100, Set.of(1L)).isEmpty());
        }
    }

    @Test
    void radiusIsInclusiveAndTiesUseEntityIdInsteadOfArrivalOrder() {
        view.admit(new Copy(8, 7, 1, 1, 1, 0, still(5)));
        view.admit(new Copy(4, 7, 1, 1, 1, 0, still(-5)));
        view.admit(new Copy(9, 7, 1, 1, 1, 0, still(4)));
        assertEquals(List.of(new Sighting(9, 7, x(4)), new Sighting(4, 7, x(-5)), new Sighting(8, 7, x(5))),
                     view.observe(0, ZERO, 5, Set.of()));
    }
}
