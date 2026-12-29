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
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Predicate;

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
 * also says who has the entity. Further searches take a late opening with several blocks applied between two ticks, a node
 * that is asked for things while its run closes, and one handover with its state message, its arrival and its release in
 * every order, with either node stopping at any point.
 */
// A guard against a search that does not end, not a bound on speed. The longest method took about 40 s on a cloud machine
// with four cores, and 67 s on a slow one on 2026-12-28, which a guard of 60 s failed, when a branch replayed its
// schedule on a new world. A branch now copies the world, and the class takes a third of the time it did. The guard stays
// several times the honest time so that a slow machine does not look like a hang.
@Timeout(300)
class OwnershipExhaustiveScheduleTest {

    private final MessageDigest digest = sha256();

    /** The one entity of a schedule, as minted: every replay of a world gives it the same identifier. */
    private String entity;

    private enum Kind {
        DECIDE, DELIVER_A, DELIVER_B, CRASH_A, CRASH_B
    }

    private record Step(Kind kind, BatchId batch) {
    }

    private record Count(long states, long schedules, long maximalEnds) {
    }

    /** Both batches and a repeat of each pending, nothing applied yet. */
    private World start(boolean movedBefore, boolean checking) {
        var world = World.open(checking);
        if (movedBefore) {
            entity = world.c().create(cell(3));
            world.c().cross(entity, BUBBLE_A);
            world.settle();
        } else {
            entity = world.a().create(cell(1));
        }
        var a = world.a();
        a.cross(entity, BUBBLE_B);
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

    private List<Step> steps(World world, boolean crashed) {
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

    private void take(World world, Step step) {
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
        settleWaits(world);
        world.check();
    }

    /** Whether the batch does nothing but end waits, or take over the regions of the node's earlier run. */
    private static boolean onlySettles(Batch batch) {
        var regions = batch.regions();
        return !(batch.arrivals().isEmpty() && batch.releases().isEmpty() && regions.arrivals().isEmpty()
                 && regions.takeovers().isEmpty()) && batch.moves().isEmpty() && batch.removals().isEmpty();
    }

    /** Whether the batch only takes over the regions of the node's earlier run, or says that they have arrived. */
    private static boolean onlyRegions(Batch batch) {
        return onlySettles(batch) && batch.arrivals().isEmpty() && batch.releases().isEmpty();
    }

    /**
     * A node that opens a new run gets its regions back by two more batches. No search here is about their order with the
     * others: they are decided when they are submitted, and A and B apply them as soon as they come to them. The random
     * schedules take them in any order.
     */
    private static void regionsComeBack(World world) {
        settle(world, OwnershipExhaustiveScheduleTest::onlyRegions);
    }

    /**
     * In the searches that are not about them, an arrival or a release is decided as soon as it is submitted, and A and B
     * apply it as soon as they come to it. The fourth search takes them in any order.
     */
    private static void settleWaits(World world) {
        settle(world, OwnershipExhaustiveScheduleTest::onlySettles);
    }

    private static void settle(World world, Predicate<Batch> which) {
        for (boolean busy = true; busy; ) {
            var said = world.log.pending().stream().filter(s -> which.test(s.batch)).toList();
            said.forEach(world::decide);
            busy = !said.isEmpty();
            for (var node : List.of(world.a(), world.b())) {
                while (node.log.behind() && which.test(world.log.block(node.log.height() + 1))) {
                    world.deliver(node);
                    node.tick();
                    busy = true;
                }
            }
        }
    }

    /**
     * Everything that decides how the schedule can go on, and what its end must look like.
     *
     * @param restarts whether A or B may still start again: it then reads the whole log, and else only what it has not
     *                 applied, since the rest is in its maps
     */
    private String key(World world, Object label, boolean restarts) {
        var key = new StringBuilder().append(label);
        long read = restarts ? 0 : Math.min(world.a().log.height(), world.b().log.height());
        for (long h = read + 1; h <= world.log.height(); h++) {
            key.append('|').append(world.log.block(h).id());
        }
        var pending = world.log.pending().stream().map(s -> s.batch.id().toString()).sorted().toList();
        key.append(pending);
        for (var node : List.of(world.a(), world.b())) {
            // The checkpoint goes into the digest as the bytes it is, after its length.
            var checkpoint = node.checkpoint();
            key.append(node.log.height()).append('#').append(checkpoint.length).append(':');
            add(key);
            digest.update(checkpoint);
            key.append(node.outbox)
               .append(node.states)
               .append(node.store)
               .append(node.copies)
               .append(node.built)
               .append(world.open(node))
               .append(node.creations.snapshot().ids())
               .append(node.rejected)
               .append(node.crossing)
               .append(node.ended)
               .append(node.removing);
        }
        add(key);
        return HexFormat.of().formatHex(digest.digest());
    }

    /** Feeds what {@code text} holds to the digest and empties it. */
    private void add(StringBuilder text) {
        digest.update(text.toString().getBytes(StandardCharsets.UTF_8));
        text.setLength(0);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** I2 at an end: the entity is run by its owner, or by its creator if no move ever counted, or it is gone (D6). */
    private void end(World world, boolean movedBefore, Kind crash) {
        var a = world.a();
        var b = world.b();
        assertEquals(a.maps, b.maps, "I5: A and B applied the same blocks");
        var owner = owner(a, entity);
        outcomes.add(owner == null ? "gone" : world.name(owner));
        if (owner == null) {
            // Gone from the map: it never moved. Only the crash of its creator can leave it run by nobody.
            assertFalse(movedBefore, "an entity that was in the map is not lost");
            if (crash == Kind.CRASH_A) {
                assertTrue(world.runners(entity).isEmpty(), "never moved, lost with A");
            } else {
                assertEquals(List.of(a), world.runners(entity));
            }
        } else {
            assertEquals(List.of(world.node(owner)), world.runners(entity), () -> "owned by " + world.name(owner));
        }
    }

    private final Map<String, Long> memo     = new HashMap<>();
    private final Set<String>       outcomes = new TreeSet<>();
    private long                    ends;

    /**
     * A new world that has taken the schedule, for a search's first state and for an end whose world a longer schedule
     * has taken; a branch otherwise takes a {@link World#copy}. The setup is the same every time and a search has
     * checked each prefix of a schedule when it first reached it, so the setup is checked on the empty schedule alone and
     * otherwise only what the last step did.
     */
    private <S> World replay(List<S> path, Function<Boolean, World> setup, BiConsumer<World, S> take) {
        var world = setup.apply(path.isEmpty());
        for (int i = 0; i < path.size(); i++) {
            world.checking = i == path.size() - 1;
            take.accept(world, path.get(i));
        }
        return world;
    }

    /**
     * The world after {@code path}: {@code before}, which has taken all of it but the last step and which nobody needs
     * any more, or a new one if that is null.
     */
    private <S> World goOn(World before, List<S> path, Function<Boolean, World> setup, BiConsumer<World, S> take) {
        if (before == null) {
            return replay(path, setup, take);
        }
        take.accept(before, path.getLast());
        return before;
    }

    /** @return how many schedules continue from the state that {@code path} reaches */
    private long search(boolean movedBefore, List<Step> path, Kind crash, World before) {
        assertTrue(path.size() < 60, () -> "a schedule does not end: " + path);
        var world = goOn(before, path, checking -> start(movedBefore, checking), this::take);
        var key = key(world, crash, crash == null);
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
                                step.kind == Kind.CRASH_A || step.kind == Kind.CRASH_B ? step.kind : crash,
                                step == next.getLast() ? world : world.copy());
        }
        memo.put(key, schedules);
        return schedules;
    }

    private Count explore(boolean movedBefore) {
        memo.clear();
        outcomes.clear();
        ends = 0;
        var schedules = search(movedBefore, List.of(), null, null);
        return new Count(memo.size(), schedules, ends);
    }

    /** The opening of an older run of A. */
    private static final BatchId LATE = new BatchId(A, 777, 0);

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
    private World lagging(boolean checking) {
        var world = World.open(checking);
        entity = world.a().create(cell(1));
        world.a().cross(entity, BUBBLE_B);
        world.a().tick();
        world.a().log.submit(new Batch(Batch.FORMAT, LATE, false, List.of(), null, 0, List.of(),
                                       List.of(), 0));
        return world;
    }

    private void take(World world, LagStep step) {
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
                if (world.b().running().contains(entity)) {
                    world.b().remove(entity);
                }
                world.b().tick();
            }
        }
        // B is not what this search is about: it sends again at once what it has to.
        if (!world.b().ended.isEmpty()) {
            world.b().tick();
        }
        regionsComeBack(world);
        world.check();
    }

    private List<LagStep> lagSteps(World world, boolean disturbed) {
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
    private boolean removedForGood(World world) {
        var maps = new OwnershipMaps();
        boolean removed = false;
        for (long h = 1; h <= world.log.height(); h++) {
            var result = maps.apply(world.log.block(h), h);
            removed |= result.removed().stream().anyMatch(r -> r.entityId().equals(entity));
            if (removed) {
                long height = h;
                assertTrue(maps.ownership().owned(entity).isEmpty(), () -> "block " + height + " brought " + entity + " back");
            }
        }
        return removed;
    }

    private long removedEnds;
    private long lostEnds;

    /** Whether the log has the opening of A's older run, which closed the run that made the entity. */
    private static boolean openedLate(World world) {
        for (long h = 1; h <= world.log.height(); h++) {
            if (world.log.block(h).id().equals(LATE)) {
                return true;
            }
        }
        return false;
    }

    /** @return how many schedules continue from the state, or -1 if the last step left the state as it was */
    private long searchLagging(List<LagStep> path, boolean disturbed, String before, World reached) {
        assertTrue(path.size() < 60, () -> "a schedule does not end: " + path);
        var world = goOn(reached, path, this::lagging, this::take);
        var removed = removedForGood(world);
        var key = key(world, removed, false) + disturbed;
        if (key.equals(before)) {
            return -1;
        }
        var known = memo.get(key);
        if (known != null) {
            return known;
        }
        long schedules = 0;
        var next = lagSteps(world, disturbed);
        for (var step : next) {
            var longer = new ArrayList<>(path);
            longer.add(step);
            // If the last step leaves the state as it was, the world still stands for it below.
            var more = searchLagging(longer, disturbed || step.kind == Lag.LOSE || step.kind == Lag.CANCEL, key,
                                     step == next.getLast() ? world : world.copy());
            schedules += Math.max(0, more);
        }
        if (schedules == 0) {
            assertTrue(world.log.pending().isEmpty() && !world.a().log.behind() && !world.b().log.behind());
            if (removed) {
                removedEnds++;
                assertTrue(world.runners(entity).isEmpty(), () -> "removed, and run by " + world.runners(entity) + ": " + path);
            } else if (owner(world.a(), entity) == null && openedLate(world)) {
                // It never moved, and went with the run of A that the late opening closed: A has no backups.
                lostEnds++;
                assertTrue(world.runners(entity).isEmpty(), () -> world.runners(entity) + " after " + path);
            } else {
                assertEquals(1, world.runners(entity).size(), () -> world.runners(entity) + " after " + path);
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
        lostEnds = 0;
        var schedules = searchLagging(List.of(), false, "", null);
        System.out.println("LAGGING states=" + memo.size() + " schedules=" + schedules + " ends=" + ends
                           + " removedEnds=" + removedEnds + " lostEnds=" + lostEnds);
        assertTrue(memo.size() > 100 && removedEnds > 0 && lostEnds > 0 && ends > removedEnds + lostEnds,
                   () -> "states " + memo.size() + ", ends " + ends + ", removals " + removedEnds + ", lost " + lostEnds);
    }

    /** The steps of the third search: A is asked for things while a late opening of an older run of A is on its way. */
    private enum Gap {
        DECIDE, DELIVER_A, TICK_A, REMOVE, CROSS
    }

    private record GapStep(Gap kind, BatchId batch) {
    }

    /** The four of the closing schedules, as minted. */
    private String removed;
    private String moved;
    private String crosser;
    private String idle;

    /**
     * A runs an entity that changed nodes and three that it made. The move of one to B is submitted, and the opening of
     * an older run of A is pending. The schedule then removes the first and lets another cross to C, at any point.
     */
    private World closing(boolean checking) {
        var world = World.open(checking);
        removed = world.c().create(cell(3));
        world.c().cross(removed, BUBBLE_A);
        world.settle();
        moved = world.a().create(cell(1));
        crosser = world.a().create(cell(1));
        idle = world.a().create(cell(1));
        world.a().cross(moved, BUBBLE_B);
        world.a().tick();
        world.a().log.submit(new Batch(Batch.FORMAT, LATE, false, List.of(), null, 0, List.of(),
                                       List.of(), 0));
        return world;
    }

    /** B and C are not what this search is about: they apply every block and send what they have to at once. */
    private void others(World world) {
        for (boolean busy = true; busy; ) {
            busy = false;
            for (var node : List.of(world.b(), world.c())) {
                world.catchUp(node);
                node.tick();
                for (var submission : world.log.pendingFrom(node.self)) {
                    world.decide(submission);
                    busy = true;
                }
            }
            // That B or C has an entity is no news that A can act on: it is applied as soon as A comes to it.
            while (world.a().log.behind() && onlySettles(world.log.block(world.a().log.height() + 1))) {
                world.deliver(world.a());
                busy = true;
            }
        }
    }

    private void take(World world, GapStep step) {
        switch (step.kind) {
            case DECIDE -> world.decide(world.log.pending()
                                                 .stream()
                                                 .filter(s -> s.batch.id().equals(step.batch))
                                                 .findFirst()
                                                 .orElseThrow());
            case DELIVER_A -> world.deliver(world.a());
            case TICK_A -> world.a().tick();
            case REMOVE -> world.a().remove(removed);
            case CROSS -> world.a().cross(crosser, BUBBLE_C);
        }
        others(world);
        regionsComeBack(world);
        others(world);
        world.check();
    }

    private List<GapStep> gapSteps(World world, List<GapStep> path) {
        var steps = new ArrayList<GapStep>();
        var ids = new LinkedHashSet<BatchId>();
        world.log.pending().forEach(s -> ids.add(s.batch.id()));
        ids.forEach(id -> steps.add(new GapStep(Gap.DECIDE, id)));
        if (world.a().log.behind()) {
            steps.add(new GapStep(Gap.DELIVER_A, null));
        }
        steps.add(new GapStep(Gap.TICK_A, null));
        // The removal is also asked of A while it is stopped, which the tick that finds it so refuses.
        if (!asked(path, Gap.REMOVE) && world.a().store.containsKey(removed)) {
            steps.add(new GapStep(Gap.REMOVE, null));
        }
        if (!asked(path, Gap.CROSS) && world.a().running().contains(crosser)) {
            steps.add(new GapStep(Gap.CROSS, null));
        }
        return steps;
    }

    private boolean asked(List<GapStep> path, Gap kind) {
        return path.stream().anyMatch(s -> s.kind == kind);
    }

    private String gapKey(World world, List<GapStep> path, boolean refusal) {
        return key(world, null, false) + world.a().askedRemovals + refusal + world.a().refusals.mayNotRun()
               + asked(path, Gap.REMOVE) + asked(path, Gap.CROSS);
    }

    /** Where the schedule stood when the late opening reached A: how far each thing asked of A had got. */
    private final Set<String> stoppedWith = new TreeSet<>();
    private       long        stoppedStates;

    private void gapEnd(World world, List<GapStep> path, boolean refusal) {
        var a = world.a();
        assertTrue(world.open(a), () -> "A is not open again after " + path);
        assertTrue(a.outbox.undecided().isEmpty()
                   && a.outbox.heldRemovals().isEmpty(), () -> a.outbox + " after " + path);
        a.store.keySet()
               .forEach(id -> assertEquals(RunRule.Verdict.RUN, a.verdict(id), () -> id + " after " + path));
        assertEquals(refusal ? 1 : 0, a.refusals.mayNotRun(), () -> "removals refused, after " + path);
        // What A asked for in the run that was closed counts if the log had it before the opening. Else it went with the
        // run, and so did the entities that A had made: it has no backups.
        boolean movedCounts = owner(a, moved) != null;
        assertEquals(movedCounts ? List.of(world.b()) : List.of(), world.runners(moved), () -> "moved, after " + path);
        boolean gone = owner(a, removed) == null;
        assertTrue(!gone || asked(path, Gap.REMOVE) && !refusal, () -> "removed by nobody, after " + path);
        assertEquals(gone ? List.of() : List.of(a), world.runners(removed), () -> "removed, after " + path);
        boolean crossed = owner(a, crosser) != null;
        assertTrue(!crossed || asked(path, Gap.CROSS), () -> "crossed by itself, after " + path);
        assertEquals(crossed ? List.of(world.c()) : List.of(), world.runners(crosser), () -> "crossed, after " + path);
        assertEquals(List.of(), world.runners(idle), () -> "idle, after " + path);
        outcomes.add((movedCounts ? "moved " : "") + (gone ? "removed " : "") + (crossed ? "crossed" : ""));
    }

    /** How many schedules continue from a state, and in how many of them A refused the removal. */
    private record Continuations(long schedules, long refused) {
    }

    private final Map<String, Continuations> closingMemo = new HashMap<>();

    /** @return the schedules that continue from the state, or null if the last step left the state as it was */
    private Continuations searchClosing(List<GapStep> path, String before, World reached,
                                        boolean refusedBefore) {
        assertTrue(path.size() < 60, () -> "a schedule does not end: " + path);
        // Whether the tick that was handed the removal found A's run not open. World.open says so from the log and A's
        // own submissions: it asks nothing of the maps, the outbox or the decision rule.
        boolean[] refusedByTheRule = { reached != null && refusedBefore };
        var world = goOn(reached, path, this::closing, (w, step) -> {
            if (step.kind == Gap.TICK_A && w.a().removing.contains(removed)) {
                refusedByTheRule[0] = !w.open(w.a());
            }
            take(w, step);
            if (step.kind == Gap.TICK_A) {
                assertEquals(refusedByTheRule[0] ? 1 : 0, w.a().refusals.mayNotRun(), "removals refused, after a tick");
            }
        });
        boolean refusal = refusedByTheRule[0];
        var key = gapKey(world, path, refusal);
        if (key.equals(before)) {
            return null;
        }
        var known = closingMemo.get(key);
        if (known != null) {
            return known;
        }
        if (!world.open(world.a())) {
            // World.check has said, as I6, that A runs nothing here. Record what was on its way.
            stoppedStates++;
            stoppedWith.add((asked(path, Gap.REMOVE) ? "removal " : "") + (asked(path, Gap.CROSS) ? "crossing " : "")
                            + (world.a().maps.ownership().owned(moved).isPresent() ? "move-applied" : "move-waiting"));
        }
        long schedules = 0;
        long refused = 0;
        boolean quiet = world.log.pending().isEmpty() && !world.a().log.behind();
        var next = gapSteps(world, path);
        for (var step : next) {
            var longer = new ArrayList<>(path);
            longer.add(step);
            var more = searchClosing(longer, key, step == next.getLast() ? world : world.copy(), refusal);
            if (step.kind == Gap.TICK_A && more == null && quiet) {
                // A has nothing left to do: the schedule may end here, or go on with something more asked of A.
                gapEnd(world, path, refusal);
                ends++;
                schedules++;
                refused += refusal ? 1 : 0;
            }
            if (more != null) {
                schedules += more.schedules;
                refused += more.refused;
            }
        }
        var continuations = new Continuations(schedules, refused);
        closingMemo.put(key, continuations);
        return continuations;
    }

    @Test
    void everyOrderOfALateOpeningAgainstAMoveARemovalAndACrossingStopsTheNodeUntilItsNewRunIsOpen() {
        closingMemo.clear();
        ends = 0;
        stoppedStates = 0;
        stoppedWith.clear();
        outcomes.clear();
        var all = searchClosing(List.of(), "", null, false);
        System.out.println("CLOSING states=" + closingMemo.size() + " schedules=" + all.schedules + " refused="
                           + all.refused + " ends=" + ends + " stopped=" + stoppedStates + " " + stoppedWith + " " + outcomes);
        assertTrue(all.refused > 0, "no schedule reached the refusal of a removal asked of a stopped node");
        assertTrue(ends > 0, "no schedule reached its end, where A runs again and what it was asked is done");
        assertEquals(Set.of("move-applied", "move-waiting", "removal move-applied", "removal move-waiting",
                            "crossing move-applied", "crossing move-waiting", "removal crossing move-applied",
                            "removal crossing move-waiting"), stoppedWith,
                     "A was stopped with each of the three asked for and not");
    }

    /**
     * The steps of the fourth search: one handover from A to B, whose state message arrives when the schedule says so,
     * and any number of times.
     */
    private enum Hand {
        DECIDE, DELIVER_A, DELIVER_B, MAIL, REMOVE, CRASH_A, CRASH_B
    }

    private record HandStep(Hand kind, BatchId batch, World.Mail letter) {
    }

    /** What a schedule of the fourth search may do besides the handover itself. */
    private record Trouble(boolean movedBefore, int crashesOfA, int crashesOfB, boolean removal) {
    }

    private World handover(Trouble trouble, boolean checking) {
        var world = World.open(checking);
        if (trouble.movedBefore) {
            entity = world.c().create(cell(3));
            world.c().cross(entity, BUBBLE_A);
            world.settle();
        } else {
            entity = world.a().create(cell(1));
        }
        world.holdMail = true;
        world.a().cross(entity, BUBBLE_B);
        world.a().tick();
        world.a().crossing.clear();
        return world;
    }

    private void take(World world, HandStep step) {
        switch (step.kind) {
            case DECIDE -> world.decide(world.log.pending()
                                                 .stream()
                                                 .filter(s -> s.batch.id().equals(step.batch))
                                                 .findFirst()
                                                 .orElseThrow());
            case DELIVER_A -> world.deliver(world.a());
            case DELIVER_B -> world.deliver(world.b());
            case MAIL -> world.hand(step.letter);
            case REMOVE -> world.a().remove(entity);
            case CRASH_A, CRASH_B -> {
                var node = step.kind == Hand.CRASH_A ? world.a() : world.b();
                node.crash();
                node.restart();
            }
        }
        world.a().tick();
        world.b().tick();
        regionsComeBack(world);
        world.check();
    }

    private static long count(List<HandStep> path, Hand kind) {
        return path.stream().filter(s -> s.kind == kind).count();
    }

    private List<HandStep> handSteps(World world, List<HandStep> path, Trouble trouble) {
        var steps = new ArrayList<HandStep>();
        var ids = new LinkedHashSet<BatchId>();
        world.log.pending().forEach(s -> ids.add(s.batch.id()));
        ids.forEach(id -> steps.add(new HandStep(Hand.DECIDE, id, null)));
        if (world.a().log.behind()) {
            steps.add(new HandStep(Hand.DELIVER_A, null, null));
        }
        if (world.b().log.behind()) {
            steps.add(new HandStep(Hand.DELIVER_B, null, null));
        }
        world.mail.forEach(letter -> steps.add(new HandStep(Hand.MAIL, null, letter)));
        if (trouble.removal && count(path, Hand.REMOVE) == 0 && world.a().running().contains(entity)) {
            steps.add(new HandStep(Hand.REMOVE, null, null));
        }
        if (count(path, Hand.CRASH_A) < trouble.crashesOfA) {
            steps.add(new HandStep(Hand.CRASH_A, null, null));
        }
        if (count(path, Hand.CRASH_B) < trouble.crashesOfB) {
            steps.add(new HandStep(Hand.CRASH_B, null, null));
        }
        return steps;
    }

    /** I2 and I3 at an end: the owner runs the entity, nobody waits, and nothing is kept for sending. */
    private void handEnd(World world, List<HandStep> path) {
        var a = world.a();
        assertEquals(a.maps, world.b().maps, "I5: A and B applied the same blocks");
        assertTrue(a.maps.ownership().waiting().isEmpty(), () -> "B waits for ever after " + path);
        var owner = owner(a, entity);
        var gone = owner == null;
        if (gone && !world.runners(entity).isEmpty()) {
            assertEquals(List.of(a), world.runners(entity), "it never moved");
            gone = false;
        } else {
            assertEquals(gone ? List.of() : List.of(world.node(owner)), world.runners(entity), () -> "after " + path);
        }
        // Only a removal, or the crash of a creator before the move is decided, takes it out of the world.
        assertTrue(!gone || count(path, Hand.REMOVE) > 0 || count(path, Hand.CRASH_A) > 0, () -> "lost after " + path);
        var troubled = path.stream().anyMatch(s -> s.kind.compareTo(Hand.REMOVE) >= 0);
        if (!troubled) {
            assertEquals(B, owner, () -> "nothing went wrong in " + path);
            assertTrue(releasedIn(world) == 0, () -> "released after " + path);
        }
        outcomes.add((gone ? "gone" : owner == null ? "never moved" : world.name(owner))
                     + (releasedIn(world) > 0 ? " released" : ""));
    }

    private static long releasedIn(World world) {
        return world.b().applied.stream()
                                .flatMap(r -> r.settled().stream())
                                .filter(ApplyResult.Settled::released)
                                .count();
    }

    /** @return how many schedules continue from the state, or -1 if the last step left the state as it was */
    private long searchHandover(Trouble trouble, List<HandStep> path, String before, World reached) {
        assertTrue(path.size() < 60, () -> "a schedule does not end: " + path);
        var world = goOn(reached, path, checking -> handover(trouble, checking), this::take);
        boolean restarts = count(path, Hand.CRASH_A) < trouble.crashesOfA
                           || count(path, Hand.CRASH_B) < trouble.crashesOfB;
        var key = key(world, null, restarts) + world.mail + world.a().askedRemovals + world.b().askedRemovals
                  + count(path, Hand.REMOVE) + count(path, Hand.CRASH_A) + count(path, Hand.CRASH_B);
        if (key.equals(before)) {
            return -1;
        }
        var known = memo.get(key);
        if (known != null) {
            return known;
        }
        long schedules = 0;
        boolean over = true;
        var next = handSteps(world, path, trouble);
        for (var step : next) {
            var longer = new ArrayList<>(path);
            longer.add(step);
            var more = searchHandover(trouble, longer, key, step == next.getLast() ? world : world.copy());
            if (more >= 0) {
                schedules += more;
                over &= step.kind.compareTo(Hand.REMOVE) >= 0;
            }
        }
        if (over) {
            // Nothing is left to decide, apply or receive: the schedule may end here, or go on through more trouble.
            handEnd(replay(path, checking -> handover(trouble, checking), this::take), path);
            ends++;
            schedules++;
        }
        memo.put(key, schedules);
        return schedules;
    }

    private Set<String> everyHandover(Trouble trouble) {
        memo.clear();
        outcomes.clear();
        ends = 0;
        var schedules = searchHandover(trouble, List.of(), "", null);
        System.out.println("HANDOVER " + trouble + " states=" + memo.size() + " schedules=" + schedules + " ends="
                           + ends + " " + outcomes);
        return Set.copyOf(outcomes);
    }

    /** The source stopped once and twice, the target once, and each once. */
    private void everyHandoverWithCrashes(boolean movedBefore, Set<String> sourceStopped) {
        assertEquals(Set.of("B"), everyHandover(new Trouble(movedBefore, 0, 0, false)));
        assertEquals(sourceStopped, everyHandover(new Trouble(movedBefore, 1, 0, false)));
        assertEquals(sourceStopped, everyHandover(new Trouble(movedBefore, 2, 0, false)));
        assertEquals(Set.of("B"), everyHandover(new Trouble(movedBefore, 0, 1, false)),
                     "the source still has the state");
        assertEquals(sourceStopped, everyHandover(new Trouble(movedBefore, 1, 1, false)));
    }

    @Test
    void everyOrderOfAHandoverAndItsStateMessageWithCrashesOfAnEntityThatNeverMoved() {
        everyHandoverWithCrashes(false, Set.of("B", "B released", "gone"));
    }

    @Test
    void everyOrderOfAHandoverAndItsStateMessageWithCrashesOfAnEntityThatMovedOnceBefore() {
        everyHandoverWithCrashes(true, Set.of("A", "B", "B released"));
    }

    /** With the source stopped, the word that the entity left is lost with it, and the owner goes on from the snapshot. */
    @Test
    void everyOrderOfAHandoverAndARemovalAskedAtTheSourceWithACrashOfEither() {
        for (boolean movedBefore : new boolean[] { false, true }) {
            assertEquals(Set.of("B", "gone"), everyHandover(new Trouble(movedBefore, 0, 0, true)));
            assertEquals(movedBefore ? Set.of("A", "B", "B released", "gone", "gone released")
                                     : Set.of("B", "B released", "gone", "gone released"),
                         everyHandover(new Trouble(movedBefore, 1, 0, true)));
            assertEquals(Set.of("B", "gone"), everyHandover(new Trouble(movedBefore, 0, 1, true)));
        }
    }

    @Test
    void everyOrderOfTwoBatchesAtOneVersionWithRepeatsAndACrashOfAnEntityThatNeverMoved() {
        assertEquals(new Count(30_605, 856_332_996L, 75), explore(false), "states, schedules, ends");
        assertEquals(Set.of("A", "B", "gone"), outcomes, "who has the entity at an end");
    }

    @Test
    void everyOrderOfTwoBatchesAtOneVersionWithRepeatsAndACrashOfAnEntityThatMovedOnceBefore() {
        assertEquals(new Count(32_824, 1_555_809_972L, 75), explore(true), "states, schedules, ends");
        assertEquals(Set.of("A", "B"), outcomes, "who has the entity at an end");
    }
}
