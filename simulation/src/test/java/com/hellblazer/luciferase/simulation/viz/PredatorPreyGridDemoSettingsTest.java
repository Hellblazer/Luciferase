/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-024 step 6b (Luciferase-rfxk9.12): the demo's configuration from {@code ppgrid.*} system properties, so the world, the
 * counts and the thresholds can be chosen at start-up for a recording. A bad value is refused with a message that names the
 * property and the value; a misspelled {@code ppgrid.} name is refused too, because a run that quietly ignores
 * {@code -Dppgrid.wrold=1024} records the wrong world.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridDemoSettingsTest {

    private static PredatorPreyGridSimulation.Config configFrom(String... keyValues) {
        var map = new java.util.LinkedHashMap<String, String>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put(keyValues[i], keyValues[i + 1]);
        }
        return PredatorPreyGridDemo.configFrom(map);
    }

    private static int preyOf(PredatorPreyGridSimulation.Config c) {
        return c.groupCount() * c.preyPerGroup() + c.scatteredPrey();
    }

    @Test
    void noPropertiesGiveTheDefaults() {
        assertEquals(PredatorPreyGridSimulation.Config.defaults(), configFrom());
        assertEquals(PredatorPreyGridSimulation.Config.defaults(), PredatorPreyGridDemo.configFrom(Map.of("predatorprey.port", "7081")),
                     "a property outside the ppgrid. namespace is not looked at");
    }

    @Test
    void eachPropertySetsItsField() {
        var d = PredatorPreyGridSimulation.Config.defaults();
        assertEquals(1024f, configFrom("ppgrid.world", "1024").worldSize());
        assertEquals(d.worldSize(), configFrom("ppgrid.predators", "5").worldSize(), "another property leaves the world alone");
        assertEquals(5, configFrom("ppgrid.predators", "5").predators());
        assertEquals(99L, configFrom("ppgrid.seed", "99").seed());
        assertEquals(333, configFrom("ppgrid.split", "333").splitThreshold());
        assertEquals(11, configFrom("ppgrid.collapse", "11").collapseThreshold());
        assertEquals(7, configFrom("ppgrid.groups", "7").groupCount());
        assertEquals(0.08f, configFrom("ppgrid.spread", "0.08").groupSpread());
        assertEquals(30, configFrom("ppgrid.checkInterval", "30").topologyCheckInterval());
        assertEquals(40, configFrom("ppgrid.minAge", "40").minAgeTicks());
    }

    /** The prey count is the total of grouped and scattered prey, split by the share that is grouped. */
    @Test
    void thePreyCountIsTheTotalAndTheShareSaysHowManyAreGrouped() {
        var d = PredatorPreyGridSimulation.Config.defaults();
        var c = configFrom("ppgrid.prey", "2000");
        assertEquals(2000, preyOf(c));
        assertEquals(d.groupCount(), c.groupCount());
        // The default's own share of grouped prey is kept, to within one prey per group.
        double share = (double) (d.groupCount() * d.preyPerGroup()) / preyOf(d);
        assertEquals(share * 2000, c.groupCount() * c.preyPerGroup(), d.groupCount());

        var allGrouped = configFrom("ppgrid.prey", "100", "ppgrid.groups", "4", "ppgrid.groupShare", "1");
        assertEquals(4, allGrouped.groupCount());
        assertEquals(25, allGrouped.preyPerGroup());
        assertEquals(0, allGrouped.scatteredPrey());

        var noneGrouped = configFrom("ppgrid.prey", "100", "ppgrid.groups", "0");
        assertEquals(0, noneGrouped.preyPerGroup());
        assertEquals(100, noneGrouped.scatteredPrey());

        var noGroups = configFrom("ppgrid.prey", "100", "ppgrid.groups", "0");
        assertEquals(0, noGroups.groupCount());
        assertEquals(100, preyOf(noGroups), "with no groups every prey is scattered");

        var half = configFrom("ppgrid.prey", "101", "ppgrid.groups", "2", "ppgrid.groupShare", "0.5");
        assertEquals(101, preyOf(half), "the prey that do not divide into the groups are scattered, none are lost");
        assertEquals(25, half.preyPerGroup());
    }

    @Test
    void theDefaultsRoundTripThroughTheirOwnPropertyValues() {
        var d = PredatorPreyGridSimulation.Config.defaults();
        assertEquals(d, configFrom("ppgrid.prey", Integer.toString(preyOf(d)), "ppgrid.groups", Integer.toString(d.groupCount()),
                                   "ppgrid.predators", Integer.toString(d.predators()), "ppgrid.world", Integer.toString((int) d.worldSize())));
    }

    @Test
    void aBadValueIsRefusedWithThePropertyAndTheValueNamed() {
        String[][] bad = {
        { "ppgrid.world", "abc" }, { "ppgrid.world", "" }, { "ppgrid.world", "300" }, { "ppgrid.world", "0" },
        { "ppgrid.world", "-512" }, { "ppgrid.world", "NaN" },
        { "ppgrid.prey", "-1" }, { "ppgrid.prey", "1.5" }, { "ppgrid.prey", "lots" },
        { "ppgrid.predators", "-1" }, { "ppgrid.predators", "x" },
        { "ppgrid.groups", "-1" }, { "ppgrid.groups", "1000" }, { "ppgrid.groups", "two" },
        { "ppgrid.groupShare", "1.5" }, { "ppgrid.groupShare", "-0.1" }, { "ppgrid.groupShare", "NaN" }, { "ppgrid.groupShare", "most" },
        { "ppgrid.spread", "0" }, { "ppgrid.spread", "0.5" }, { "ppgrid.spread", "wide" }, { "ppgrid.spread", "NaN" },
        { "ppgrid.split", "0" }, { "ppgrid.split", "-5" }, { "ppgrid.split", "big" },
        { "ppgrid.collapse", "-1" }, { "ppgrid.collapse", "few" },
        { "ppgrid.seed", "1.5" }, { "ppgrid.seed", "s" },
        { "ppgrid.checkInterval", "0" }, { "ppgrid.checkInterval", "-1" },
        { "ppgrid.minAge", "-1" },
        };
        for (var kv : bad) {
            var e = assertThrows(IllegalArgumentException.class, () -> configFrom(kv[0], kv[1]),
                                 kv[0] + "=" + kv[1] + " must be refused");
            assertTrue(e.getMessage().startsWith(kv[0] + " must be "), "the message begins with the bad property " + kv[0] + ": " + e.getMessage());
            assertTrue(e.getMessage().endsWith(", got '" + kv[1] + "'"), "the message ends with the bad value '" + kv[1] + "': " + e.getMessage());
            for (var other : PredatorPreyGridDemo.PROPERTIES) {
                if (!other.equals(kv[0])) {
                    assertFalse(e.getMessage().contains(other + " ") || e.getMessage().contains(other + "="),
                                "the message is about " + kv[0] + " alone, not " + other + ": " + e.getMessage());
                }
            }
        }
    }

    /** Another property set alongside the bad one does not appear in the message about the bad one. */
    @Test
    void theMessageIsAboutTheBadPropertyEvenWhenOthersAreSet() {
        var e = assertThrows(IllegalArgumentException.class, () -> configFrom("ppgrid.seed", "5", "ppgrid.predators", "3", "ppgrid.world", "300"));
        assertEquals("ppgrid.world must be a power of two of 256 or more (below that a cell cannot split and keep R_max clear of its leaf), got '300'",
                     e.getMessage());
    }

    /** Below 256 no cell can split, so the start-up refuses it and names ppgrid.world; 256 is accepted. */
    @Test
    void aWorldTooSmallToSplitIsRefusedAtStartUp() {
        for (var world : new String[] { "128", "64", "2", "1" }) {
            var e = assertThrows(IllegalArgumentException.class, () -> configFrom("ppgrid.world", world), "world " + world);
            assertTrue(e.getMessage().startsWith("ppgrid.world must be ") && e.getMessage().endsWith("got '" + world + "'"), e.getMessage());
        }
        assertEquals(256f, configFrom("ppgrid.world", "256").worldSize());
    }

    @Test
    void groupShareWithNoGroupsIsRefusedAndBothPropertiesAreNamed() {
        var e = assertThrows(IllegalArgumentException.class, () -> configFrom("ppgrid.groups", "0", "ppgrid.groupShare", "0.5"));
        assertTrue(e.getMessage().startsWith("ppgrid.groupShare is set (to '0.5')") && e.getMessage().contains("ppgrid.groups is 0"), e.getMessage());
        assertEquals(0, configFrom("ppgrid.groups", "0").groupCount(), "no groups and no share is fine");
    }

    @Test
    void aPreyCountThatLeavesAGroupEmptyIsRefusedAndTheRemedyIsNamed() {
        // 5 prey at the default share of three quarters over 12 groups: 0 each.
        var e = assertThrows(IllegalArgumentException.class, () -> configFrom("ppgrid.prey", "5"));
        assertTrue(e.getMessage().contains("ppgrid.groups is 12") && e.getMessage().contains("ppgrid.prey 5")
                   && e.getMessage().contains("ppgrid.groupShare") && e.getMessage().contains("ppgrid.groups=0"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> configFrom("ppgrid.prey", "100", "ppgrid.groupShare", "0"));
        assertTrue(e.getMessage().contains("ppgrid.groupShare 0.0"), e.getMessage());
        assertEquals(1, configFrom("ppgrid.prey", "12", "ppgrid.groupShare", "1").preyPerGroup(), "one prey in each group is enough");
    }

    @Test
    void preyAndPredatorCountsAreBoundedAndTheBoundIsNamed() {
        var e = assertThrows(IllegalArgumentException.class, () -> configFrom("ppgrid.prey", "2147483647"));
        assertEquals("ppgrid.prey must be a count from 0 to " + PredatorPreyGridSimulation.Config.MAX_PREY + ", got '2147483647'", e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> configFrom("ppgrid.predators", "2147483647"));
        assertEquals("ppgrid.predators must be a count from 0 to " + PredatorPreyGridSimulation.Config.MAX_PREDATORS + ", got '2147483647'",
                     e.getMessage());
        assertEquals(PredatorPreyGridSimulation.Config.MAX_PREY,
                     preyOf(configFrom("ppgrid.prey", Integer.toString(PredatorPreyGridSimulation.Config.MAX_PREY))));
        assertThrows(IllegalArgumentException.class,
                     () -> configFrom("ppgrid.prey", Integer.toString(PredatorPreyGridSimulation.Config.MAX_PREY + 1)));
    }

    /** A pair of values that are each fine alone but together are not: the collapse threshold must be below the split threshold. */
    @Test
    void valuesThatAreWrongTogetherAreRefusedAndNameTheirProperties() {
        var d = PredatorPreyGridSimulation.Config.defaults();
        var e = assertThrows(IllegalArgumentException.class, () -> configFrom("ppgrid.split", "50", "ppgrid.collapse", "50"));
        assertEquals("ppgrid.collapse (50) must be below ppgrid.split (50)", e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> configFrom("ppgrid.collapse", Integer.toString(d.splitThreshold())));
        assertEquals("ppgrid.collapse (" + d.splitThreshold() + ") must be below ppgrid.split (" + d.splitThreshold() + ")", e.getMessage());
    }

    @Test
    void anUnknownPpgridPropertyIsRefusedAndNamed() {
        var e = assertThrows(IllegalArgumentException.class, () -> configFrom("ppgrid.wrold", "1024"));
        assertTrue(e.getMessage().contains("ppgrid.wrold"), e.getMessage());
        assertTrue(e.getMessage().contains("ppgrid.world"), "the message lists the known names: " + e.getMessage());
    }

    @Test
    void aLeadingOrTrailingSpaceInAValueIsAccepted() {
        assertEquals(1024f, configFrom("ppgrid.world", " 1024 ").worldSize());
    }
}
