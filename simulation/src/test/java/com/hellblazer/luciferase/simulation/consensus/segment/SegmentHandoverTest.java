/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.segment;

import com.hellblazer.luciferase.simulation.consensus.segment.SegmentWorker.Broken;
import com.hellblazer.luciferase.simulation.consensus.segment.SegmentWorker.Times;
import com.hellblazer.luciferase.simulation.consensus.segment.SegmentWorld.Weather;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import static com.hellblazer.luciferase.simulation.consensus.segment.SegmentWorld.EDGE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Do {@link SegmentWorker}s hand entities to each other, take over from one another, and split, join and move segments
 * without an entity being run twice or lost? Everything runs in {@link SegmentWorld}, so a seed that fails fails again.
 * <p>
 * {@code -Dsegment.seeds} and {@code -Dsegment.stride=1} make the runs longer than the build has time for.
 *
 * @author hal.hildebrand
 */
@Timeout(300)
class SegmentHandoverTest {

    private static final Logger log    = LoggerFactory.getLogger(SegmentHandoverTest.class);
    private static final int    SEEDS  = Integer.getInteger("segment.seeds", 200);
    /** A fault is tried before each so many-th event. */
    private static final int    STRIDE = Integer.getInteger("segment.stride", 5);
    private static final long   SECOND = 1_000_000;

    private enum Fault {
        DIES, STANDS, IS_CUT_OFF, IS_DEAF
    }

    /** A run of the scenario, and how many events had happened before it began and when it ended. */
    private record Scenario(SegmentWorld world, int begun, int ended) {
    }

    @Test
    void noEntityIsRunTwiceOrLostWhateverHappens() {
        var wrong = LongStream.range(0, SEEDS).parallel().mapToObj(seed -> {
            var said = random(seed, Set.of());
            return said == null ? null : "seed " + seed + ": " + said;
        }).filter(Objects::nonNull).toList();
        assertEquals(List.of(), wrong.stream().limit(3).toList(), wrong.size() + " of " + SEEDS);
    }

    /** Each rule is needed: without it some of the same runs go wrong. */
    @ParameterizedTest
    @EnumSource(Broken.class)
    void withoutOneOfTheRulesSomethingGoesWrong(Broken broken) {
        var seed = LongStream.range(0, 4_000).parallel().filter(s -> random(s, Set.of(broken)) != null).findFirst();
        assertTrue(seed.isPresent(), "nothing went wrong with " + broken);
        assertNull(random(seed.getAsLong(), Set.of()), "and with the rule");
        log.info("{}: seed {}: {}", broken, seed.getAsLong(), random(seed.getAsLong(), Set.of(broken)).lines().findFirst().orElseThrow());
    }

    /**
     * The same few seconds with crossings, a split, a join and a move, again and again, and each time one of the workers
     * dies, stands still or is cut off before another event.
     */
    @ParameterizedTest
    @EnumSource(Fault.class)
    void aWorkerCanFailAtAnyStep(Fault fault) {
        var without = scenario(null, 0, 0, Set.of());
        assertNull(settles(without.world()));
        assertTrue(without.world().hops > 20, without.world().hops + " crossings");
        var events = without.ended() - without.begun();
        assertTrue(events > 500, events + " events");
        log.info("{} before each {}th of {} events, with {} crossings", fault, STRIDE, events, without.world().hops);
        var wrong = sweep(fault, without.begun(), events, Set.of());
        assertEquals(List.of(), wrong.stream().limit(3).toList(), wrong.size() + " of " + 5 * (events / STRIDE));
    }

    /** Only the rules on permissions keep an owner that stood, or is cut off, from running what others have taken over. */
    @ParameterizedTest
    @CsvSource({ "RUNS_WITHOUT_PERMISSION, STANDS", "TAKES_OVER_WITHOUT_WAITING, IS_CUT_OFF" })
    void theSameFaultsAreNoticedWithoutTheRulesOnPermissions(Broken broken, Fault fault) {
        var without = scenario(null, 0, 0, Set.of());
        assertFalse(sweep(fault, without.begun(), without.ended() - without.begun(), Set.of(broken)).isEmpty());
    }

