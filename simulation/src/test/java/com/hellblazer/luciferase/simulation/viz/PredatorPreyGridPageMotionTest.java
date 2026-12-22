/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The demo page's motion between entity frames (Luciferase-rfxk9): {@code predator-prey-grid-motion.js}, run under
 * GraalJS ({@link PageScript}). Times are passed in, so nothing here reads a clock.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridPageMotionTest {

    private static final double EPS = 1e-9;

    private PageScript page;
    private Value motion;

    @BeforeEach
    void open() {
        page = new PageScript();
        var module = page.module("predator-prey-grid-motion.js");
        motion = module.getMember("createEntityMotion").execute();
        // drawn(type, now) -> [[index, x, y, z, dx, dy, dz], ...]
        page.eval("globalThis.drawn = (motion, type, now) => { const out = []; "
                  + "motion.draw(type, now, (...args) => out.push(args)); return out; }");
    }

    @AfterEach
    void close() {
        if (page != null) {
            page.close();
        }
    }

    private void frame(String entities, double now) {
        motion.getMember("frame").execute(page.eval("(" + entities + ")"), now);
    }

    private double[][] drawn(String type, double now) {
        var out = page.eval("drawn").execute(motion, type, now);
        var rows = new double[(int) out.getArraySize()][];
        for (int i = 0; i < rows.length; i++) {
            var row = out.getArrayElement(i);
            rows[i] = new double[(int) row.getArraySize()];
            for (int j = 0; j < rows[i].length; j++) {
                rows[i][j] = row.getArrayElement(j).asDouble();
            }
        }
        return rows;
    }

    private static String prey(String id, double x, double y, double z) {
        return "{\"id\":\"" + id + "\",\"x\":" + x + ",\"y\":" + y + ",\"z\":" + z + ",\"type\":\"PREY\"}";
    }

    private static void assertAt(double[] row, double x, double y, double z) {
        assertEquals(x, row[1], EPS, "x");
        assertEquals(y, row[2], EPS, "y");
        assertEquals(z, row[3], EPS, "z");
    }

    @Test
    void aNewEntityIsDrawnAtItsPositionFacingForward() {
        frame("[" + prey("a", 1, 2, 3) + "]", 1000);
        var rows = drawn("PREY", 1000);
        assertEquals(1, rows.length);
        assertEquals(0, rows[0][0]);
        assertAt(rows[0], 1, 2, 3);
        assertArrayEquals(new double[] { 0, 0, 1 }, new double[] { rows[0][4], rows[0][5], rows[0][6] }, EPS);
        assertAt(drawn("PREY", 9000)[0], 1, 2, 3);
    }

    @Test
    void anEntityMovesFromTheOldFrameToTheNewOverOneInterval() {
        frame("[" + prey("a", 0, 0, 0) + "]", 1000);
        frame("[" + prey("a", 10, 0, 0) + "]", 1050);   // a 50 ms gap, the assumed interval
        assertAt(drawn("PREY", 1050)[0], 0, 0, 0);
        assertAt(drawn("PREY", 1075)[0], 5, 0, 0);
        assertAt(drawn("PREY", 1100)[0], 10, 0, 0);
        assertAt(drawn("PREY", 5000)[0], 10, 0, 0);     // it never passes the newest frame
        assertFalse(motion.getMember("settled").execute(1075).asBoolean());
        assertTrue(motion.getMember("settled").execute(1100).asBoolean());
        // Facing the move.
        var row = drawn("PREY", 1075)[0];
        assertArrayEquals(new double[] { 1, 0, 0 }, new double[] { row[4], row[5], row[6] }, EPS);
    }

    @Test
    void aFrameThatArrivesEarlyStartsFromWhereTheEntityIsShown() {
        frame("[" + prey("a", 0, 0, 0) + "]", 1000);
        frame("[" + prey("a", 10, 0, 0) + "]", 1050);
        // Half way there when the next frame comes: no jump back to 10 and no jump on to 20.
        frame("[" + prey("a", 20, 0, 0) + "]", 1075);
        assertAt(drawn("PREY", 1075)[0], 5, 0, 0);
        double interval = motion.getMember("intervalMs").execute().asDouble();
        assertAt(drawn("PREY", 1075 + interval)[0], 20, 0, 0);
    }

    @Test
    void theIntervalFollowsTheMeasuredGapsWithinItsBounds() {
        frame("[" + prey("a", 0, 0, 0) + "]", 0);
        assertEquals(50, motion.getMember("intervalMs").execute().asDouble(), EPS);
        frame("[" + prey("a", 0, 0, 0) + "]", 100);     // 50 + 0.2 * (100 - 50)
        assertEquals(60, motion.getMember("intervalMs").execute().asDouble(), EPS);
        double now = 100;
        for (int i = 0; i < 200; i++) {
            now += 100;
            frame("[" + prey("a", 0, 0, 0) + "]", now);
        }
        assertEquals(100, motion.getMember("intervalMs").execute().asDouble(), 1e-6);
        for (int i = 0; i < 200; i++) {
            now += 1;
            frame("[" + prey("a", 0, 0, 0) + "]", now);
        }
        assertEquals(10, motion.getMember("intervalMs").execute().asDouble(), EPS, "the lower bound");
    }

    @Test
    void oneLongGapCountsAsFourIntervals() {
        frame("[" + prey("a", 0, 0, 0) + "]", 0);
        frame("[" + prey("a", 0, 0, 0) + "]", 1500);    // a stall under the pause threshold: 50 + 0.2 * (200 - 50)
        assertEquals(80, motion.getMember("intervalMs").execute().asDouble(), EPS);
    }

    @Test
    void aLongPauseJumpsToTheNewFrameAndLeavesTheIntervalAlone() {
        frame("[" + prey("a", 0, 0, 0) + "]", 0);
        frame("[" + prey("a", 10, 0, 0) + "]", 50);
        frame("[" + prey("a", 500, 0, 0) + "]", 10_000);   // the tab was in the background
        assertAt(drawn("PREY", 10_000)[0], 500, 0, 0);
        assertEquals(50, motion.getMember("intervalMs").execute().asDouble(), EPS);
    }

    @Test
    void aMoveTooShortToGiveAHeadingKeepsTheLastOne() {
        frame("[" + prey("a", 0, 0, 0) + "]", 0);
        frame("[" + prey("a", 0, 4, 0) + "]", 50);
        frame("[" + prey("a", 0, 4.001, 0) + "]", 100);
        var row = drawn("PREY", 100)[0];
        assertArrayEquals(new double[] { 0, 1, 0 }, new double[] { row[4], row[5], row[6] }, EPS);
    }

    @Test
    void entitiesAreGroupedByTypeInFrameOrderAndGoneOnesAreForgotten() {
        frame("[" + prey("a", 1, 0, 0) + ",{\"id\":\"p\",\"x\":7,\"y\":0,\"z\":0,\"type\":\"PREDATOR\"}," + prey("b", 2, 0, 0) + "]", 0);
        assertEquals(2, motion.getMember("count").execute("PREY").asInt());
        assertEquals(1, motion.getMember("count").execute("PREDATOR").asInt());
        assertEquals(0, motion.getMember("count").execute("OTHER").asInt());
        assertEquals(0, drawn("OTHER", 0).length);
        var preyRows = drawn("PREY", 0);
        assertEquals(1, preyRows[0][1], EPS);
        assertEquals(2, preyRows[1][1], EPS);
        assertEquals(1, preyRows[1][0], EPS, "the instance index is the place in the group");

        // b leaves; when it comes back it is new: drawn at its position, not on the way from where it was.
        frame("[" + prey("a", 1, 0, 0) + "]", 50);
        assertEquals(1, motion.getMember("count").execute("PREY").asInt());
        assertEquals(0, motion.getMember("count").execute("PREDATOR").asInt());
        frame("[" + prey("a", 1, 0, 0) + "," + prey("b", 90, 0, 0) + "]", 100);
        assertAt(drawn("PREY", 100)[1], 90, 0, 0);
    }

    @Test
    void anEntryThatCannotBeDrawnIsLeftOutAndCounted() {
        frame("[" + prey("a", 1, 0, 0) + ",{\"x\":1,\"y\":2,\"z\":3},{\"id\":\"n\",\"x\":null,\"y\":2,\"z\":3},null,"
              + "{\"id\":\"s\",\"x\":\"1\",\"y\":2,\"z\":3}," + prey("a", 50, 0, 0) + ",{\"id\":\"d\",\"x\":4,\"y\":5,\"z\":6}]", 0);
        assertEquals(1, motion.getMember("count").execute("PREY").asInt());
        assertEquals(1, motion.getMember("count").execute("DEFAULT").asInt(), "no type: drawn as DEFAULT");
        assertEquals(5, motion.getMember("skipped").execute().asInt());
        assertAt(drawn("PREY", 0)[0], 1, 0, 0);
        // A frame that is not an array clears the display and throws nothing.
        frame("null", 50);
        assertEquals(0, motion.getMember("count").execute("PREY").asInt());
    }
}
