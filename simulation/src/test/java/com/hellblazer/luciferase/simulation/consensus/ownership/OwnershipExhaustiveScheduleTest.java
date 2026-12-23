/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-025, "Test Plan": exhaustive. One entity, two batches at one version from two steps of its life (the move to B,
 * then the withdrawal after B left the view), a repeat of each, and every order; and a crash and restart of the source
 * or of the target between any two steps.
 * <p>
 * A schedule is a sequence of steps from there to the end: a pending batch is decided into the next block, a node applies
 * its next block, or, once per schedule, A or B stops and starts again; after every step each live node ticks. The search
 * walks the graph of reachable states. Every step out of every reachable state is taken once, with its checks; the key
 * of a state is everything that decides how a schedule can go on from it, so a state that many schedules reach is
 * expanded once, and the schedules are counted over the graph: they are not run one by one. I1 and I6 are checked
 * after every step taken, I4 on every delivery, I2 at every end.
 */
@Timeout(60)
class OwnershipExhaustiveScheduleTest {

    private static final String E = "e";

    private enum Kind {
        DECIDE, DELIVER_A, DELIVER_B, CRASH_A, CRASH_B
    }

    private record Step(Kind kind, BatchId batch) {
    }

    private record Count(long states, long schedules, long maximalEnds) {
    }

    /** Both batches and a repeat of each pending, nothing applied yet. */
    private static World start(boolean movedBefore) {
        var world = World.open();
        if (movedBefore) {
            world.c().create(E, cell(3));
            world.c().cross(E, BUBBLE_A);
            world.settle();
        } else {
            world.a().create(E, cell(1));
        }
        var a = world.a();
        a.cross(E, BUBBLE_B);
        a.tick();
        var move = world.only(A);
        a.view.remove(B);
        a.tick();
        var withdrawal = world.log.pendingFrom(A).get(1);
        a.view.add(B);
        a.crossing.clear();
        a.log.submit(move.batch);
        a.log.submit(withdrawal.batch);
        assertEquals(4, world.log.pending().size());
        assertEquals(move.batch.moves().getFirst().version(), withdrawal.batch.moves().getFirst().version());
        return world;
    }

    private static List<Step> steps(World world, boolean crashed) {
        var steps = new ArrayList<Step>();
        var ids = new LinkedHashSet<BatchId>();
        world.log.pending().forEach(s -> ids.add(s.batch.id()));
        ids.forEach(id -> steps.add(new Step(Kind.DECIDE, id)));
        if (world.a().log.behind()) {
            steps.add(new Step(Kind.DELIVER_A, null));
        }
        if (world.b().log.behind()) {
            steps.add(new Step(Kind.DELIVER_B, null));
        }
        if (!crashed) {
            steps.add(new Step(Kind.CRASH_A, null));
            steps.add(new Step(Kind.CRASH_B, null));
        }
        return steps;
    }

    private static void take(World world, Step step) {
        switch (step.kind) {
            case DECIDE -> world.decide(world.log.pending()
                                                 .stream()
                                                 .filter(s -> s.batch.id().equals(step.batch))
                                                 .findFirst()
                                                 .orElseThrow());
            case DELIVER_A -> deliver(world, world.a());
            case DELIVER_B -> deliver(world, world.b());
            case CRASH_A, CRASH_B -> {
                var node = step.kind == Kind.CRASH_A ? world.a() : world.b();
                node.crash();
                node.restart();
            }
        }
        world.a().tick();
        world.b().tick();
        world.check();
    }

    /** I4: a block the node has applied before leaves its maps as they were. */
    private static void deliver(World world, TestNode node) {
        var height = node.log.height() + 1;
        var batch = world.log.block(height);
        boolean repeat = false;
        for (long h = 1; h < height; h++) {
            repeat |= world.log.block(h).id().equals(batch.id());
        }
        var before = repeat ? node.maps.checkpoint() : null;
        world.deliver(node);
        if (repeat) {
            assertArrayEquals(before, node.maps.checkpoint(), () -> "I4: " + node + " changed on a repeat");
        }
    }

