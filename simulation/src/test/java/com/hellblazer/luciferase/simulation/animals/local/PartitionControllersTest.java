// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.animals.local;

import com.hellblazer.luciferase.lucien.motion.*;
import com.hellblazer.luciferase.simulation.animals.local.Agenda.Item;
import com.hellblazer.luciferase.simulation.animals.local.Agenda.Key;
import com.hellblazer.luciferase.simulation.animals.local.DatedView.Copy;
import com.hellblazer.luciferase.simulation.animals.local.DatedView.Sighting;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(60)
class PartitionControllersTest {
    private static final Vec3 ZERO = new Vec3(0, 0, 0);
    private static final Grid GRID = new Grid(ZERO, 512, 4);
    private static final long S = 50, STOP = 270;
    private static final double REACH = 30, RANGE = 9;
    private static final List<Long> INPUTS = List.of(1L, 100L, 101L, STOP);

    private record Step(long time, List<Sighting> endingHits, List<Sighting> seen, int score, Copy mover) {}

    // One stationary sensor and one moving beacon per region. Neither beacon leaves its cell.
    private static Vec3 eye(long side) {
        return new Vec3(256 - side * 6, 240, 240);
    }

    private static Copy beacon(long side, long generation, long time, Vec3 origin, double speed) {
        var leg = new Leg(origin, new Vec3(side * speed, 0, 0), time, time + 170, generation, List.of());
        return new Copy(side, side, 1, generation, generation, time, leg);
    }

    private static Copy initial(long side) {
        return beacon(side, 1, 0, new Vec3(256 - side * 18, 240, 240), 100);
    }

    // The shared model slows on approach and retreats on its second encounter.
    private static Copy decide(Copy self, long time, List<Sighting> seen, int score, boolean hit, int factor) {
        long side = self.id();
        if (time == 100 || (hit && score == 2)) {
            double gap = Math.abs(seen.getFirst().position().x() - eye(side).x()) - RANGE;
            return beacon(side, self.generation() + 1, time, self.leg().at(time), hit ? -100 : gap * factor);
        }
        return self;
    }

    // For these approaches each entry lasts through its delivery. Scan each millisecond without
    // Contact, Agenda, a publication filter or an index. The old cutoff includes the endpoint.
    private static Map<Long, List<Step>> serial(Map<Long, Integer> factors) {
        var history = new ArrayList<>(List.of(initial(1), initial(-1)));
        Map<Long, List<Step>> traces = Map.of(1L, new ArrayList<>(), -1L, new ArrayList<>());
        var inside = new HashSet<Long>();
        for (long t = 1; t <= STOP; t++) {
            for (long side : traces.keySet()) {
                var trace = traces.get(side);
                var self = trace.isEmpty() ? initial(side) : trace.getLast().mover();
                var hits = inside.contains(side) ? List.<Sighting>of()
                    : PartitionReference.read(history, t, S + 1, eye(side), RANGE, Set.of(side));
                var seen = PartitionReference.read(history, t, S, eye(side), REACH, Set.of(side));
                inside.remove(side);
                if (seen.getFirst().position().distanceSquared(eye(side)) <= RANGE * RANGE) inside.add(side);
                long date = t - S;
                boolean switchDue = date > 0 && history.stream().anyMatch(c -> c.id() != side && c.date() == date);
                if (!switchDue && hits.isEmpty() && !INPUTS.contains(t)) continue;
                int score = (trace.isEmpty() ? 0 : trace.getLast().score()) + hits.size();
                var next = decide(self, t, seen, score, !hits.isEmpty(), factors.get(side));
                if (next != self) history.add(next);
                trace.add(new Step(t, hits, seen, score, next));
            }
        }
        return traces;
    }

    private static final class Region implements AutoCloseable {
        final long side;
        final int factor;
        final Leg sensor;
        final BandPublisher publisher;
        final DatedView view = new DatedView(GRID, S);
        final Agenda<Contact> agenda = new Agenda<>(97, 0, this::resolve);
        final List<Step> trace = new ArrayList<>();
        final List<Copy> retries = new ArrayList<>();
        Copy mover;
        int score;

        Region(long side, int factor) {
            this.factor = factor;
            this.side = side;
            sensor = new Leg(eye(side), ZERO, 0, STOP, 1, List.of());
            publisher = new BandPublisher(GRID, Map.of(-side, List.of(GRID.key(eye(-side)))), REACH, 0, 100, S);
            mover = initial(side);
            publisher.replace(mover);
            for (long t : INPUTS) agenda.submit(new Item<>(t, 2, side, new Key(side, 2, t), null));
        }

