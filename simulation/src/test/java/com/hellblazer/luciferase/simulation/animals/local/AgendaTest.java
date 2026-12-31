// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.animals.local;

import com.hellblazer.luciferase.simulation.animals.local.Agenda.Item;
import com.hellblazer.luciferase.simulation.animals.local.Agenda.Key;
import com.hellblazer.primeMover.controllers.SimulationController;
import com.hellblazer.primeMover.runtime.Kairos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(60)
class AgendaTest {
    private static Item<Integer> item(long time, int phase, long target, int id) {
        return new Item<>(time, phase, target, new Key(id / 8, id % 4, id % 8), id);
    }

    @Test
    void shuffledInputAndQueuedWakesResolveTogetherInPhaseTargetAndSeedOrder() throws Exception {
        var input = new ArrayList<>(IntStream.range(0, 32).mapToObj(i -> item(5, 1, 2, i)).toList());
        var first = item(5, 0, 9, 32);
        var second = item(5, 1, 1, 33);
        input.add(first);
        input.add(second);
        var expected = run(987, input, input.size());
        assertEquals(List.of(first, second), expected.subList(0, 2));
        assertEquals(input.size(), expected.size());
        assertTrue(expected.containsAll(input));
        assertNotEquals(expected, run(988, input, input.size()), "the seed must break ties");
        for (int i = 0; i < 6; i++) {
            Collections.shuffle(input, new Random(i));
            input.remove(first);
            input.add(first); // the last submission must beat every already queued wake
            assertEquals(expected, run(987, input, i * 5));
        }

        // With seed and origin zero, occurrence = mix(purpose) gives both keys a tie value of zero.
        var low = item(5, 1, 2, 0);
        var high = new Item<>(5, 1, 2, new Key(0, 1, 0x5692161d100b05e5L), 1);
        assertEquals(List.of(low, high), run(0, List.of(high, low), 1));
    }

    private static List<Item<Integer>> run(long seed, List<Item<Integer>> input, int posted) throws Exception {
        var batches = new ArrayList<List<Item<Integer>>>();
        try (var agenda = new Agenda<Integer>(seed, 0, batches::add)) {
            input.subList(0, posted).forEach(agenda::post);
            input.subList(posted, input.size()).forEach(agenda::submit);
            agenda.runThrough(5);
            assertEquals(1, batches.size());
            return batches.getFirst();
        }
    }

    @Test
    void cancellationAndRepostWithSameKeyDoNotResurrectAStaleWake() throws Exception {
        var batches = new ArrayList<List<Item<Integer>>>();
        try (var agenda = new Agenda<Integer>(1, 0, batches::add)) {
            var a = item(2, 0, 1, 1);
            var b = item(3, 0, 1, 2);
            var c = item(4, 0, 1, 1);
            agenda.post(a);
            agenda.submit(b);
            assertEquals(2, agenda.peak());
            assertThrows(IllegalArgumentException.class, () -> agenda.post(c));
            assertTrue(agenda.cancel(a.key()));
            assertFalse(agenda.cancel(a.key()));
            assertTrue(agenda.cancel(b.key()));
            agenda.submit(b);
            agenda.runThrough(0);
            assertTrue(agenda.cancel(b.key()), "cancel the submitted wake after admission");
            agenda.post(c);
            agenda.runThrough(3);
            assertTrue(batches.isEmpty());
            assertEquals(3, agenda.now());
            assertEquals(List.of(c), agenda.pending());
            agenda.runThrough(4);
            assertEquals(List.of(List.of(c)), batches);
            assertFalse(agenda.cancel(c.key()));
        }
    }

    @Test
    void incrementalRunAndRestoreAgreeAcrossIdleTime() throws Exception {
        var trace = new ArrayList<List<Item<Integer>>>();
        var replay = new ArrayList<List<Item<Integer>>>();
        try (var agenda = new Agenda<Integer>(42, 10, trace::add)) {
            agenda.post(item(15, 1, 1, 1));
            agenda.runThrough(12);
            agenda.submit(item(15, 0, 3, 2));
            agenda.post(item(13, 1, 4, 3));
            try (var restored = new Agenda<Integer>(42, agenda.now(), replay::add)) {
                agenda.pending().reversed().forEach(restored::post);
                restored.runThrough(15);
            }
            agenda.runThrough(13);
            assertEquals(List.of(List.of(item(13, 1, 4, 3))), trace);
            agenda.runThrough(15);
            assertEquals(List.of(item(15, 0, 3, 2), item(15, 1, 1, 1)), trace.getLast());
            assertEquals(trace, replay);
            assertTrue(agenda.pending().isEmpty());
        }
    }

    @Test
    void resolverHasControllerAndCanOnlyPostForLaterInstants() throws Exception {
        var ref = new AtomicReference<Agenda<Integer>>();
        var times = new ArrayList<Long>();
        var previous = Kairos.queryController();
        try (var outer = new SimulationController();
             var agenda = new Agenda<Integer>(7, 0, batch -> {
                 var current = ref.get();
                 assertTrue(Kairos.getController().isCalledFromEvent());
                 assertEquals(current.now(), Kairos.currentTime());
                 times.add(current.now());
                 assertThrows(IllegalArgumentException.class, () -> current.post(batch.getFirst()));
                 assertThrows(IllegalStateException.class, () -> current.submit(item(9, 1, 0, 3)));
                 if (current.now() == 1) {
                     current.post(item(2, 1, 0, 2));
                 }
             })) {
            ref.set(agenda);
            Kairos.setController(outer);
            agenda.post(item(1, 1, 0, 1));
            assertSame(outer, Kairos.queryController());
            agenda.runThrough(2);
            assertSame(outer, Kairos.queryController());
            assertEquals(List.of(1L, 2L), times);
            assertThrows(IllegalArgumentException.class, () -> agenda.runThrough(1));
            assertThrows(IllegalArgumentException.class, () -> agenda.submit(item(2, 0, 0, 4)));
        } finally {
            Kairos.setController(previous);
        }
    }
}
