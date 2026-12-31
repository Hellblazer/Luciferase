/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.direct;

import com.hellblazer.luciferase.simulation.consensus.direct.DirectNode.Rule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Many short worlds at random, with nodes that fail or are put out, whose regions go to several others.
 *
 * @author hal.hildebrand
 */
class DirectWorldTest {

    private static final int SEEDS = 400;

    /** Four nodes with two regions each and two keepers for each backup, so that two nodes may fail. */
    private static DirectWorld run(long seed, Set<Rule> leftOut) {
        return run(new DirectWorld(4, 2, 2, seed, leftOut), 2);
    }

    /** Six nodes with one keeper for each backup, of which up to four fail, also a node and its keeper. */
    private static DirectWorld runWithLosses(long seed, Set<Rule> leftOut) {
        return run(new DirectWorld(6, 1, 1, seed, leftOut, true), 4);
    }

    /** Five nodes, of which up to six fail one after the other, and those that failed come back with nothing. */
    private static DirectWorld runWithReturns(long seed, int keep, Set<Rule> leftOut) {
        return run(new DirectWorld(5, 2, keep, seed, leftOut), 6, 6);
    }

    private static DirectWorld run(DirectWorld world, int crashes) {
        return run(world, crashes, 0);
    }

    private static DirectWorld run(DirectWorld world, int crashes, int comeBacks) {
        world.populate(1);
        world.run(1_500, crashes, comeBacks);
        world.settle();
        world.checkSettled();
        return world;
    }

    @Test
    void nothingIsLostOrRunTwice() {
        int crossings = 0;
        int takeovers = 0;
        int cutOff = 0;
        int deadSent = 0;
        for (long seed = 0; seed < SEEDS; seed++) {
            try {
                var world = run(seed, Set.of());
                crossings += world.crossings;
                takeovers += world.takeovers;
                cutOff += world.cutOff;
                deadSent += world.deadSent;
            } catch (DirectWorld.Fault | IllegalStateException e) {
                throw new AssertionError("seed " + seed + ": " + e.getMessage(), e);
            }
        }
        assertTrue(crossings > 30 * SEEDS, "only " + crossings + " crossings");
        assertTrue(takeovers > SEEDS, "only " + takeovers + " takeovers");
        assertTrue(cutOff > SEEDS / 4, "only " + cutOff + " nodes put out that still act");
        assertTrue(deadSent > SEEDS / 20, "only " + deadSent + " deaths sent on");
    }

    /** A node and the keeper of its backup fail together. The regions that can do without theirs run. */
    @Test
    void whatNeverWentToAStoppedRegionIsNotLost() {
        int stops = 0;
        int excused = 0;
        for (long seed = 0; seed < SEEDS; seed++) {
            try {
                var world = runWithLosses(seed, Set.of());
                stops += world.stops;
                excused += world.excused;
            } catch (DirectWorld.Fault | IllegalStateException e) {
                throw new AssertionError("seed " + seed + ": " + e.getMessage(), e);
            }
        }
        assertTrue(stops > SEEDS / 4, "only " + stops + " regions stopped");
        assertTrue(excused > SEEDS / 20, "only " + excused + " regions ran again beside a stopped one");
    }

    /** No node fails here that has the last copy of a confirmed backup. */
    @Test
    void nothingIsLostOrRunTwiceWhenNodesComeBack() {
        int returns = 0;
        int withoutPutOut = 0;
        int refused = 0;
        for (long seed = 0; seed < SEEDS; seed++) {
            try {
                var world = runWithReturns(seed, 1 + (int) (seed % 2), Set.of());
                returns += world.returns;
                withoutPutOut += world.returnsWithoutPutOut;
                refused += world.refusedForAKeepersRun;
                assertEquals(0, world.stops, "seed " + seed);
            } catch (AssertionError | RuntimeException e) {
                throw new AssertionError("seed " + seed + ": " + e.getMessage(), e);
            }
        }
        assertTrue(returns > SEEDS, "only " + returns + " nodes came back");
        assertTrue(withoutPutOut > SEEDS / 20, "only " + withoutPutOut + " nodes came back that were not put out");
        assertTrue(refused > SEEDS / 20, "only " + refused + " confirmations were refused for the run of a keeper");
    }

    /** Here the last copy may be lost, and confirmations may come late, also from the earlier run of a node that is back. */
    @Test
    void whatNeverWentToAStoppedRegionIsNotLostWhenNodesComeBack() {
        int stops = 0;
        int besideStopped = 0;
        int refused = 0;
        for (long seed = 0; seed < SEEDS; seed++) {
            try {
                var world = run(new DirectWorld(5, 2, 1 + (int) (seed % 2), seed, Set.of(), true), 6, 6);
                stops += world.stops;
                besideStopped += world.returnsBesideStopped;
                refused += world.refusedForTheOwnersRun;
            } catch (DirectWorld.Fault | IllegalStateException e) {
                throw new AssertionError("seed " + seed + ": " + e.getMessage(), e);
            }
        }
        assertTrue(stops > SEEDS / 4, "only " + stops + " regions stopped");
        assertTrue(besideStopped > SEEDS / 20, "only " + besideStopped + " nodes came back beside a stopped region");
        assertTrue(refused > SEEDS / 20, "only " + refused + " confirmations came from an earlier run of their node");
    }

    /** The same worlds find a fault as soon as any one of the rules is left out. */
    @ParameterizedTest
    @EnumSource(Rule.class)
    void eachRuleIsNeeded(Rule rule) {
        for (long seed = 0; seed < 10 * SEEDS; seed++) {
            try {
                if (rule == Rule.EXCUSES_ONLY_THE_STOPPED_BEFORE_THE_BACKUP) {
                    runWithLosses(seed, Set.of(rule));
                } else if (rule == Rule.NAMES_THE_RUN_THAT_ANSWERED) {
                    runWithReturns(seed, 1, Set.of(rule));
                } else {
                    run(seed, Set.of(rule));
                }
            } catch (DirectWorld.Fault | IllegalStateException e) {
                return;
            }
        }
        fail("no fault without " + rule);
    }
}