    private static List<String> sweep(Fault fault, int begun, int events, Set<Broken> broken) {
        return IntStream.range(0, events / STRIDE).parallel().boxed().flatMap(
        i -> IntStream.rangeClosed(1, 5).mapToObj(worker -> {
            var before = begun + i * STRIDE + worker % STRIDE;
            var said = settles(scenario(fault, worker, before, broken).world());
            return said == null ? null : worker + " before event " + before + ": " + said;
        })).filter(Objects::nonNull).toList();
    }

    @Test
    void theBackupsTakeOverFromAnOwnerThatDies() {
        var world = calm(9, 3);
        var segment = world.truth.segments().getFirst();
        world.pauses.clear();
        world.mostStepsLost = 0;
        world.kill(segment.owner());
        assertNull(settles(world));
        assertTrue(segment.backups().contains(world.truth.get(segment.id()).owner()));
        var longest = Collections.max(world.pauses);
        log.info("taken over after {} ms at most, {} steps of an entity lost at most", longest / 1_000, world.mostStepsLost);
        // the silence and the permission run out one after the other, and the log decides
        assertTrue(longest < 3 * SECOND, longest + " microseconds");
        assertTrue(world.mostStepsLost <= SECOND / SegmentWorld.TICK + 3, world.mostStepsLost + " steps");
    }

    @Test
    void anOwnerThatLosesBothBackupsGetsOthers() {
        var world = calm(9, 3);
        var segment = world.truth.segments().getLast(); // its backups hold nothing of the others
        segment.backups().forEach(world::kill);
        assertNull(settles(world));
        assertEquals(segment.owner(), world.truth.get(segment.id()).owner());
    }

    /** Two of the three at once: the third can't know what the others did last. */
    @Test
    void aSegmentThatLosesItsOwnerAndABackupStandsAndIsNotRunTwice() {
        var world = calm(9, 3);
        var segment = world.truth.segments().getFirst();
        world.kill(segment.owner());
        world.kill(segment.backups().iterator().next());
        world.run(30 * SECOND);
        assertEquals(List.of(), world.violations);
        assertEquals(segment.epoch(), world.truth.get(segment.id()).epoch(), "somebody has taken it over");
        assertFalse(world.notRunFor(20 * SECOND).isEmpty());
    }

    @Test
    void entitiesCrossWhileTheLogStands() {
        var world = calm(5, 3);
        world.logStands(true);
        var before = world.hops;
        var decided = world.log.size();
        world.pauses.clear();
        world.run(20 * SECOND);
        assertEquals(List.of(), world.violations);
        assertEquals(decided, world.log.size());
        assertTrue(world.hops - before > 100, "only " + (world.hops - before) + " crossings");
        assertEquals(Set.of(), world.notRunFor(SECOND));
        // from the last step in one segment to the first in the next: at most until the receiver's tick after next
        assertTrue(world.pauses.stream().allMatch(p -> p <= 2 * SegmentWorld.TICK), "pauses " + world.pauses);
        assertNull(settles(world));
    }

    /** What a crossing costs, from the difference to the same world whose entities stand. */
    @Test
    void whatACrossingSends() {
        for (var workers : new int[] { 5, 20 }) {
            var seconds = 30;
            var still = new SegmentWorld(3, Weather.CALM, Times.DEFAULT, Set.of(), workers, workers, 400, 0);
            var moving = new SegmentWorld(3, Weather.CALM, Times.DEFAULT, Set.of(), workers, workers, 400, EDGE / 10);
            still.run(SECOND);
            moving.run(SECOND);
            var bytes = still.bytes - moving.bytes;
            var hops = moving.hops;
            still.run(seconds * SECOND);
            moving.run(seconds * SECOND);
            hops = moving.hops - hops;
            var each = (moving.bytes - still.bytes + bytes) / hops;
            log.info("{} workers, {} crossings a second: {} bytes for each, {} a second without them", workers,
                     hops / seconds, each, still.bytes / (seconds + 1));
            assertTrue(hops > 500);
            // its state goes to two backups, to the other owner, and to that one's two backups; the rest is small
            assertTrue(each > 5 * SegmentWorld.STATE && each < 9 * SegmentWorld.STATE, each + " bytes");
        }
    }

