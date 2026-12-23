/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.*;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-025, "Test Plan": randomized. Four nodes, entities going back and forth between three of them, with seeded loss,
 * repetition and lag, and now and then a removal, a cancelled submission or a restart. I1 and I6 hold after every step;
 * at the end, with no more loss, I2, I3 and I5. A failure names its seed.
 */
@Timeout(60)
class OwnershipRandomScheduleTest {

    private static final int STEPS = 400;

    /** Totals over all seeds, so that the run cannot pass without having done anything. */
    private long moves;
    private long removals;
    private long restarts;
    private long lost;

    private void run(long seed) {
        var random = new Random(seed);
        var world = World.unopened(seed);
        world.settle();
        var hosts = List.of(world.a(), world.b(), world.c());
        var bubbles = List.of(BUBBLE_A, BUBBLE_B, BUBBLE_C);
        var ids = new ArrayList<String>();
        var removed = new HashSet<String>();
        var goneWithACrash = new HashSet<String>();
        int next = 0;
        for (int i = 0; i < 6; i++) {
            var id = "e" + next++;
            hosts.get(i % 3).create(id, cell(i % 3 + 1));
            ids.add(id);
        }
        for (int step = 0; step < STEPS; step++) {
            var host = hosts.get(random.nextInt(3));
            var choice = random.nextInt(100);
            if (choice < 12) {
                var running = List.copyOf(host.running());
                if (!running.isEmpty()) {
                    host.cross(running.get(random.nextInt(running.size())), bubbles.get(random.nextInt(3)));
                }
            } else if (choice < 14) {
                var running = List.copyOf(host.running());
                if (!running.isEmpty()) {
                    var id = running.get(random.nextInt(running.size()));
                    host.crossing.remove(id);
                    if (host.maps.ownership().creator(id).isEmpty()) {
                        removed.add(id);
                    }
                    host.remove(id);
                }
            } else if (choice < 15) {
                var id = "e" + next++;
                if (host.running().size() + 1 < 8 && host.alive && host.outbox.firstBatchApplied(host.self, host.maps)) {
                    host.create(id, cell(hosts.indexOf(host) + 1));
                    ids.add(id);
                }
            } else if (choice < 40) {
                host.tick();
            } else if (choice < 65) {
                var pending = world.log.pending();
                if (!pending.isEmpty()) {
                    var submission = pending.get(random.nextInt(pending.size()));
                    var fate = random.nextInt(100);
                    if (fate < 15) {
                        world.log.lose(submission);
                    } else if (fate < 25) {
                        world.log.cancel(submission);
                    } else {
                        var height = world.decide(submission);
                        if (random.nextInt(100) < 20) {
                            world.log.repeat(height);
                        }
                    }
                }
            } else if (choice < 68) {
                if (world.log.height() > 0) {
                    world.log.repeat(1 + random.nextInt(world.log.height()));
                }
            } else if (choice < 99) {
                var node = List.copyOf(world.nodes.values()).get(random.nextInt(4));
                for (int i = random.nextInt(4); i >= 0 && node.log.behind(); i--) {
                    world.deliver(node);
                }
            } else {
                // Only an entity that never moved, or is on its way out in a batch that may be lost, goes with the node.
                for (var id : host.store.keySet()) {
                    if (host.maps.ownership().creator(id).isEmpty()) {
                        goneWithACrash.add(id);
                    }
                }
                host.crash();
                host.restart();
                restarts++;
            }
            world.check();
        }
        // No more loss: everything pending is decided, repeatedly, until nothing moves.
        hosts.forEach(h -> h.crossing.clear());
        world.settle();

        world.assertMapsEqual();
        var maps = world.a().maps;
        for (var node : world.nodes.values()) {
            assertTrue(node.outbox.undecided().isEmpty(), () -> "I3: " + node + " " + node.outbox.undecided());
            assertTrue(node.outbox.heldMoves().isEmpty() && node.outbox.heldRemovals().isEmpty(),
                       () -> "I3: " + node + " holds " + node.outbox);
            for (var id : node.store.keySet()) {
                assertEquals(RunRule.Verdict.RUN, node.verdict(id), () -> "I3: " + id + " frozen at " + node);
            }
        }
        maps.ownership()
            .entities()
            .forEach((id, entry) -> assertEquals(List.of(world.node(entry.owner())), world.runners(id),
                                                 () -> "I2: " + id + " and its owner " + world.name(entry.owner())));
        // A removal asked of a node that then stopped may never reach the log; one that did is final.
        world.p().applied.forEach(result -> result.removed().forEach(r -> removed.add(r.entityId())));
        for (var id : ids) {
            boolean run = !world.runners(id).isEmpty();
            if (removed.contains(id)) {
                assertFalse(run, () -> id + " was removed and is run");
            } else if (!run) {
                assertTrue(goneWithACrash.contains(id), () -> "I2: " + id + " is lost, not by a crash");
                lost++;
            }
        }
        for (var result : world.p().applied) {
            moves += result.moved().stream().filter(m -> !m.move().source().equals(m.move().target())).count();
            removals += result.removed().size();
        }
    }

    @Test
    void fourNodesWithSeededLossRepetitionAndLagKeepTheInvariants() {
        for (long seed = 1; seed <= 60; seed++) {
            try {
                run(seed);
            } catch (AssertionError | RuntimeException e) {
                throw new AssertionError("seed " + seed + ": " + e.getMessage(), e);
            }
        }
        assertTrue(moves > 600 && removals > 60 && restarts > 60,
                   () -> "moves " + moves + " removals " + removals + " restarts " + restarts + " lost " + lost);
    }
}
