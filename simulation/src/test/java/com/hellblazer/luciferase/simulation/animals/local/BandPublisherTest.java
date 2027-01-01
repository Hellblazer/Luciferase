// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.animals.local;

import com.hellblazer.luciferase.lucien.motion.Grid;
import com.hellblazer.luciferase.lucien.motion.Leg;
import com.hellblazer.luciferase.lucien.motion.Vec3;
import com.hellblazer.luciferase.simulation.animals.local.DatedView.Copy;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class BandPublisherTest {
    private final Grid grid = new Grid(new Vec3(0, 0, 0), 80, 3);
    private final long cell = grid.key(new Vec3(25, 5, 5));
    private final BandPublisher publisher = new BandPublisher(grid, Map.of(8L, List.of(cell)), 2, 1, 1000, 2);

    private static Leg leg(double x, double speed, long start, long end, long version) {
        return new Leg(new Vec3(x, 5, 5), new Vec3(speed, 0, 0), start, end, version, List.of());
    }

    private static Copy change(long time, long generation, Leg leg) {
        return new Copy(7, 1, 1, generation, generation, time, leg);
    }

    @Test
    void faceAndSlackObserversMatchFullHistoryNearBandEdge() {
        var random = new Random(573);
        long readerCell = grid.key(new Vec3(5, 5, 5));
        for (int trial = 0; trial < 200; trial++) {
            double slack = trial % 2 == 0 ? 0 : random.nextDouble(2);
            var eye = new Vec3(10 + slack, 5, 5);
            double speed = random.nextDouble(20, 100);
            double start = eye.x() + 1 + speed * random.nextDouble(0.049, 0.053);
            var copy = change(0, 1, leg(start, -speed, 0, 100, 1));
            var sender = new BandPublisher(grid, Map.of(8L, List.of(readerCell)), 1, slack, speed, 50);
            var view = new DatedView(grid, 50);
            sender.replace(copy);
            for (long t = 50; t <= 54; t++) {
                sender.drain(8, t - 50).forEach(view::admit);
                assertEquals(PartitionReference.read(List.of(copy), t, 51, eye, 1, Set.of()),
                             view.ending(t, eye, 1, Set.of()), "ending trial " + trial);
                assertEquals(PartitionReference.read(List.of(copy), t, 50, eye, 1, Set.of()),
                             view.observe(t, eye, 1, Set.of()), "inclusive trial " + trial);
            }
        }
    }

    @Test
    void rejectsOlderSourceChangesAndSwitchesOnlyAtVisibilityTime() {
        var first = change(0, 1, leg(25, 0, 0, 10, 1));
        var second = change(10, 2, leg(25, 1, 10, 20, 2));
        publisher.replace(first);
        publisher.replace(second);
        assertThrows(IllegalArgumentException.class, () -> publisher.replace(first));
        var view = new DatedView(grid, 2);
        publisher.drain(8, 10).forEach(view::admit);
        assertEquals(1, view.visible(7, 11).orElseThrow().generation());
        assertEquals(2, view.visible(7, 12).orElseThrow().generation());
    }

    @Test
    void endingContactSeesThePriorInstantAtFullReach() {
        var eye = new Vec3(10, 5, 5);
        var sender = new BandPublisher(grid, Map.of(8L, List.of(grid.key(new Vec3(5, 5, 5)))), 1, 0, 100, 50);
        var copy = change(0, 1, leg(16.05, -100, 0, 100, 1));
        sender.replace(copy);
        var receiver = new DatedView(grid, 50);
        sender.drain(8, 1).forEach(receiver::admit);

        // At 51 ms the ending contact uses history through 0 ms, even if a copy dated 1 ms is available.
        var expected = PartitionReference.read(List.of(copy), 51, 51, eye, 1, Set.of());
        assertEquals(1, expected.size());
        assertEquals(expected, receiver.ending(51, eye, 1, Set.of()));
    }

    @Test
    void endingAndInclusiveObservationsSurviveRoundingAtPublication() {
        checkBoundary(grid,new Vec3(10,5,5),1,1,11.051,-1,51);
        checkBoundary(new Grid(new Vec3(0,0,0),512,4),new Vec3(256,5,5),2,330,237.17,330,51);
        checkBoundary(grid,new Vec3(10,5,5),1,1,11.05,-1,50);
        checkBoundary(new Grid(new Vec3(0,0,0),512,4),new Vec3(256,5,5),
                      2,330,213.07999999999998,330,124);
    }

    private static void checkBoundary(Grid world, Vec3 eye, double reach, double speed,
                                      double start, double velocity, long time) {
        // Second case uses the cell on the right with a reader on its closed face.
        long key = world.key(new Vec3(velocity>0 ? Math.nextUp(eye.x()) : eye.x(),5,5));
        var sender = new BandPublisher(world,Map.of(2L,List.of(key)),reach,0,speed,50);
        var copy = change(0,1,leg(start,velocity,0,200,1));
        sender.replace(copy);
        var receiver = new DatedView(world,50);
        sender.drain(2,Math.max(0,time-51)).forEach(receiver::admit);
        var ending = PartitionReference.read(List.of(copy),time,51,eye,reach,Set.of());
        assertEquals(1, ending.size());
        assertEquals(ending, receiver.ending(time,eye,reach,Set.of()));
        sender.drain(2,time-50).forEach(receiver::admit);
        var expected = PartitionReference.read(List.of(copy),time,50,eye,reach,java.util.Set.of());
        assertEquals(1,expected.size());
        assertEquals(expected,receiver.observe(time,eye,reach,java.util.Set.of()));
    }

    @Test
    void unchangedLegEntersAtExpandedFaceAndWithdrawsJustOutside() {
        // Cell [20, 30] expands by reach 2 + slack 1 + travel 3.
        var motion = leg(0, 1000, 0, 70, 1);
        publisher.replace(change(0, 1, motion));
        assertTrue(publisher.drain(8, 13).isEmpty());
        var entry = publisher.drain(8, 14).getFirst();
        assertEquals(14, entry.date());
        assertEquals(motion, entry.leg());
        assertTrue(publisher.drain(8, 36).isEmpty());
        var exit = publisher.drain(8, 37).getFirst();
        assertNull(exit.leg());
        assertEquals(37, exit.date());
        assertTrue(exit.sequence() > entry.sequence());
        assertTrue(publisher.drain(8, 100).isEmpty());
    }

    @Test
    void initialStationaryCopyReachesCornerAndDistantReadersIncludingOwner() {
        var readers = Map.of(1L, List.of(cell), 2L, List.of(grid.key(new Vec3(35, 15, 15))),
                             3L, List.of(grid.key(new Vec3(55, 5, 5))),
                             4L, List.of(grid.key(new Vec3(65, 5, 5))));
        var bands = new BandPublisher(grid, readers, 18, 1, 1000, 2);
        var initial = leg(29, 0, 0, 1, 1);
        bands.replace(change(0, 1, initial));
        for (long reader = 1; reader <= 3; reader++) {
            var messages = bands.drain(reader, 500);
            assertEquals(1, messages.size());
            assertEquals(0, messages.getFirst().date());
            assertEquals(initial, messages.getFirst().leg());
        }
        assertTrue(bands.drain(4, 500).isEmpty());
    }

    @Test
    void turnCancelsFutureEntryAndKeepsUndrainedHistoryThroughDeath() {
        publisher.replace(change(0, 1, leg(0, 1000, 0, 60, 1)));
        publisher.replace(change(10, 2, leg(10, 0, 10, 40, 2)));
        publisher.replace(change(40, 3, leg(10, 1000, 40, 100, 3)));
        var stopped = leg(20, 0, 50, 51, 4);
        publisher.replace(change(50, 4, stopped));
        publisher.replace(change(80, 5, null));
        var messages = publisher.drain(8, 150);
        assertEquals(List.of(44L, 50L, 80L), messages.stream().map(Copy::date).toList());
        assertEquals(stopped, messages.get(1).leg());
        assertNull(messages.getLast().leg());
    }

    @Test
    void birthAndTransferLeaveOnlyNewOwnersFutureWithdrawal() {
        var motion = leg(25, 1000, 10, 40, 1);
        publisher.replace(change(10, 1, motion));
        assertTrue(publisher.drain(8, 9).isEmpty());
        publisher.replace(new Copy(7, 2, 2, 1, 1, 12, motion));
        var messages = publisher.drain(8, 100);
        assertEquals(List.of(10L, 12L, 12L, 22L), messages.stream().map(Copy::date).toList());
        assertEquals(List.of(1L, 1L, 2L, 2L), messages.stream().map(Copy::owner).toList());
        assertNull(messages.get(1).leg());
        assertEquals(motion, messages.get(2).leg());
        assertNull(messages.getLast().leg());
        for (int i = 1; i < messages.size(); i++) {
            assertTrue(messages.get(i).sequence() > messages.get(i - 1).sequence());
        }
    }

    @Test
    void disjointCellsAllowReentryAndLegEndpointPersists() {
        var bands = new BandPublisher(grid, Map.of(8L, List.of(cell, grid.key(new Vec3(55, 5, 5)))),
                                      2, 1, 1000, 2);
        bands.replace(change(0, 1, leg(0, 1000, 0, 45, 1)));
        var messages = bands.drain(8, 500);
        assertEquals(List.of(14L, 37L, 44L), messages.stream().map(Copy::date).toList());
        assertNotNull(messages.getLast().leg());
    }

    @Test
    void missingOrExceededSpeedBoundBroadcasts() {
        for (double speed : new double[]{Double.NaN, 100}) {
            var bands = new BandPublisher(grid, Map.of(8L, List.of(cell), 9L, List.of(0L)), 2, 1, speed, 2);
            var motion = leg(75, -1000, 0, 5, 1);
            bands.replace(change(0, 1, motion));
            for (long reader : List.of(8L, 9L)) {
                assertEquals(motion, bands.drain(reader, 10).getFirst().leg());
            }
        }
    }
}