        void advance(Region peer, Random random) throws Exception {
            long limit = Math.min(STOP, peer.agenda.now() + S);
            var messages = new ArrayList<>(peer.publisher.drain(side, peer.agenda.now()));
            if (!messages.isEmpty()) {
                retries.addAll(messages);
                if (random.nextBoolean()) messages.addAll(retries);
                Collections.shuffle(messages, random);
                for (var copy : messages) {
                    view.admit(copy);
                    if (copy.date() == 0 || copy.date() + S <= agenda.now()) continue;
                    var key = new Key(side, 1, copy.sequence());
                    if (agenda.pending().stream().noneMatch(item -> item.key().equals(key))) {
                        agenda.submit(new Item<>(copy.date() + S, 1, side, key, null));
                    }
                }
            }
            agenda.runThrough(random.nextLong(agenda.now() + 1, limit + 1));
            assertTrue(agenda.now() <= peer.agenda.now() + S);
        }

        void resolve(List<Item<Contact>> batch) {
            long t = agenda.now();
            List<Sighting> hits = List.of();
            for (var item : batch) {
                if (item.phase() == 0) {
                    var contact = item.payload();
                    hits = view.ending(t, eye(side), RANGE, Set.of(side));
                    assertEquals(List.of(new Sighting(-side, -side, contact.target().at(t))), hits);
                    score++;
                } else if (item.phase() == 1 || t == 1) {
                    // This fixture has one pair. Phase 0 at t has already resolved
                    // against the old view. Only future predictions are superseded.
                    for (var pending : agenda.pending()) {
                        if (pending.phase() == 0) assertTrue(agenda.cancel(pending.key()));
                    }
                    var leg = view.visible(-side, t).orElseThrow().leg();
                    Contact.predict(side, sensor, leg, t, RANGE, score == 0).ifPresent(contact ->
                        agenda.post(new Item<>(contact.due(), 0, side, new Key(side, 0, leg.version()), contact)));
                }
            }
            var seen = view.observe(t, eye(side), REACH, Set.of(side));
            var next = decide(mover, t, seen, score, !hits.isEmpty(), factor);
            if (next != mover) publisher.replace(next);
            mover = next;
            trace.add(new Step(t, hits, seen, score, mover));
        }

        @Override public void close() {
            agenda.close();
        }
    }

    @Test
    void independentControllersMatchSerialHistoryAcrossVisibilityChanges() throws Exception {
        var expected = compareControllers(Map.of(1L, 10, -1L, 10));
        for (var trace : expected.values()) {
            assertEquals(List.of(150L, 200L), hitDates(trace));
            assertEquals(3, trace.getLast().mover().generation());
        }
    }

    @Test
    void visibleRetreatCancelsTheOtherControllersPendingContact() throws Exception {
        // The faster approach triggers a retreat at 177 ms. Its publication at 227 ms
        // invalidates the other sensor's prediction for 243 ms.
        var traces = compareControllers(Map.of(1L, 13, -1L, 7));
        assertEquals(List.of(150L, 177L), hitDates(traces.get(-1L)));
        assertEquals(List.of(150L), hitDates(traces.get(1L)));
        assertTrue(traces.get(1L).stream().anyMatch(s -> s.time() == 227));
    }

    private static List<Long> hitDates(List<Step> trace) {
        return trace.stream().filter(s -> !s.endingHits().isEmpty()).map(Step::time).toList();
    }

    private static Map<Long, List<Step>> compareControllers(Map<Long, Integer> factors) throws Exception {
        var expected = serial(factors);
        var random = new Random(97);
        for (int trial = 0; trial < 8; trial++) {
            try (var left = new Region(1, factors.get(1L)); var right = new Region(-1, factors.get(-1L))) {
                while (left.agenda.now() < STOP || right.agenda.now() < STOP) {
                    long a = left.agenda.now(), b = right.agenda.now();
                    if (b == STOP || b - a == S || (a < STOP && a - b < S && random.nextBoolean())) {
                        left.advance(right, random);
                    } else {
                        right.advance(left, random);
                    }
                }
                for (var region : List.of(left, right)) {
                    String at = "trial " + trial + ", region " + region.side;
                    assertIterableEquals(expected.get(region.side), region.trace, at);
                    assertEquals(expected.get(region.side).getLast().score(), region.score, at);
                }
            }
        }
        return expected;
    }
}
