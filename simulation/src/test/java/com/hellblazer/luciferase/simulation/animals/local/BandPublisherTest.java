// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.animals.local;

import com.hellblazer.luciferase.lucien.motion.Grid;
import com.hellblazer.luciferase.lucien.motion.Leg;
import com.hellblazer.luciferase.lucien.motion.Vec3;
import com.hellblazer.luciferase.simulation.animals.local.DatedView.Copy;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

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
    void unchangedLegEntersAtExpandedFaceAndWithdrawsJustOutside() {
        var motion = leg(0, 1000, 0, 70, 1);
        publisher.replace(change(0, 1, motion));
        assertTrue(publisher.drain(8, 14).isEmpty());
        var entry = publisher.drain(8, 15).getFirst();
        assertEquals(15, entry.date());
        assertEquals(motion, entry.leg());
        assertTrue(publisher.drain(8, 35).isEmpty());
        var exit = publisher.drain(8, 36).getFirst();
        assertNull(exit.leg());
        assertEquals(36, exit.date());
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
        assertEquals(List.of(45L, 50L, 80L), messages.stream().map(Copy::date).toList());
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
        assertEquals(List.of(10L, 12L, 12L, 21L), messages.stream().map(Copy::date).toList());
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
        assertEquals(List.of(15L, 36L, 45L), messages.stream().map(Copy::date).toList());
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