    /** Everything that decides how the schedule can go on, and what its end must look like. */
    private static String key(World world, Kind crash) {
        var key = new StringBuilder().append(crash);
        for (long h = 1; h <= world.log.height(); h++) {
            key.append('|').append(world.log.block(h).id());
        }
        var pending = world.log.pending().stream().map(s -> s.batch.id().toString()).sorted().toList();
        key.append(pending);
        for (var node : List.of(world.a(), world.b())) {
            key.append(node.log.height())
               .append(Arrays.toString(node.maps.checkpoint()))
               .append(node.outbox)
               .append(node.store)
               .append(node.built)
               .append(node.created)
               .append(node.rejected)
               .append(node.crossing)
               .append(node.ended);
        }
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(key.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** I2 at an end: the entity is run by its owner, or by its creator if no move ever counted, or it is gone (D6). */
    private void end(World world, boolean movedBefore, Kind crash) {
        var a = world.a();
        var b = world.b();
        assertEquals(a.maps, b.maps, "I5: A and B applied the same blocks");
        var owner = owner(a, E);
        outcomes.add(owner == null ? "gone" : world.name(owner));
        if (owner == null) {
            // Gone from the map: it never moved. Only the crash of its creator can leave it run by nobody.
            assertFalse(movedBefore, "an entity that was in the map is not lost");
            if (crash == Kind.CRASH_A) {
                assertTrue(world.runners(E).isEmpty(), "never moved, lost with A");
            } else {
                assertEquals(List.of(a), world.runners(E));
            }
        } else {
            assertEquals(List.of(world.node(owner)), world.runners(E), () -> "owned by " + world.name(owner));
        }
    }

    private final Map<String, Long> memo     = new HashMap<>();
    private final Set<String>       outcomes = new TreeSet<>();
    private long                    ends;

    /** @return how many schedules continue from the state that {@code path} reaches */
    private long search(boolean movedBefore, List<Step> path, Kind crash) {
        assertTrue(path.size() < 60, () -> "a schedule does not end: " + path);
        var world = start(movedBefore);
        path.forEach(step -> take(world, step));
        var key = key(world, crash);
        var known = memo.get(key);
        if (known != null) {
            return known;
        }
        var next = steps(world, crash != null);
        long schedules = 0;
        if (next.stream().allMatch(s -> s.kind == Kind.CRASH_A || s.kind == Kind.CRASH_B)) {
            // Nothing is left to decide or apply: the schedule may end here, or go on through a crash.
            end(world, movedBefore, crash);
            ends++;
            schedules++;
        }
        for (var step : next) {
            var longer = new ArrayList<>(path);
            longer.add(step);
            schedules += search(movedBefore, longer,
                                step.kind == Kind.CRASH_A || step.kind == Kind.CRASH_B ? step.kind : crash);
        }
        memo.put(key, schedules);
        return schedules;
    }

    private Count explore(boolean movedBefore) {
        memo.clear();
        outcomes.clear();
        ends = 0;
        var schedules = search(movedBefore, List.of(), null);
        return new Count(memo.size(), schedules, ends);
    }

    @Test
    void everyOrderOfTwoBatchesAtOneVersionWithRepeatsAndACrash() {
        var neverMoved = explore(false);
        var neverMovedOutcomes = Set.copyOf(outcomes);
        var moved = explore(true);
        assertEquals(new Count(8_161, 856_332_996L, 66), neverMoved, "never moved: states, schedules, ends");
        assertEquals(Set.of("A", "B", "gone"), neverMovedOutcomes, "who has the entity at an end");
        assertEquals(new Count(9_027, 1_555_809_972L, 66), moved, "moved once before: states, schedules, ends");
        assertEquals(Set.of("A", "B"), outcomes, "who has the entity at an end");
    }
}
