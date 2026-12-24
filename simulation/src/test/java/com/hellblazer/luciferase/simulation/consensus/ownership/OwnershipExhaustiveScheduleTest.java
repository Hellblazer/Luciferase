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
 * expanded once, and the schedules are counted over the graph: they are not run one by one. {@link World#check} holds
 * I1, I2, I5 and I6 after every step taken and {@link World#deliver} holds I4 on every delivery; at every end the test
 * also says who has the entity.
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
            case DELIVER_A -> world.deliver(world.a());
            case DELIVER_B -> world.deliver(world.b());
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
               .append(node.appliedOwnOpening)
               .append(node.created)
               .append(node.rejected)
               .append(node.crossing)
               .append(node.ended)
               .append(node.removing);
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

    /** The steps of the second search. A ticks only when the schedule says so: it may apply any number of blocks first. */
    private enum Lag {
        DECIDE, LOSE, CANCEL, DELIVER_A, TICK_A, DELIVER_B
    }

    private record LagStep(Lag kind, BatchId batch) {
    }

    /**
     * A's move of a new entity is pending, and with it the opening of an older run of A, which closes A's current run if
     * it is decided after that run's batch 0. B removes the entity as soon as it runs it.
     */
    private static World lagging() {
        var world = World.open();
        world.a().create(E, cell(1));
        world.a().cross(E, BUBBLE_B);
        world.a().tick();
        world.a().log.submit(new Batch(Batch.FORMAT, new BatchId(A, 777, 0), false, List.of(), null, 0, List.of(),
                                       List.of(), 0));
        return world;
    }

    private static void take(World world, LagStep step) {
        var submission = step.batch == null ? null : world.log.pending()
                                                              .stream()
                                                              .filter(s -> s.batch.id().equals(step.batch))
                                                              .findFirst()
                                                              .orElseThrow();
        switch (step.kind) {
            case DECIDE -> world.decide(submission);
            case LOSE -> world.log.lose(submission);
            case CANCEL -> world.log.cancel(submission);
            case DELIVER_A -> world.deliver(world.a());
            case TICK_A -> world.a().tick();
            case DELIVER_B -> {
                world.deliver(world.b());
                if (world.b().running().contains(E)) {
                    world.b().remove(E);
                }
                world.b().tick();
            }
        }
        // B is not what this search is about: it sends again at once what it has to.
        if (!world.b().ended.isEmpty()) {
            world.b().tick();
        }
        world.check();
    }

    private static List<LagStep> lagSteps(World world, boolean disturbed) {
        var steps = new ArrayList<LagStep>();
        var ids = new LinkedHashSet<BatchId>();
        world.log.pending().forEach(s -> ids.add(s.batch.id()));
        for (var id : ids) {
            steps.add(new LagStep(Lag.DECIDE, id));
            if (!disturbed) {
                steps.add(new LagStep(Lag.LOSE, id));
                steps.add(new LagStep(Lag.CANCEL, id));
            }
        }
        if (world.a().log.behind()) {
            steps.add(new LagStep(Lag.DELIVER_A, null));
        }
        if (world.b().log.behind()) {
            steps.add(new LagStep(Lag.DELIVER_B, null));
        }
        steps.add(new LagStep(Lag.TICK_A, null));
        return steps;
    }

    /** Whether the log, as far as it goes, has removed the entity; fails if a later block gives it an entry again. */
    private static boolean removedForGood(World world) {
        var maps = new OwnershipMaps();
        boolean removed = false;
        for (long h = 1; h <= world.log.height(); h++) {
            var result = maps.apply(world.log.block(h), h);
            removed |= result.removed().stream().anyMatch(r -> r.entityId().equals(E));
            if (removed) {
                long height = h;
                assertTrue(maps.ownership().owned(E).isEmpty(), () -> "block " + height + " brought " + E + " back");
            }
        }
        return removed;
    }

    private long removedEnds;

    /** @return how many schedules continue from the state, or -1 if the last step left the state as it was */
    private long searchLagging(List<LagStep> path, boolean disturbed, String before) {
        assertTrue(path.size() < 60, () -> "a schedule does not end: " + path);
        var world = lagging();
        path.forEach(step -> take(world, step));
        var removed = removedForGood(world);
        var key = key(world, null) + disturbed;
        if (key.equals(before)) {
            return -1;
        }
        var known = memo.get(key);
        if (known != null) {
            return known;
        }
        long schedules = 0;
        for (var step : lagSteps(world, disturbed)) {
            var longer = new ArrayList<>(path);
            longer.add(step);
            var more = searchLagging(longer, disturbed || step.kind == Lag.LOSE || step.kind == Lag.CANCEL, key);
            schedules += Math.max(0, more);
        }
        if (schedules == 0) {
            assertTrue(world.log.pending().isEmpty() && !world.a().log.behind() && !world.b().log.behind());
            if (removed) {
                removedEnds++;
                assertTrue(world.runners(E).isEmpty(), () -> "removed, and run by " + world.runners(E) + ": " + path);
            } else {
                assertEquals(1, world.runners(E).size(), () -> world.runners(E) + " after " + path);
            }
            ends++;
            schedules = 1;
        }
        memo.put(key, schedules);
        return schedules;
    }

    @Test
    void everyOrderOfAMoveALateOpeningAndARemovalWithSeveralBlocksAppliedBetweenTicksAndOneDisturbance() {
        memo.clear();
        ends = 0;
        removedEnds = 0;
        var schedules = searchLagging(List.of(), false, "");
        System.out.println("LAGGING states=" + memo.size() + " schedules=" + schedules + " ends=" + ends
                           + " removedEnds=" + removedEnds);
        assertTrue(memo.size() > 100 && removedEnds > 0, () -> "states " + memo.size() + ", removals " + removedEnds);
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
