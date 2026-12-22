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
 * The demo page's entity motion (Luciferase-rfxk9): {@code predator-prey-grid-motion.js}, run under GraalJS
 * ({@link PageScript}) the way the page runs it: a stream of frames with tick numbers, and a render every 60th of a
 * second that reads the instance matrices and swim values it writes. Times are passed in, so nothing here reads a
 * clock.
 * <p>
 * A frame goes out every {@value #FRAME_MS} ms and carries two ticks, as the demo does at speed 2, so a tick is 25 ms
 * of wall time and the display runs four ticks behind.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridPageMotionTest {

    private static final double FRAME_MS  = 50;
    private static final double RENDER_MS = 1000.0 / 60;
    /** Simulation seconds one render covers: a render is two thirds of a tick and a tick is 0.05 s. */
    private static final double RENDER_SECONDS = 0.05 * RENDER_MS / 25;

    /*
     * play(options) feeds a motion instance and records every render:
     *   entities(k)      the entities of frame k
     *   frames           how many frames
     *   arrival(k)       when frame k arrives, ms (default 1000 + 50 k); must not decrease
     *   tick(k)          its tick (default 2 k); null for a server that sends none
     *   until            the last render time, ms (default the last arrival)
     * A render's row per entity of a type: {id, x, y, z, fx, fy, fz, ux, uy, uz, size, phase, amp, bend}; size 0 means
     * not visible, and then the direction columns are 0.
     */
    private static final String PLAY = """
        globalThis.render = (motion, type, now) => {
            const matrices = new Float32Array(16 * 64), swim = new Float32Array(3 * 64);
            const n = motion.write(type, now, matrices, swim, 1, 64);
            const rows = [];
            for (let i = 0; i < n; i++) {
                const m = matrices.subarray(16 * i, 16 * i + 16);
                const size = Math.hypot(m[8], m[9], m[10]);
                const unit = size > 0 ? 1 / size : 0;
                rows.push([m[12], m[13], m[14], m[8] * unit, m[9] * unit, m[10] * unit, m[4] * unit, m[5] * unit,
                           m[6] * unit, size, swim[3 * i], swim[3 * i + 1], swim[3 * i + 2],
                           m[0] * unit, m[1] * unit, m[2] * unit]);
            }
            return rows;
        };
        globalThis.play = (motion, options) => {
            const arrival = options.arrival ?? ((k) => 1000 + 50 * k);
            const tick = options.tick === undefined ? ((k) => 2 * k) : options.tick;
            const until = options.until ?? arrival(options.frames - 1);
            const renders = [];
            let next = 0;
            for (let r = 0; ; r++) {
                const now = 1000 + r * 1000 / 60;
                if (now > until + 1e-6) {
                    return renders;
                }
                while (next < options.frames && arrival(next) <= now + 1e-6) {
                    motion.frame(options.entities(next), arrival(next), tick === null ? undefined : tick(next));
                    next++;
                }
                const prey = render(motion, 'PREY', now), predator = render(motion, 'PREDATOR', now);
                renders.push({ now, head: motion.playhead(), prey, predator });
            }
        };
        globalThis.one = (position, type = 'PREY') => (k) => { const p = position(k);
            return [{ id: 'a', x: p[0], y: p[1], z: p[2], type }]; };
        """;

    private static final int X = 0, Y = 1, Z = 2, FX = 3, UX = 6, SIZE = 9, PHASE = 10, AMP = 11, BEND = 12, SIDE = 13;

    private PageScript page;
    private Value motion;

    @BeforeEach
    void open() {
        page = new PageScript();
        var module = page.module("predator-prey-grid-motion.js");
        page.eval(PLAY);
        motion = module.getMember("createEntityMotion").execute();
    }

    @AfterEach
    void close() {
        if (page != null) {
            page.close();
        }
    }

    /** One render: the timeline position and the prey and predator rows. */
    private record Render(double now, double head, double[][] prey, double[][] predator) {}

    private Render[] play(String options) {
        var out = page.eval("globalThis").getMember("play").execute(motion, page.eval("(" + options + ")"));
        var renders = new Render[(int) out.getArraySize()];
        for (int i = 0; i < renders.length; i++) {
            var r = out.getArrayElement(i);
            var head = r.getMember("head");
            renders[i] = new Render(r.getMember("now").asDouble(), head.isNull() ? Double.NaN : head.asDouble(),
                                    rows(r.getMember("prey")), rows(r.getMember("predator")));
        }
        return renders;
    }

    private static double[][] rows(Value out) {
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

    private static double angle(double[] a, double[] b, int at) {
        double dot = a[at] * b[at] + a[at + 1] * b[at + 1] + a[at + 2] * b[at + 2];
        return Math.acos(Math.max(-1, Math.min(1, dot)));
    }

    private static double step(double[] a, double[] b) {
        return Math.sqrt(Math.pow(b[X] - a[X], 2) + Math.pow(b[Y] - a[Y], 2) + Math.pow(b[Z] - a[Z], 2));
    }

    @Test
    void theDisplayRunsFourTicksBehindAndInterpolatesBetweenFrames() {
        // 1 unit a tick along +X.
        var renders = play("{ frames: 40, entities: one((k) => [2 * k, 5, 7]) }");
        for (var r : renders) {
            if (r.now() < 1500) {
                continue;
            }
            double expected = (r.now() - 1000) / 25 - 4;
            assertEquals(expected, r.head(), 0.05, "the timeline at " + r.now());
            assertEquals(r.head(), r.prey()[0][X], 1e-3, "x is where the entity was at that tick");
            assertEquals(5, r.prey()[0][Y], 1e-3);
            assertArrayEquals(new double[] { 1, 0, 0 },
                              new double[] { r.prey()[0][FX], r.prey()[0][FX + 1], r.prey()[0][FX + 2] }, 1e-5);
        }
    }

    @Test
    void jitteryArrivalsNeitherJumpNorGoBack() {
        // Up to 20 ms early or late, and one tick is one unit, so a render is 0.67 units.
        var renders = play("{ frames: 120, arrival: (k) => 1000 + 50 * k + ((k * 7919) % 41 - 20), "
                           + "entities: one((k) => [2 * k, 0, 0]) }");
        for (int i = 60; i < renders.length; i++) {
            double moved = renders[i].prey()[0][X] - renders[i - 1].prey()[0][X];
            assertTrue(moved > 0.4 && moved < 0.95, "a steady move at render " + i + ": " + moved);
        }
    }

    @Test
    void aVeryLateFrameHoldsAndTheBurstAfterItIsPlayedThrough() {
        // Frame 20 and the five after it arrive together, 300 ms late: the server stalled and caught up.
        var renders = play("{ frames: 60, arrival: (k) => k >= 20 && k < 26 ? 2300 : 1000 + 50 * k, "
                           + "entities: one((k) => [2 * k, 0, 0]) }");
        int held = 0;
        double largest = 0;
        for (int i = 30; i < renders.length; i++) {
            double moved = renders[i].prey()[0][X] - renders[i - 1].prey()[0][X];
            assertTrue(moved >= -1e-4, "never backwards at render " + i);
            largest = Math.max(largest, moved);
            if (moved < 1e-6) {
                held++;
            }
        }
        assertTrue(held > 6, "it holds at the newest frame while nothing arrives: " + held);
        assertTrue(largest <= 2 * 2.0 / 3 + 0.1, "no faster than twice the speed afterwards: " + largest);
        var last = renders[renders.length - 1];
        assertEquals((last.now() - 1000) / 25 - 4, last.head(), 1.0, "and it is back on its delay");
    }

    @Test
    void aLongPauseJumpsToTheNewFrame() {
        // The same 4 units a tick before and after; nothing arrives for ten seconds.
        var renders = play("{ frames: 30, arrival: (k) => k < 20 ? 1000 + 50 * k : 12000 + 50 * k, "
                           + "tick: (k) => k < 20 ? 2 * k : 2 * k + 440, "
                           + "entities: one((k) => [k < 20 ? k : 500 + k, 0, 0]) }");
        for (var r : renders) {
            double x = r.prey()[0][X];
            assertTrue(x < 20 || x >= 520, "no drawing on the way across the pause: " + x + " at " + r.now());
        }
        assertEquals(529, renders[renders.length - 1].prey()[0][X], 4);
    }

    @Test
    void theSameTickAgainReplacesTheFrameAndALowerTickStartsOver() {
        motion.getMember("frame").execute(page.eval("[{ id: 'a', x: 1, y: 0, z: 0, type: 'PREY' }]"), 0, 100);
        motion.getMember("frame").execute(page.eval("[{ id: 'a', x: 2, y: 0, z: 0, type: 'PREY' }]"), 7, 100);
        assertEquals(50, motion.getMember("intervalMs").execute().asDouble(), 1e-9, "a repeat is no interval");
        var render = page.eval("globalThis").getMember("render");
        assertEquals(2, rows(render.execute(motion, "PREY", 8))[0][X], 1e-5);
        // A server started again counts from the beginning: drawn at once where it is, not on the way back.
        motion.getMember("frame").execute(page.eval("[{ id: 'a', x: 300, y: 0, z: 0, type: 'PREY' }]"), 60, 2);
        var rows = rows(render.execute(motion, "PREY", 61));
        assertEquals(300, rows[0][X], 1e-4);
        assertTrue(motion.getMember("playhead").execute().asDouble() <= 2);
        // And it carries on from there at the usual rate.
        motion.getMember("frame").execute(page.eval("[{ id: 'a', x: 302, y: 0, z: 0, type: 'PREY' }]"), 110, 4);
        motion.getMember("frame").execute(page.eval("[{ id: 'a', x: 304, y: 0, z: 0, type: 'PREY' }]"), 160, 6);
        assertEquals(50, motion.getMember("intervalMs").execute().asDouble(), 1e-9);
        for (int now = 160; now <= 400; now += 16) {
            double x = rows(render.execute(motion, "PREY", now))[0][X];
            assertTrue(x >= 300 - 1e-3 && x <= 304 + 1e-3, "between the frames since the restart: " + x);
        }
    }

    @Test
    void aReversalTurnsNoFasterThanTheSpeciesAllows() {
        // Along +X, then straight back, at 20 units a second (1 unit a tick).
        var renders = play("{ frames: 80, entities: one((k) => [k < 30 ? 2 * k : 116 - 2 * k, 0, 0]) }");
        double bound = 3.0 * RENDER_SECONDS * 1.2;          // the prey's 3 rad/s, with room for a catching-up render
        double largest = 0;
        for (int i = 20; i < renders.length; i++) {
            double turned = angle(renders[i - 1].prey()[0], renders[i].prey()[0], FX);
            assertTrue(turned <= bound, "render " + i + " turned " + turned);
            largest = Math.max(largest, turned);
        }
        assertTrue(largest > 0.5 * bound, "it did turn: " + largest);
        assertEquals(-1, renders[renders.length - 1].prey()[0][FX], 1e-2, "and ends up facing back");
    }

    @Test
    void aSharkTurnsMoreSlowlyThanAFish() {
        var renders = play("{ frames: 60, entities: (k) => [ "
                           + "{ id: 'f', x: k < 30 ? 2 * k : 116 - 2 * k, y: 0, z: 0, type: 'PREY' }, "
                           + "{ id: 's', x: k < 30 ? 2 * k : 116 - 2 * k, y: 0, z: 0, type: 'PREDATOR' } ] }");
        double fish = 0, shark = 0;
        for (int i = 20; i < renders.length; i++) {
            fish = Math.max(fish, angle(renders[i - 1].prey()[0], renders[i].prey()[0], FX));
            shark = Math.max(shark, angle(renders[i - 1].predator()[0], renders[i].predator()[0], FX));
        }
        assertTrue(shark <= 2.0 * RENDER_SECONDS * 1.2, "shark " + shark);
        assertTrue(shark < 0.8 * fish, "shark " + shark + " fish " + fish);
    }

    @Test
    void aNearlyStillEntityKeepsItsHeading() {
        // 20 units a second along +Y... then it jiggles: 0.02 units a tick is 0.4 units a second.
        var renders = play("{ frames: 80, entities: one((k) => k < 30 ? [2 * k, 0, 0] "
                           + ": [58, 0, (k % 2) * 0.04]) }");
        var settled = renders[renders.length - 40].prey()[0];
        assertEquals(1, settled[FX], 1e-3);
        for (int i = renders.length - 40; i < renders.length; i++) {
            assertArrayEquals(new double[] { settled[FX], settled[FX + 1], settled[FX + 2] },
                              new double[] { renders[i].prey()[0][FX], renders[i].prey()[0][FX + 1],
                                             renders[i].prey()[0][FX + 2] }, 1e-6, "render " + i);
        }
    }

    @Test
    void swimmingUpAndOverTheTopDoesNotFlip() {
        // A loop in the vertical plane with a slight drift, at about 16 units a second: straight up, over, straight down.
        var renders = play("{ frames: 200, entities: one((k) => { const a = k * 0.05; "
                           + "return [0.01 * k, 32 * (1 - Math.cos(a)), 32 * Math.sin(a)]; }) }");
        double bound = (3.0 + 2.0) * RENDER_SECONDS * 1.2;   // turn and roll together
        double highest = 0, lowest = 0;
        for (int i = 20; i < renders.length; i++) {
            var row = renders[i].prey()[0];
            var before = renders[i - 1].prey()[0];
            assertTrue(angle(before, row, FX) <= bound, "heading at render " + i);
            assertTrue(angle(before, row, UX) <= bound, "up at render " + i + ": " + angle(before, row, UX));
            assertEquals(0, row[FX] * row[UX] + row[FX + 1] * row[UX + 1] + row[FX + 2] * row[UX + 2], 1e-5,
                         "up stays at right angles to the heading");
            highest = Math.max(highest, row[FX + 1]);
            lowest = Math.min(lowest, row[FX + 1]);
        }
        assertTrue(highest > 0.98 && lowest < -0.98, "it did swim straight up and straight down: " + highest + " " + lowest);
    }

    @Test
    void aTurnLeansAndCurvesIntoIt() {
        // A level circle, turning left (from +Z toward +X) at 0.5 rad a second.
        var renders = play("{ frames: 80, entities: one((k) => { const a = k * 0.05; "
                           + "return [40 * (1 - Math.cos(a)), 0, 40 * Math.sin(a)]; }) }");
        var row = renders[renders.length - 1].prey()[0];
        // The side column is up x heading, which is the entity's left: toward the inside of this turn.
        double leftX = row[FX + 2], leftZ = -row[FX];
        double lean = row[UX] * leftX + row[UX + 2] * leftZ;
        assertTrue(lean > 0.15 && lean < 0.6, "leans into the turn: " + lean);
        assertEquals(leftX, row[SIDE], 0.3, "the side column is the left");
        assertTrue(row[BEND] > 0.02, "the body curves into the turn: " + row[BEND]);
    }

    @Test
    void anEntityThatAppearsLaterShowsWhenTheDisplayReachesItAndGrows() {
        var renders = play("{ frames: 60, entities: (k) => { const out = [{ id: 'a', x: k, y: 0, z: 0, type: 'PREY' }]; "
                           + "if (k >= 20) out.push({ id: 'b', x: 90, y: k, z: 0, type: 'PREY' }); return out; } }");
        double last = 0;
        boolean seen = false;
        for (var r : renders) {
            if (r.prey().length < 2) {
                continue;
            }
            var b = r.prey()[1];
            if (r.head() < 40 - 0.01) {
                assertEquals(0, b[SIZE], "not there yet at tick " + r.head());
                continue;
            }
            if (b[SIZE] > 0) {
                if (!seen) {
                    assertTrue(b[SIZE] < 0.1, "it starts small: " + b[SIZE]);
                    assertEquals(20, b[Y], 1.0, "where it first was, not on the way from anywhere");
                    seen = true;
                }
                assertTrue(b[SIZE] >= last - 1e-6, "and only grows");
                last = b[SIZE];
            }
        }
        assertEquals(1, last, 1e-6, "to full size");
    }

    @Test
    void theTailBeatsFasterWithSpeedAndASharkSlowerAndStiffer() {
        var renders = play("{ frames: 80, entities: (k) => [ "
                           + "{ id: 'slow', x: 0.4 * k, y: 0, z: 0, type: 'PREY' }, "
                           + "{ id: 'fast', x: 2.4 * k, y: 9, z: 0, type: 'PREY' }, "
                           + "{ id: 'shark', x: 2.4 * k, y: 40, z: 0, type: 'PREDATOR' } ] }");
        double slow = 0, fast = 0, shark = 0;
        for (int i = renders.length - 60; i < renders.length; i++) {
            slow += advance(renders[i - 1].prey()[0], renders[i].prey()[0]);
            fast += advance(renders[i - 1].prey()[1], renders[i].prey()[1]);
            shark += advance(renders[i - 1].predator()[0], renders[i].predator()[0]);
        }
        var last = renders[renders.length - 1];
        assertTrue(fast > 1.8 * slow, "beats faster: " + fast + " against " + slow);
        assertTrue(shark < 0.6 * fast, "a shark beats slower: " + shark + " against " + fast);
        assertTrue(last.prey()[1][AMP] > 1.3 * last.prey()[0][AMP], "and wider when faster");
        assertTrue(last.predator()[0][AMP] < 0.8 * last.prey()[1][AMP], "a shark is stiffer");
    }

    /** How far the tail-beat phase went between two renders. */
    private static double advance(double[] before, double[] after) {
        double d = after[PHASE] - before[PHASE];
        return d < 0 ? d + 2 * Math.PI : d;
    }

    @Test
    void speedingUpGivesAShortBurst() {
        // 8 units a second, then 24 from frame 60 on.
        var renders = play("{ frames: 200, entities: one((k) => [k < 60 ? 0.8 * k : 48 + 2.4 * (k - 60), 0, 0]) }");
        double burst = 0, later = 0;
        for (int i = 1; i < renders.length; i++) {
            double beat = advance(renders[i - 1].prey()[0], renders[i].prey()[0]);
            double now = renders[i].now();
            if (now > 4000 && now < 5000) {
                burst = Math.max(burst, beat);
            } else if (now > 9000) {
                later = Math.max(later, beat);
            }
        }
        assertTrue(burst > 1.2 * later, "beats harder while accelerating: " + burst + " then " + later);
    }

    @Test
    void theTailKeepsBeatingWhileTheStreamIsSilent() {
        var renders = play("{ frames: 40, until: 4500, entities: one((k) => [2 * k, 0, 0]) }");
        var a = renders[renders.length - 2].prey()[0];
        var b = renders[renders.length - 1].prey()[0];
        assertEquals(0, step(a, b), 1e-6, "held at the newest position");
        assertEquals(78, b[X], 1e-3);
        assertTrue(advance(a, b) > 0.05, "still swimming");
    }

    @Test
    void framesWithoutATickArePlacedByTheirCount() {
        var renders = play("{ frames: 60, tick: null, entities: one((k) => [k, 0, 0]) }");
        for (int i = 60; i < renders.length; i++) {
            double moved = renders[i].prey()[0][X] - renders[i - 1].prey()[0][X];
            assertEquals(1.0 / 3, moved, 0.05, "render " + i);
        }
    }

    @Test
    void entitiesAreGroupedByTypeInFrameOrderAndGoneOnesAreForgotten() {
        var frame = motion.getMember("frame");
        var render = page.eval("globalThis").getMember("render");
        frame.execute(page.eval("[{ id: 'a', x: 1, y: 0, z: 0, type: 'PREY' }, { id: 'p', x: 7, y: 0, z: 0, "
                                + "type: 'PREDATOR' }, { id: 'b', x: 2, y: 0, z: 0, type: 'PREY' }]"), 0, 0);
        assertEquals(2, motion.getMember("count").execute("PREY").asInt());
        assertEquals(1, motion.getMember("count").execute("PREDATOR").asInt());
        assertEquals(0, motion.getMember("count").execute("OTHER").asInt());
        assertEquals(0, rows(render.execute(motion, "OTHER", 0)).length);
        var prey = rows(render.execute(motion, "PREY", 0));
        assertEquals(1, prey[0][X], 1e-6);
        assertEquals(2, prey[1][X], 1e-6, "the instance index is the place in the group");

        frame.execute(page.eval("[{ id: 'a', x: 1, y: 0, z: 0, type: 'PREY' }]"), 50, 2);
        assertEquals(1, rows(render.execute(motion, "PREY", 50)).length);
        assertEquals(0, rows(render.execute(motion, "PREDATOR", 50)).length);

        // b comes back somewhere else: it is new, not on its way from where it was.
        frame.execute(page.eval("[{ id: 'a', x: 1, y: 0, z: 0, type: 'PREY' }, { id: 'b', x: 90, y: 0, z: 0, "
                                + "type: 'PREY' }]"), 100, 4);
        assertEquals(0, rows(render.execute(motion, "PREY", 100))[1][SIZE], "not shown until the display gets there");
        for (int now = 116; now <= 600; now += 16) {
            var b = rows(render.execute(motion, "PREY", now))[1];
            if (b[SIZE] > 0) {
                assertEquals(90, b[X], 1e-4, "at " + now);
            }
        }
        assertTrue(rows(render.execute(motion, "PREY", 700))[1][SIZE] > 0);
    }

    @Test
    void anEntryThatCannotBeDrawnIsLeftOutAndCounted() {
        motion.getMember("frame").execute(page.eval("""
            [{ id: 'a', x: 1, y: 0, z: 0, type: 'PREY' }, { x: 1, y: 2, z: 3 }, { id: 'n', x: null, y: 2, z: 3 }, null,
             { id: 's', x: '1', y: 2, z: 3 }, { id: 'a', x: 50, y: 0, z: 0, type: 'PREY' }, { id: 'd', x: 4, y: 5, z: 6 }]
            """), 0, 0);
        assertEquals(1, motion.getMember("count").execute("PREY").asInt());
        assertEquals(1, motion.getMember("count").execute("DEFAULT").asInt(), "no type: drawn as DEFAULT");
        assertEquals(5, motion.getMember("skipped").execute().asInt());
        var render = page.eval("globalThis").getMember("render");
        assertEquals(1, rows(render.execute(motion, "PREY", 0))[0][X], 1e-6);
        // A frame that is not an array clears the display and throws nothing.
        motion.getMember("frame").execute(null, 50, 2);
        assertEquals(0, motion.getMember("count").execute("PREY").asInt());
    }
}
