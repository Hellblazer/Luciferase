/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongFunction;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Random courses over the node code ({@link DirectRandomWorld}). Contradictions, conflicts and entities that run twice end
 * a course at once. Each set asserts that it has put to work what it is there for, over all its seeds: the counts are
 * those of the same seeds, so each minimum is there to fail when a change to the world makes it stop happening, and is
 * about two thirds of what it was when written.
 * <ul>
 * <li>takeoversToSeveral: one takeover gives the regions of one node to two hosts</li>
 * <li>takenOverAgain: a region is taken over before it has arrived, so before its first backup at the new host</li>
 * <li>staleReports: a report of an earlier takeover arrives</li>
 * <li>behind: a handover arrives at a node that has not read of the sender's takeover</li>
 * <li>excused: a region starts without the report of a stopped one</li>
 * <li>splitReports: a report goes in parts</li>
 * </ul>
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class DirectRandomCoursesTest {

    private static final int SEEDS = 20;
    private static final int STEPS = 1_500;

    /** Runs each seed, and the further ones that a set names, and adds up what happened. */
    private static Map<String, Integer> run(LongFunction<DirectRandomWorld> course, long... further) {
        var sum = new LinkedHashMap<String, Integer>();
        for (long seed : LongStream.concat(LongStream.range(0, SEEDS), LongStream.of(further)).toArray()) {
            DirectRandomWorld world;
            try {
                world = course.apply(seed);
                world.settle();
                world.checkSettled();
            } catch (AssertionError | RuntimeException e) {
                throw new AssertionError("seed " + seed + ": " + e.getMessage(), e);
            }
            sum.merge("crossings", world.crossings, Integer::sum);
            sum.merge("takeovers", world.takeovers, Integer::sum);
            sum.merge("takeoversToSeveral", world.takeoversToSeveral, Integer::sum);
            sum.merge("takenOverAgain", world.takenOverAgain, Integer::sum);
            sum.merge("withoutBackup", world.withoutBackup, Integer::sum);
            sum.merge("ownRuns", world.ownRuns, Integer::sum);
            sum.merge("returns", world.returns, Integer::sum);
            sum.merge("stops", world.stops, Integer::sum);
            sum.merge("restarts", world.restarts, Integer::sum);
            sum.merge("excused", world.excused, Integer::sum);
            sum.merge("staleReports", world.staleReports, Integer::sum);
            sum.merge("behind", world.behind, Integer::sum);
            sum.merge("splitReports", world.splitReports, Integer::sum);
            sum.merge("started", world.started, Integer::sum);
        }
        return sum;
    }

    private static void atLeast(Map<String, Integer> sum, String what, int minimum) {
        assertTrue(sum.get(what) >= minimum, what + ": " + sum);
    }

    /** Four nodes with two regions each, two of which may fail, and others that are put out and still act. */
    @Test
    void nothingIsLostOrRunTwice() {
        // Few of these courses have a report that goes in parts: seeds 35 and 99 do, and are run too.
        var sum = run(seed -> {
            var world = new DirectRandomWorld(4, 2, seed, false, false);
            world.populate();
            world.run(STEPS, 2, 0);
            return world;
        }, 35, 99);
        atLeast(sum, "crossings", 700);
        atLeast(sum, "takeovers", 25);
        atLeast(sum, "takeoversToSeveral", 18);
        atLeast(sum, "takenOverAgain", 8);
        atLeast(sum, "staleReports", 10);
        atLeast(sum, "behind", 6);
        atLeast(sum, "splitReports", 20);
        atLeast(sum, "started", 50);
    }

    /** Five nodes, up to four of which fail, also all that have the last copy of a backup. */
    @Test
    void whatNeverWentToAStoppedRegionIsNotLost() {
        var sum = run(seed -> {
            var world = new DirectRandomWorld(6, 1, seed, true, false);
            world.populate();
            world.run(STEPS, 4, 0);
            return world;
        });
        atLeast(sum, "crossings", 350);
        atLeast(sum, "takeovers", 50);
        atLeast(sum, "takeoversToSeveral", 7);
        atLeast(sum, "takenOverAgain", 14);
        atLeast(sum, "stops", 4);
        atLeast(sum, "excused", 8);
        atLeast(sum, "staleReports", 24);
        atLeast(sum, "behind", 35);
        atLeast(sum, "splitReports", 28);
        atLeast(sum, "started", 45);
    }

    /** Nodes that fail or are put out come back with nothing, and may get what their earlier run had. */
    @Test
    void nothingIsLostOrRunTwiceWhenNodesComeBack() {
        var sum = run(seed -> {
            var world = new DirectRandomWorld(5, 2, seed, false, false);
            world.populate();
            world.run(STEPS, 6, 6);
            return world;
        });
        atLeast(sum, "crossings", 500);
        atLeast(sum, "returns", 75);
        atLeast(sum, "ownRuns", 8);
        atLeast(sum, "takenOverAgain", 60);
        atLeast(sum, "takeoversToSeveral", 50);
        atLeast(sum, "staleReports", 400);
        atLeast(sum, "behind", 80);
        atLeast(sum, "splitReports", 30);
        atLeast(sum, "started", 110);
    }

    /** The last copy may be lost, nodes come back, and an operator starts stopped regions again where it can. */
    @Test
    void whatNeverWentToAStoppedRegionIsNotLostWithRestarts() {
        var sum = run(seed -> {
            var world = new DirectRandomWorld(6, 1, seed, true, true);
            world.populate();
            world.run(STEPS, 4, 4);
            return world;
        });
        atLeast(sum, "stops", 28);
        atLeast(sum, "restarts", 10);
        atLeast(sum, "excused", 17);
        atLeast(sum, "returns", 50);
        atLeast(sum, "ownRuns", 6);
        atLeast(sum, "staleReports", 400);
        atLeast(sum, "behind", 160);
        atLeast(sum, "splitReports", 30);
        atLeast(sum, "started", 50);
    }

    /** Some nodes fail before the first backup of their regions is confirmed. */
    @Test
    void nothingIsLostOrRunTwiceFromTheStart() {
        var sum = run(seed -> {
            var world = new DirectRandomWorld(5, 2, seed, false, false);
            world.beginWithSomeBackups();
            world.run(STEPS, 3, 0);
            return world;
        });
        atLeast(sum, "crossings", 350);
        atLeast(sum, "withoutBackup", 22);
        atLeast(sum, "takenOverAgain", 14);
        atLeast(sum, "takeoversToSeveral", 30);
        atLeast(sum, "started", 60);
    }
}