    private static SegmentWorld calm(int workers, int segments) {
        var world = new SegmentWorld(2, Weather.CALM, Times.DEFAULT, Set.of(), workers, segments, 20, EDGE / 3);
        world.run(SECOND);
        return world;
    }

    private static Scenario scenario(Fault fault, int worker, int before, Set<Broken> broken) {
        var world = new SegmentWorld(1, Weather.CALM, Times.DEFAULT, broken, 5, 3, 12, EDGE);
        world.run(SECOND);
        var begun = world.happened;
        world.before = () -> {
            if (fault != null && world.happened == before) {
                switch (fault) {
                    case DIES -> world.kill(worker);
                    case STANDS -> world.stand(worker, 3 * SECOND);
                    case IS_CUT_OFF -> world.cut(worker, true);
                    case IS_DEAF -> world.deafen(worker, true);
                }
            }
        };
        var founded = world.truth.segments();
        world.split(founded.get(0).id(), EDGE / 7);
        world.run(SECOND);
        world.join(founded.get(1).id(), founded.get(2).id());
        world.run(SECOND);
        var last = world.truth.covering(EDGE - 1);
        world.give(last.id(), world.living().stream().filter(w -> !last.holds(w)).findFirst().orElseThrow());
        world.run(SECOND);
        return new Scenario(world, begun, world.happened);
    }

    /** What goes wrong in one run with random faults, splits, joins and moves, or null. */
    static String random(long seed, Set<Broken> broken) {
        var world = new SegmentWorld(seed, Weather.ROUGH, Times.DEFAULT, broken, 6, 4, 24, EDGE / 6);
        try {
            world.run(SECOND); // an entity exists once its creation is saved
            for (int i = 0; i < 40 && world.violations.isEmpty(); i++) {
                world.run((long) (world.random.nextDouble() * SECOND));
                disturb(world);
            }
            return settles(world);
        } catch (IllegalStateException e) {
            return e.getMessage() + " at " + e.getStackTrace()[1] + ": " + world.describe();
        }
    }

    /** Ends all faults but the deaths, and says what is wrong after that, or null. */
    private static String settles(SegmentWorld world) {
        world.logStands(false);
        world.living().forEach(w -> heal(world, w));
        if (world.violations.isEmpty() && !world.runUntil(60 * SECOND, world::isQuiet)) {
            return "it does not settle: " + world.describe();
        }
        world.run(2 * SECOND);
        return world.violations.isEmpty() ? null : world.violations.getFirst();
    }

    private static void heal(SegmentWorld world, int worker) {
        world.cut(worker, false);
        world.deafen(worker, false);
    }

    private static void disturb(SegmentWorld world) {
        var random = world.random;
        var living = world.living();
        var one = living.get(random.nextInt(living.size()));
        var segments = world.truth.segments();
        var segment = segments.get(random.nextInt(segments.size()));
        switch (random.nextInt(11)) {
            case 0, 1 -> {
                if (world.canSpare(one)) {
                    world.kill(one);
                    world.start();
                }
            }
            case 2 -> world.stand(one, random.nextInt(4_000) * 1_000L);
            case 3 -> world.cut(one, true);
            case 4 -> living.forEach(w -> heal(world, w));
            case 5 -> world.logStands(random.nextInt(3) == 0);
            case 6, 7 -> world.split(segment.id(), segment.from() + (segment.to() - segment.from())
                                                                    * (0.2 + 0.6 * random.nextDouble()));
            case 8 -> {
                var next = world.truth.covering(segment.to());
                if (next != null) {
                    world.join(segment.id(), next.id());
                }
            }
            case 9 -> world.give(segment.id(), one);
            default -> world.deafen(one, true);
        }
    }
}
