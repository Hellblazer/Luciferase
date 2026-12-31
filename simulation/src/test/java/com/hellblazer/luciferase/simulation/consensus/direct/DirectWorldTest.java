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

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Many short worlds at random, with nodes that fail, whose regions go to several others.
 *
 * @author hal.hildebrand
 */
class DirectWorldTest {

    private static final int SEEDS = 400;

    /** Four nodes with two regions each and two keepers for each backup, so that two nodes may fail. */
    private static DirectWorld run(long seed, Set<Rule> leftOut) {
        var world = new DirectWorld(4, 2, 2, seed, leftOut);
        world.populate(1);
        world.run(1_500, 2);
        world.settle();
        world.checkSettled();
        return world;
    }

    @Test
    void nothingIsLostOrRunTwice() {
        int crossings = 0;
        int takeovers = 0;
        for (long seed = 0; seed < SEEDS; seed++) {
            try {
                var world = run(seed, Set.of());
                crossings += world.crossings;
                takeovers += world.takeovers;
            } catch (DirectWorld.Fault | IllegalStateException e) {
                throw new AssertionError("seed " + seed + ": " + e.getMessage(), e);
            }
        }
        assertTrue(crossings > 30 * SEEDS, "only " + crossings + " crossings");
        assertTrue(takeovers > SEEDS, "only " + takeovers + " takeovers");
    }

    /** The same worlds find a fault as soon as any one of the rules is left out. */
    @ParameterizedTest
    @EnumSource(Rule.class)
    void eachRuleIsNeeded(Rule rule) {
        for (long seed = 0; seed < 10 * SEEDS; seed++) {
            try {
                run(seed, Set.of(rule));
            } catch (DirectWorld.Fault | IllegalStateException e) {
                return;
            }
        }
        fail("no fault without " + rule);
    }
}
