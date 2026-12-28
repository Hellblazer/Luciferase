/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Random;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Seeded interleavings of one handover that goes wrong: A moves an entity to B, B is lost, and an operator reassigns
 * it to A. In a random order, A and C apply blocks and tick, submissions are decided, state messages arrive or are
 * lost, and A restarts or restores a checkpoint. The world's invariants are checked after every step, and at the end
 * exactly one node runs the entity and nothing waits.
 */
@Timeout(60)
class HandoverInterleavingTest {

    private static final int SEEDS = 1500;
    private static final int STEPS = 40;

    @Test
    void aReassignedEntityEndsWithOneRunnerAndNothingWaiting() {
        for (int seed = 0; seed < SEEDS; seed++) {
            try {
                interleave(seed);
            } catch (AssertionError e) {
                throw new AssertionError("seed " + seed + ": " + e.getMessage(), e);
            }
        }
    }

    private void interleave(int seed) {
        var random = new Random(seed);
        var world = World.open();
        world.ageing = true;
        world.holdMail = true;
        var entity = world.a().create(cell(1));
        world.tickAll();
        world.a().cross(entity, BUBBLE_B);
        world.a().tick();
        world.decide(world.only(A));
        world.a().crossing.clear();
        world.catchUp(world.b());
        world.b().crash();
        world.catchUp(world.c());
        world.c().reassignment = Reassignment.start(B, A, world.c().maps);
        world.c().tick();
        world.decide(world.only(C));

        for (int step = 0; step < STEPS; step++) {
            act(world, random);
            world.check();
        }
        world.settle(world.b());
        assertEquals(List.of(world.a()), world.runners(entity));
        assertTrue(world.a().maps.ownership().waiting().isEmpty());
    }

    private void act(World world, Random random) {
        var a = world.a();
        var c = world.c();
        switch (random.nextInt(10)) {
            case 0, 1 -> deliverOne(world, a);
            case 2 -> deliverOne(world, c);
            case 3 -> a.tick();
            case 4 -> (random.nextBoolean() ? c : world.p()).tick();
            case 5 -> {
                var pending = world.log.pending().stream().filter(s -> !s.from.equals(B)).toList();
                if (!pending.isEmpty()) {
                    world.decide(pending.get(random.nextInt(pending.size())));
                }
            }
            case 6 -> {
                if (!world.mail.isEmpty()) {
                    var letter = world.mail.get(random.nextInt(world.mail.size()));
                    if (random.nextBoolean()) {
                        world.hand(letter);
                    } else {
                        world.mail.remove(letter);
                    }
                }
            }
            case 7 -> {
                a.crash();
                a.restart();
            }
            default -> {
                // A checkpoint of C's, which is at least as far as A: taken while A runs, or as its first act.
                if (c.log.height() >= a.log.height()) {
                    if (random.nextBoolean()) {
                        a.restartFrom(c.maps.checkpoint(), c.log.height());
                    } else {
                        a.crash();
                        a.restartFromCheckpoint(c.maps.checkpoint(), c.log.height());
                    }
                }
            }
        }
    }

    private void deliverOne(World world, TestNode node) {
        if (node.alive && node.log.behind()) {
            world.deliver(node);
        }
    }
}
