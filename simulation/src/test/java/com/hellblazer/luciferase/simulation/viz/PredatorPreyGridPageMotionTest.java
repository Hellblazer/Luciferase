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
     *   attach(k)        what frame k carries beside its entities (default nothing)
     *   hidden(now)      true when nothing renders at `now` (a hidden tab); frames still arrive
     *   hz               renders a second (60)
     *   size             the scale the bodies are drawn at (1: a prey is 6 units long)
     * A render's row per entity of a type: {id, x, y, z, fx, fy, fz, ux, uy, uz, size, phase, amp, bend}; size 0 means
     * not visible, and then the direction columns are 0.
     */
    private static final String PLAY = """
        globalThis.render = (motion, type, now, scale = 1) => {
            const matrices = new Float32Array(16 * 64), swim = new Float32Array(3 * 64);
            const n = motion.write(type, now, matrices, swim, scale, 64);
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
                const now = 1000 + r * 1000 / (options.hz ?? 60);
                if (now > until + 1e-6) {
                    return renders;
                }
                while (next < options.frames && arrival(next) <= now + 1e-6) {
                    motion.frame(options.entities(next), arrival(next), tick === null ? undefined : tick(next),
                                 options.attach?.(next));
                    next++;
                }
                if (options.hidden?.(now)) {
                    continue;
                }
                const prey = render(motion, 'PREY', now, options.size),
                      predator = render(motion, 'PREDATOR', now, options.size);
                const carried = motion.attached?.();
                renders.push({ now, head: motion.playhead(), prey, predator, interval: motion.intervalMs(),
                               silent: motion.silent?.(now) ?? false,
                               carried: carried ? [carried.from, carried.to, carried.a] : null });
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

    /**
     * One render: the timeline position, the prey and predator rows, the running frame interval, whether the stream
     * counts as silent, and {from, to, a} of what the frames carried (null when nothing is drawn or nothing was).
     */
    private record Render(double now, double head, double[][] prey, double[][] predator, double interval, boolean silent,
                          Value carried) {}

    private Render[] play(String options) {
        var out = page.eval("globalThis").getMember("play").execute(motion, page.eval("(" + options + ")"));
        var renders = new Render[(int) out.getArraySize()];
        for (int i = 0; i < renders.length; i++) {
            var r = out.getArrayElement(i);
            var head = r.getMember("head");
            renders[i] = new Render(r.getMember("now").asDouble(), head.isNull() ? Double.NaN : head.asDouble(),
                                    rows(r.getMember("prey")), rows(r.getMember("predator")),
                                    r.getMember("interval").asDouble(), r.getMember("silent").asBoolean(),
                                    r.getMember("carried"));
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
    void aPauseRightAfterAStartIsNotTakenForTheFrameInterval() {
        // Three frames, then seven seconds of nothing: too few to have measured the interval.
        var renders = play("{ frames: 60, arrival: (k) => k < 3 ? 1000 + 50 * k : 8000 + 50 * k, "
                           + "entities: one((k) => [2 * k, 0, 0]) }");
        double resumed = 8150;
        int checked = 0;
        for (var r : renders) {
            if (r.now() > resumed + 1000) {
                assertEquals(50, r.interval(), 10, "the interval at " + r.now());
                assertEquals((r.now() - 8000) / 25 - 4, r.head(), 2.0, "on its delay at " + r.now());
                assertEquals(r.head(), r.prey()[0][X], 0.1, "and the entity where it was then, at " + r.now());
                checked++;
            }
        }
        assertTrue(checked > 60, "renders checked: " + checked);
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
        double bound = 4.5 * RENDER_SECONDS * 1.2;          // the prey's 4.5 rad/s, with room for a catching-up render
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
        double bound = (4.5 + 2.0) * RENDER_SECONDS * 1.2;   // turn and roll together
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

    @Test
    void theTailFollowsSpeedInBodyLengthsOfTheBodyAsDrawn() {
        // The demo's prey at body size 0.35 is 6 * 10.24 * 0.35 = 21.5 units long. A frame is 0.1 s of simulation.
        double length = 6 * 3.584;
        double[][] seen = new double[2][];
        double[] paces = { 1.5, 4.5 };
        for (int p = 0; p < 2; p++) {
            motion = page.module("predator-prey-grid-motion.js").getMember("createEntityMotion").execute();
            seen[p] = steadySwim("{ frames: 80, size: 3.584, entities: one((k) => [" + 0.1 * paces[p] * length
                                 + " * k, 0, 0]) }");
        }
        assertEquals(2.0, seen[0][0], 0.1, "cruise beats a second");
        assertEquals(4.4, seen[1][0], 0.2, "burst beats a second");
        assertEquals(0.064, seen[0][1], 0.003, "cruise sweep");
        assertEquals(0.112, seen[1][1], 0.005, "burst sweep");

        // The same 32 units a second in a body three times as long is half a length a second: slower and narrower.
        motion = page.module("predator-prey-grid-motion.js").getMember("createEntityMotion").execute();
        double[] big = steadySwim("{ frames: 80, size: 10.752, entities: one((k) => [" + 0.15 * length + " * k, 0, 0]) }");
        assertEquals(1.2, big[0], 0.1, "beats a second of the big body");
    }

    /** {beats a wall second, sweep} of the first prey over the last second of a run at a steady speed. */
    private double[] steadySwim(String options) {
        var renders = play(options);
        double turned = 0;
        for (int i = renders.length - 60; i < renders.length; i++) {
            turned += advance(renders[i - 1].prey()[0], renders[i].prey()[0]);
        }
        return new double[] { turned / (2 * Math.PI), renders[renders.length - 1].prey()[0][AMP] };
    }

    @Test
    void theSwimKnowsTheBodiesAsLongAsTheyAre() {
        var bodies = page.module("predator-prey-grid-bodies.js").getMember("BODIES");
        var species = page.module("predator-prey-grid-motion.js").getMember("SPECIES");
        for (var type : new String[] { "PREY", "PREDATOR", "DEFAULT" }) {
            assertEquals(bodies.getMember(type).getMember("length").asDouble(),
                         species.getMember(type).getMember("length").asDouble(), type);
        }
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
    void theTailKeepsBeatingThroughAShortSilence() {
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
        // Gone ones leave the count at once, and the drawing once the display has reached the frame without them and
        // played on while they shrink.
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
        assertEquals(1, motion.getMember("count").execute("PREY").asInt());
        assertEquals(0, motion.getMember("count").execute("PREDATOR").asInt());
        assertEquals(2, rows(render.execute(motion, "PREY", 50)).length, "the display has not got there");
        assertEquals(1, rows(render.execute(motion, "PREDATOR", 50)).length);
        for (int now = 66; now <= 800; now += 16) {
            if (now % 48 == 2) {
                frame.execute(page.eval("[{ id: 'a', x: 1, y: 0, z: 0, type: 'PREY' }]"), now, now / 24);
            }
            render.execute(motion, "PREY", now);
        }
        assertEquals(1, rows(render.execute(motion, "PREY", 801)).length, "and now it has");
        assertEquals(0, rows(render.execute(motion, "PREDATOR", 801)).length);

        // b comes back somewhere else: it is new, not on its way from where it was.
        frame.execute(page.eval("[{ id: 'a', x: 1, y: 0, z: 0, type: 'PREY' }, { id: 'b', x: 90, y: 0, z: 0, "
                                + "type: 'PREY' }]"), 802, 36);
        assertEquals(0, rows(render.execute(motion, "PREY", 802))[1][SIZE], "not shown until the display gets there");
        for (int now = 816; now <= 1300; now += 16) {
            var b = rows(render.execute(motion, "PREY", now))[1];
            if (b[SIZE] > 0) {
                assertEquals(90, b[X], 1e-4, "at " + now);
            }
        }
        assertTrue(rows(render.execute(motion, "PREY", 1400))[1][SIZE] > 0);
    }

    /** A prey taken is whole until the display reaches the frame without it, and never goes further. */
    @Test
    void anEntityThatIsGoneIsDrawnWholeUntilTheDisplayReachesTheFrameWithoutIt() {
        // b swims 1 unit a tick up to frame 19 (tick 38); frame 20 (tick 40) is the first without it.
        var renders = play("{ frames: 60, entities: (k) => { const out = [{ id: 'a', x: k, y: 0, z: 0, type: 'PREY' }]; "
                           + "if (k < 20) out.push({ id: 'b', x: 90, y: 2 * k, z: 0, type: 'PREY' }); return out; } }");
        int drawnAfterItsFrameArrived = 0;
        for (var r : renders) {
            if (r.now() < 1500) {
                continue;
            }
            if (r.head() < 40 - 1e-6) {
                assertEquals(2, r.prey().length, "still drawn at tick " + r.head());
                var b = r.prey()[1];
                assertEquals(1, b[SIZE], 1e-6, "whole");
                assertEquals(Math.min(38, r.head()), b[Y], 1e-3, "where it was at that tick, and held at its last place");
                assertEquals(90, b[X], 1e-6);
                if (r.now() >= 1000 + 50 * 20) {
                    drawnAfterItsFrameArrived++;
                }
            } else {
                // 400 ms of playback, at 25 ms a tick.
                if (r.head() >= 56 + 1e-6) {
                    assertEquals(1, r.prey().length, "gone at tick " + r.head());
                }
                assertEquals(r.head() / 2, r.prey()[0][X], 1e-3, "and the other is where it should be");
            }
        }
        assertTrue(drawnAfterItsFrameArrived >= 3, "it outlived the frame that dropped it by the delay: "
                                                   + drawnAfterItsFrameArrived);
    }

    /**
     * The mirror of growing in: over 400 ms of the stream from the frame without it, and then no instance at all. At 33
     * ms a frame, the fastest the demo sends, that is more frames than an entity's history outlasts an unreached one.
     */
    @Test
    void anEntityThatIsGoneShrinksToNothingWhereItWasAndThenIsNotDrawn() {
        for (int interval : new int[] { 50, 33 }) {
            // Frame 100, tick 200, is the first without b, by when the frame interval has been measured. Two ticks a frame.
            motion = page.module("predator-prey-grid-motion.js").getMember("createEntityMotion").execute();
            var renders = play("{ frames: 150, arrival: (k) => 1000 + " + interval + " * k, "
                               + "entities: (k) => { const out = [{ id: 'a', x: k, y: 0, z: 0, type: 'PREY' }]; "
                               + "if (k < 100) out.push({ id: 'b', x: 90, y: 2 * k, z: 0, type: 'PREY' }); return out; } }");
            double ticks = 400 / (interval / 2.0);
            // At 33 ms a render falls unevenly between frames and the measured interval wanders a little.
            double slack = interval == 50 ? 1e-4 : 0.01;
            double last = 1;
            int shrinking = 0;
            boolean gone = false;
            for (var r : renders) {
                if (r.now() < 1500 || r.head() < 200) {
                    continue;
                }
                var at = "at tick " + r.head() + ", " + interval + " ms a frame";
                double part = (r.head() - 200) / ticks;
                if (r.prey().length == 1) {
                    assertTrue(part >= 1 - slack, "there until it has shrunk, not only " + at);
                    gone = true;
                    continue;
                }
                assertFalse(gone, "and does not come back, " + at);
                var b = r.prey()[1];
                double left = 1 - part;
                assertEquals(left * left * (3 - 2 * left), b[SIZE], slack, at);
                assertTrue(b[SIZE] <= last + 1e-9, "it only shrinks, " + at);
                assertEquals(90, b[X], 1e-6, "where it was");
                assertEquals(198, b[Y], 1e-3, "at its last place");
                last = b[SIZE];
                shrinking++;
            }
            assertTrue(gone, "it goes, " + interval + " ms a frame");
            assertTrue(shrinking >= 20, "renders while it shrinks: " + shrinking);
            assertTrue(last < 0.05, "to nothing: " + last);
        }
    }

    /** The shrinking is part of the playback: while the display holds, for want of frames, so does it. */
    @Test
    void shrinkingHoldsWhileThePlaybackHolds() {
        // Frames stop at 2150, four frames after the first without b: the playhead gets to the last of them and stays.
        var renders = play("{ frames: 24, until: 3000, entities: (k) => { "
                           + "const out = [{ id: 'a', x: k, y: 0, z: 0, type: 'PREY' }]; "
                           + "if (k < 20) out.push({ id: 'b', x: 90, y: 0, z: 0, type: 'PREY' }); return out; } }");
        var held = renders[renders.length - 1];
        assertEquals(46, held.head(), 1e-6, "the newest frame's tick");
        assertEquals(2, held.prey().length);
        double left = 1 - 6 / 16.0;
        assertEquals(left * left * (3 - 2 * left), held.prey()[1][SIZE], 1e-4, "6 of its 16 ticks through");
    }

    @Test
    void whatIsGoneWhenTheTimelineStartsAgainGoesAtOnce() {
        var frame = motion.getMember("frame");
        var render = page.eval("globalThis").getMember("render");
        frame.execute(page.eval("[{ id: 'a', x: 1, y: 0, z: 0, type: 'PREY' }, { id: 'b', x: 2, y: 0, z: 0, type: 'PREY' }]"),
                      0, 100);
        assertEquals(2, rows(render.execute(motion, "PREY", 0)).length);
        // A server started again counts from the beginning.
        frame.execute(page.eval("[{ id: 'a', x: 1, y: 0, z: 0, type: 'PREY' }]"), 50, 2);
        assertEquals(1, rows(render.execute(motion, "PREY", 50)).length);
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

    @Test
    void aStallAndTheBurstAfterItLeaveNoStutter() {
        // A frame every 50 ms, then the page is blocked for `stall` ms and the frames that queued up arrive 1 ms apart,
        // every fourth one 8 ms after its neighbour (a render got in between). One unit a tick.
        for (int stall : new int[] { 1900, 3000, 10000, 30000 }) {
            motion = page.module("predator-prey-grid-motion.js").getMember("createEntityMotion").execute();
            var arrival = "(k) => { if (k < 40) return 1000 + 50 * k; let t = 1000 + 50 * 39 + " + stall + "; "
                          + "for (let i = 40; i < k; i++) t += i % 4 === 0 ? 8 : 1; return Math.max(1000 + 50 * k, t); }";
            var renders = play("{ frames: " + (140 + stall / 50) + ", arrival: " + arrival
                               + ", entities: one((k) => [2 * k, 0, 0]) }");
            double caughtUp = 1000 + 50 * 39 + stall + stall / 50 * 3 + 500;
            int steady = 0;
            for (int i = 1; i < renders.length; i++) {
                assertTrue(renders[i].interval() > 45 && renders[i].interval() < 55,
                           stall + " ms stall: the frame interval at " + renders[i].now() + " is " + renders[i].interval());
                if (renders[i].now() > caughtUp) {
                    double moved = renders[i].prey()[0][X] - renders[i - 1].prey()[0][X];
                    assertEquals(2.0 / 3, moved, 0.15, stall + " ms stall: the step at " + renders[i].now());
                    steady++;
                }
            }
            assertTrue(steady > 100, "steady renders after a " + stall + " ms stall: " + steady);
        }
    }

    @Test
    void framesThatComeInBatchesKeepTheIntervalAndTheSteps() {
        // A frame goes out every 50 ms and they arrive in twos, 2 ms apart; in threes; or held to a 102.4 ms Wi-Fi tick.
        var batches = new java.util.LinkedHashMap<String, String>();
        batches.put("pairs", "(k) => k % 2 ? 1000 + 50 * k : 1048 + 50 * k");
        batches.put("triples", "(k) => 1000 + 50 * (k - k % 3 + 2) + 2 * (k % 3)");
        batches.put("102.4 ms", "(() => { let prev = 0; const a = []; for (let k = 0; k < 400; k++) { "
                                + "let t = Math.ceil((1000 + 50 * k) / 102.4) * 102.4; if (t <= prev) t = prev + 1; "
                                + "a.push(prev = t); } return (k) => a[k]; })()");
        for (var batch : batches.entrySet()) {
            motion = page.module("predator-prey-grid-motion.js").getMember("createEntityMotion").execute();
            var renders = play("{ frames: 400, arrival: " + batch.getValue() + ", entities: one((k) => [2 * k, 0, 0]) }");
            double nominal = 2 * RENDER_MS / FRAME_MS;
            int measured = 0;
            for (int i = 1; i < renders.length; i++) {
                if (renders[i].now() < 7000) {
                    continue;
                }
                assertEquals(FRAME_MS, renders[i].interval(), 2, batch.getKey() + ": interval at " + renders[i].now());
                double moved = renders[i].prey()[0][X] - renders[i - 1].prey()[0][X];
                assertTrue(moved > 0.8 * nominal && moved < 1.2 * nominal,
                           batch.getKey() + ": step at " + renders[i].now() + " is " + moved / nominal + " of normal");
                measured++;
            }
            assertTrue(measured > 500, batch.getKey() + ": renders measured " + measured);
        }
    }

    @Test
    void jitteryArrivalsLeaveTheDrawnSpeedNearTheTrueOne() {
        // Arrivals up to 40 or 60 ms early or late, never out of order. The ranges are those of the page before the
        // clock was recovered (9c2d3a38), which averaged over very many frames.
        double[][] cases = { { 40, 0.80, 1.12 }, { 60, 0.78, 1.23 } };
        for (var bound : cases) {
            for (int seed = 1; seed <= 4; seed++) {
                motion = page.module("predator-prey-grid-motion.js").getMember("createEntityMotion").execute();
                var arrival = "(() => { let s = " + seed + ", prev = 0; const a = []; for (let k = 0; k < 500; k++) { "
                              + "s = (Math.imul(s, 1664525) + 1013904223) >>> 0; "
                              + "prev = Math.max(prev, 1000 + 50 * k + " + bound[0] + " * (s / 2147483648 - 1)); "
                              + "a.push(prev); } return (k) => a[k]; })()";
                var renders = play("{ frames: 500, arrival: " + arrival + ", entities: one((k) => [2 * k, 0, 0]) }");
                double nominal = RENDER_MS / 25, slowest = 1, fastest = 1;
                for (int i = 1; i < renders.length; i++) {
                    if (renders[i].now() < 7000) {
                        continue;
                    }
                    double speed = (renders[i].head() - renders[i - 1].head()) / nominal;
                    slowest = Math.min(slowest, speed);
                    fastest = Math.max(fastest, speed);
                }
                assertTrue(slowest >= bound[1] && fastest <= bound[2],
                           "+-" + bound[0] + " ms, seed " + seed + ": drawn speed " + slowest + " to " + fastest);
            }
        }
    }

    @Test
    void aQueueThatDrainsSlowlyIsCaughtUpEvenly() {
        // The page is busy for `stall` ms, then works off what queued up 22 to 24 ms a frame while more arrive.
        for (int stall : new int[] { 300, 1900 }) {
            motion = page.module("predator-prey-grid-motion.js").getMember("createEntityMotion").execute();
            var arrival = "(() => { const a = []; for (let k = 0; k < 300; k++) a.push(1000 + 50 * k); "
                          + "let t = a[99] + " + stall + "; "
                          + "for (let k = 100; k < 300 && t > a[k]; k++) { a[k] = t; t += 22 + k % 3; } "
                          + "return (k) => a[k]; })()";
            var renders = play("{ frames: 300, arrival: " + arrival + ", entities: one((k) => [2 * k, 0, 0]) }");
            double nominal = RENDER_MS / 25, resumed = 1000 + 50 * 99 + stall, before = Double.NaN;
            int caughtUp = 0;
            for (int i = 1; i < renders.length; i++) {
                // The first renders of a drain have only a frame or two to run on.
                if (renders[i].now() < resumed + 100) {
                    continue;
                }
                double speed = (renders[i].head() - renders[i - 1].head()) / nominal;
                var at = stall + " ms stall, at " + renders[i].now() + ": ";
                assertEquals(FRAME_MS, renders[i].interval(), 2, at + "interval");
                assertTrue(speed > 0.95 && speed < 2.05, at + "speed " + speed);
                if (!Double.isNaN(before)) {
                    assertEquals(before, speed, 0.2, at + "speed changed from " + before);
                }
                before = speed;
                caughtUp++;
            }
            assertTrue(caughtUp > 100, stall + " ms stall: renders " + caughtUp);
            assertEquals(1, before, 0.05, stall + " ms stall: back at the stream's own speed");
        }
    }

    @Test
    void aSustainedChangeOfTheFrameIntervalIsTakenUp() {
        // The server falls behind: the same two ticks a frame, but 100 ms apart from frame 40 on.
        var renders = play("{ frames: 80, arrival: (k) => k < 40 ? 1000 + 50 * k : 3000 + 100 * (k - 40), "
                           + "entities: one((k) => [2 * k, 0, 0]) }");
        assertEquals(100, renders[renders.length - 1].interval(), 3);
        for (int i = renders.length - 60; i < renders.length; i++) {
            double moved = renders[i].prey()[0][X] - renders[i - 1].prey()[0][X];
            assertEquals(1.0 / 3, moved, 0.1, "half the speed, steadily, at " + renders[i].now());
        }
    }

    /** The newest tick that has arrived by {@code now}, for frames {@code gap} ms apart from frame {@code from} on. */
    private static double newestTick(double now, int from, double gap) {
        double switched = 1000 + 50 * (from - 1);
        return now <= switched ? 2 * Math.floor((now - 1000) / 50) : 2 * (from - 1 + Math.floor((now - switched) / gap));
    }

    @Test
    void aStreamFasterThanTheQueuedSpacingIsTakenUpAndNotPlayedSlow() {
        // Frames closer than 25 ms read as queued behind a busy page; a stream that goes on like that is the stream.
        // The pace changes at frame 40, or is like that from the first frame.
        for (int gap : new int[] { 16, 20, 24 }) {
            for (int from : new int[] { 1, 40 }) {
                motion = page.module("predator-prey-grid-motion.js").getMember("createEntityMotion").execute();
                double switched = 1000 + 50 * (from - 1);
                var renders = play("{ frames: " + (from + 8000 / gap) + ", arrival: (k) => k < " + from
                                   + " ? 1000 + 50 * k : " + switched + " + " + gap + " * (k - " + (from - 1) + "), "
                                   + "entities: one((k) => [2 * k, 0, 0]) }");
                var what = gap + " ms a frame from frame " + from + ", at ";
                double nominal = 2 * RENDER_MS / gap;
                int measured = 0;
                for (int i = 1; i < renders.length; i++) {
                    var r = renders[i];
                    if (r.now() < switched + 2000) {
                        continue;
                    }
                    assertEquals(gap, r.interval(), 0.1 * gap, what + r.now() + ": interval");
                    double behind = newestTick(r.now(), from, gap) - r.head();
                    assertTrue(behind < 10, what + r.now() + ": " + behind + " ticks behind the newest frame");
                    double moved = r.prey()[0][X] - renders[i - 1].prey()[0][X];
                    assertEquals(nominal, moved, 0.3 * nominal, what + r.now() + ": step");
                    measured++;
                }
                assertTrue(measured > 200, what + "renders measured: " + measured);
            }
        }
    }

    @Test
    void aQueueThatDrainsNearTheStreamsOwnPaceIsNotTakenForAFasterStream() {
        // The page is blocked, then works off what queued up 26 to 40 ms a frame while more arrive 50 ms apart. A block of
        // 10 s is long enough to be read as a pause (the display jumps); one of 1.9 s is not.
        for (int stall : new int[] { 1900, 10000 }) {
            for (int perFrame : new int[] { 26, 30, 35, 40 }) {
                motion = page.module("predator-prey-grid-motion.js").getMember("createEntityMotion").execute();
                int frames = 1400;
                var arrival = "(() => { const a = []; for (let k = 0; k < " + frames + "; k++) a.push(1000 + 50 * k); "
                              + "let t = a[99] + " + stall + "; "
                              + "for (let k = 100; k < " + frames + " && t > a[k]; k++) { a[k] = t; t += " + perFrame
                              + " + k % 3 - 1; } return (k) => a[k]; })()";
                var renders = play("{ frames: " + frames + ", arrival: " + arrival
                                   + ", entities: one((k) => [2 * k, 0, 0]) }");
                double nominal = RENDER_MS / 25, resumed = 1000 + 50 * 99 + stall;
                int checked = 0;
                for (int i = 1; i < renders.length; i++) {
                    var r = renders[i];
                    if (r.now() < resumed + 300) {
                        continue;
                    }
                    var what = stall + " ms block, " + perFrame + " ms a frame, at " + r.now() + ": ";
                    assertEquals(FRAME_MS, r.interval(), 2, what + "interval");
                    double speed = (r.head() - renders[i - 1].head()) / nominal;
                    assertTrue(speed > 0.8 && speed < 2.05, what + "speed " + speed);
                    checked++;
                }
                assertTrue(checked > 100, stall + " ms block, " + perFrame + " ms a frame: renders " + checked);
                var last = renders[renders.length - 1];
                assertEquals((last.now() - 1000) / 25 - 4, last.head(), 2.0,
                             stall + " ms block, " + perFrame + " ms a frame: back on the delay");
            }
        }
    }

    /** 100 frames 50 ms apart, then {@code first} (JS statements that push arrivals and move {@code t}). */
    private static String after(String first) {
        return "const a = []; for (let k = 0; k < 100; k++) a.push(1000 + 50 * k); let t = a[99]; " + first;
    }

    @Test
    void aJitteredStreamAfterAPauseIsPlayedEvenly() {
        // A pause opens a backlog window. These gaps average 50 ms and never give two of the stream's own in a row, so
        // the mean of the last few is what closes it.
        for (var pattern : new String[] { "[30, 70]", "[30, 30, 90]" }) {
            for (int pause : new int[] { 1900, 5000 }) {
                motion = page.module("predator-prey-grid-motion.js").getMember("createEntityMotion").execute();
                var arrival = "(() => { " + after("const p = " + pattern + "; t += " + pause + "; "
                              + "for (let k = 100; k < 400; k++) { a.push(t); t += p[(k - 100) % p.length]; }")
                              + " return (k) => a[k]; })()";
                assertEvenAfter(play("{ frames: 400, arrival: " + arrival + ", entities: one((k) => [2 * k, 0, 0]) }"),
                                1000 + 50 * 99 + pause + 1500, 0.95, 1.05, pattern + " after " + pause);
            }
        }
    }

    @Test
    void aStreamThatStaysFasterAfterAPauseIsPlayedEvenlyAtItsRate() {
        // 40 ms a frame after a 5 s pause: the backlog window runs its 30 s, and the display moves at 50/40 throughout.
        var arrival = "(() => { " + after("t += 5000; for (let k = 100; k < 700; k++) { a.push(t); t += 40; }")
                      + " return (k) => a[k]; })()";
        assertEvenAfter(play("{ frames: 700, arrival: " + arrival + ", entities: one((k) => [2 * k, 0, 0]) }"),
                        1000 + 50 * 99 + 5000 + 1500, 1.22, 1.28, "40 ms");
    }

    @Test
    void theBacklogWindowAfterALongPauseEndsWithinAMinute() {
        // Six times a 15 s pause is 90 s. The stream that stays at 30 ms a frame is taken up after 60 s at the latest.
        var arrival = "(() => { " + after("t += 15000; for (let k = 100; k < 2500; k++) { a.push(t); t += 30; }")
                      + " return (k) => a[k]; })()";
        var renders = play("{ frames: 2500, hz: 30, arrival: " + arrival + ", entities: one((k) => [2 * k, 0, 0]) }");
        double resumed = 1000 + 50 * 99 + 15000;
        int checked = 0;
        for (var r : renders) {
            if (r.now() < resumed + 62000) {
                continue;
            }
            assertEquals(30, r.interval(), 1.5, "interval at " + r.now());
            checked++;
        }
        assertTrue(checked > 200, "renders checked: " + checked);
    }

    @Test
    void framesRightBehindLateOnesAreNotTakenForAFasterStream() {
        // Three frames 180 ms apart, then what the server owes, 30 ms apart.
        var arrival = "(() => { " + after("for (let k = 0; k < 3; k++) a.push(t += 180); "
                      + "for (let k = 103; k < 300; k++) a.push(t = Math.max(t + 30, 1000 + 50 * k));")
                      + " return (k) => a[k]; })()";
        assertNotTakenUp(play("{ frames: 300, arrival: " + arrival + ", entities: one((k) => [2 * k, 0, 0]) }"),
                         1000 + 50 * 99 + 540);
    }

    @Test
    void theQueueOfASlowSpellIsNotTakenForAFasterStream() {
        // Thirty frames 64 ms apart put the display behind; the catch-up at 28 ms a frame arrives behind the clock, not
        // ahead of it, so it is a queue and not a faster stream.
        var arrival = "(() => { " + after("for (let k = 0; k < 30; k++) a.push(t += 64); "
                      + "for (let k = 130; k < 400; k++) a.push(t = Math.max(t + 28, 1000 + 50 * k));")
                      + " return (k) => a[k]; })()";
        assertNotTakenUp(play("{ frames: 400, arrival: " + arrival + ", entities: one((k) => [2 * k, 0, 0]) }"),
                         1000 + 50 * 99 + 30 * 64);
    }

    private static void assertEvenAfter(Render[] renders, double from, double slowest, double fastest, String what) {
        double nominal = RENDER_MS / 25;
        int checked = 0;
        for (int i = 1; i < renders.length; i++) {
            if (renders[i].now() < from) {
                continue;
            }
            double speed = (renders[i].head() - renders[i - 1].head()) / nominal;
            assertTrue(speed > slowest && speed < fastest, what + " at " + renders[i].now() + ": speed " + speed);
            checked++;
        }
        assertTrue(checked > 300, what + ": renders checked " + checked);
    }

    /** The running interval stays near 50 ms and the display never runs at much over half as fast again. */
    private static void assertNotTakenUp(Render[] renders, double from) {
        double nominal = RENDER_MS / 25;
        int checked = 0;
        for (int i = 1; i < renders.length; i++) {
            if (renders[i].now() < from) {
                continue;
            }
            assertTrue(renders[i].interval() > 45, "interval at " + renders[i].now() + ": " + renders[i].interval());
            double speed = (renders[i].head() - renders[i - 1].head()) / nominal;
            assertTrue(speed < 1.75, "speed at " + renders[i].now() + ": " + speed);
            checked++;
        }
        assertTrue(checked > 300, "renders checked: " + checked);
    }

    @Test
    void aPermanentSlowDownIsTakenUpWithin1300Ms() {
        // The server falls behind for good at frame 60: the same two ticks a frame, but further apart.
        for (int gap : new int[] { 70, 100, 150, 200 }) {
            motion = page.module("predator-prey-grid-motion.js").getMember("createEntityMotion").execute();
            double changed = 1000 + 50 * 59;
            var renders = play("{ frames: " + (60 + 6000 / gap) + ", arrival: (k) => k < 60 ? 1000 + 50 * k : "
                               + changed + " + " + gap + " * (k - 59), entities: one((k) => [2 * k, 0, 0]) }");
            double nominal = 2 * RENDER_MS / gap;
            int checked = 0;
            for (int i = 1; i < renders.length; i++) {
                var r = renders[i];
                if (r.now() < changed + 1300) {
                    continue;
                }
                var what = "slowed to " + gap + " ms, at " + r.now() + ": ";
                assertEquals(gap, r.interval(), 0.05 * gap, what + "interval");
                double moved = r.prey()[0][X] - renders[i - 1].prey()[0][X];
                assertEquals(nominal, moved, 0.3 * nominal, what + "step");
                checked++;
            }
            assertTrue(checked > 100, "slowed to " + gap + " ms: renders " + checked);
        }
    }

    @Test
    void aServerThatSpeedsUpAgainIsTakenUpWithinASecond() {
        // 200 ms a frame, then 50 ms from frame 30 on: no frame is close enough to read as queued, but each gives a tick a
        // quarter of the running time and arrives ahead of the clock.
        double changed = 1000 + 200 * 29;
        var renders = play("{ frames: 120, arrival: (k) => k < 30 ? 1000 + 200 * k : " + changed
                           + " + 50 * (k - 29), entities: one((k) => [2 * k, 0, 0]) }");
        int checked = 0;
        for (var r : renders) {
            if (r.now() < changed + 1000) {
                continue;
            }
            double newest = 2 * (29 + Math.floor((r.now() - changed) / 50));
            assertEquals(FRAME_MS, r.interval(), 0.05 * FRAME_MS, "at " + r.now() + ": interval");
            assertTrue(newest - r.head() < 10, "at " + r.now() + ": " + (newest - r.head()) + " ticks behind");
            checked++;
        }
        assertTrue(checked > 150, "renders checked: " + checked);
    }

    @Test
    void aStreamThatStartsCarryingMoreTicksAFrameIsTakenUp() {
        // Still 50 ms a frame, but sixteen ticks in each from frame 40 on: the frames come no closer, the ticks do.
        var renders = play("{ frames: 120, tick: (k) => k < 40 ? 2 * k : 78 + 16 * (k - 39), "
                           + "entities: one((k) => [k < 40 ? 2 * k : 78 + 16 * (k - 39), 0, 0]) }");
        double changed = 1000 + 50 * 39;
        int checked = 0;
        for (var r : renders) {
            if (r.now() < changed + 2000) {
                continue;
            }
            double newest = 78 + 16 * (Math.floor((r.now() - 1000) / 50) - 39);
            assertEquals(FRAME_MS, r.interval(), 0.05 * FRAME_MS, "at " + r.now() + ": interval");
            assertTrue(newest - r.head() < 3 * 16, "at " + r.now() + ": " + (newest - r.head()) + " ticks behind");
            checked++;
        }
        assertTrue(checked > 100, "renders checked: " + checked);
    }

    @Test
    void aTickNumberThatJumpsAheadDoesNotTakeTheDisplayBack() {
        // The server skips forty ticks at frame 40. That frame is a second ahead of the clock, which no delay can make it,
        // so the clock is moved up to it at once; left where it was, the playhead would be drawn back to it.
        var renders = play("{ frames: 80, tick: (k) => k < 40 ? 2 * k : 2 * k + 40, "
                           + "entities: one((k) => [k < 40 ? 2 * k : 2 * k + 40, 0, 0]) }");
        int checked = 0;
        for (int i = 1; i < renders.length; i++) {
            var r = renders[i];
            if (r.now() < 1500) {
                continue;
            }
            int k = (int) Math.floor((r.now() - 1000) / 50);
            double newest = k < 40 ? 2 * k : 2 * k + 40;
            assertTrue(r.head() >= renders[i - 1].head(), "back at " + r.now());
            assertTrue(newest - r.head() < 10, "at " + r.now() + ": " + (newest - r.head()) + " ticks behind");
            checked++;
        }
        assertTrue(checked > 150, "renders checked: " + checked);
    }

    @Test
    void aSlowStreamIsNotReadAsOnePauseAfterAnother() {
        // Speed 0.02: a tick a frame and 2.5 s between frames, so every gap is over maxIntervalMs.
        var renders = play("{ frames: 14, arrival: (k) => 1000 + 2500 * k, tick: (k) => k, "
                           + "entities: one((k) => [1.25 * k, 0, 0]) }");
        double nominal = 1.25 * RENDER_MS / 2500;
        int measured = 0;
        for (int i = 1; i < renders.length; i++) {
            if (renders[i].now() < 1000 + 2500 * 6) {
                continue;
            }
            double moved = renders[i].prey()[0][X] - renders[i - 1].prey()[0][X];
            assertTrue(moved >= -1e-5 && moved < 3 * nominal, "no jump at " + renders[i].now() + ": " + moved);
            assertFalse(renders[i].silent(), "an ordinary gap is not silence, at " + renders[i].now());
            assertEquals(2500, renders[i].interval(), 100);
            measured++;
        }
        assertTrue(measured > 500, "renders measured: " + measured);
    }

    @Test
    void afterAHiddenTabTheDisplayJumpsToNearTheNewestFrame() {
        // Nothing renders for three seconds while the frames keep coming.
        var renders = play("{ frames: 200, hidden: (now) => now > 3000 && now < 6000, "
                           + "entities: one((k) => [2 * k, 0, 0]) }");
        var back = java.util.Arrays.stream(renders).filter(r -> r.now() >= 6000).findFirst().orElseThrow();
        double newest = 2 * Math.floor((back.now() - 1000) / 50);
        assertTrue(newest - back.head() < 7, "the first render back is " + (newest - back.head()) + " ticks behind");
    }

    @Test
    void aBurstThatLeavesTheDisplayBehindIsCaughtUpAtUpToTwiceTheSpeed() {
        // Frames 40 to 45 arrive together with frame 45: 250 ms of the stream at once.
        var renders = play("{ frames: 80, arrival: (k) => k >= 40 && k <= 45 ? 1000 + 50 * 45 : 1000 + 50 * k, "
                           + "entities: one((k) => [2 * k, 0, 0]) }");
        double landed = 1000 + 50 * 45;
        int checked = 0;
        for (var r : renders) {
            if (r.now() > landed + 700) {
                checked++;
                assertEquals((r.now() - 1000) / 25 - 4, r.head(), 2.0, "back on the delay at " + r.now());
            }
        }
        assertTrue(checked > 0, "no render came late enough to be checked");
    }

    @Test
    void writeFillsNoMoreInstancesThanAskedFor() {
        var out = page.eval("""
            (motion) => {
                motion.frame(Array.from({ length: 10 }, (_, i) => ({ id: 'e' + i, x: i, y: 0, z: 0, type: 'PREY' })), 0, 0);
                const matrices = new Float32Array(16 * 10).fill(7), swim = new Float32Array(3 * 10).fill(7);
                const n = motion.write('PREY', 500, matrices, swim, 1, 4);
                return [n, motion.count('PREY'), matrices.slice(16 * 4).every((v) => v === 7),
                        swim.slice(3 * 4).every((v) => v === 7), matrices[15]];
            }
            """).execute(motion);
        assertEquals(4, out.getArrayElement(0).asInt());
        assertEquals(10, out.getArrayElement(1).asInt(), "the count is of the frame, not of what was drawn");
        assertTrue(out.getArrayElement(2).asBoolean(), "no matrix past the cap is written");
        assertTrue(out.getArrayElement(3).asBoolean(), "nor any swim value");
        assertEquals(1, out.getArrayElement(4).asDouble(), "the first one is");
    }

    @Test
    void afterThreeSecondsOfSilenceTheSwimStopsAndAFrameStartsItAgain() {
        // The last frame arrives at 2950.
        var renders = play("{ frames: 40, until: 9000, entities: one((k) => [2 * k, 0, 0]) }");
        for (int i = 1; i < renders.length; i++) {
            double beat = advance(renders[i - 1].prey()[0], renders[i].prey()[0]);
            double now = renders[i].now();
            if (now > 2000 && now < 2950 + 3000) {
                assertFalse(renders[i].silent(), "not silent yet at " + now);
                assertTrue(beat > 0.05, "swimming at " + now);
            } else if (now > 2950 + 3000 + RENDER_MS) {
                assertTrue(renders[i].silent(), "silent at " + now);
                assertEquals(0, beat, 1e-6, "still at " + now);
            }
        }
        motion.getMember("frame").execute(page.eval("[{ id: 'a', x: 80, y: 0, z: 0, type: 'PREY' }]"), 9100, 80);
        var render = page.eval("globalThis").getMember("render");
        var before = rows(render.execute(motion, "PREY", 9110))[0];
        var after = rows(render.execute(motion, "PREY", 9127))[0];
        assertFalse(motion.getMember("silent").execute(9127).asBoolean());
        assertTrue(advance(before, after) > 0.05, "swimming again");
    }

    @Test
    void atAHighPlaybackSpeedABodyTurnsNoFasterAndTheSameAtAnyFrameRate() {
        // Speed 8: eight ticks a frame, a unit a tick, along +X and then straight back. A prey's 4.5 rad per simulation
        // second would be 36 a second on screen; the limit at this speed is 9 * sqrt(8 / 2) = 18.
        double[] half = new double[2];
        for (int f = 0; f < 2; f++) {
            int hz = f == 0 ? 30 : 60;
            motion = page.module("predator-prey-grid-motion.js").getMember("createEntityMotion").execute();
            var renders = play("{ hz: " + hz + ", frames: 80, tick: (k) => 8 * k, "
                               + "entities: one((k) => [k < 30 ? 8 * k : 464 - 8 * k, 0, 0]) }");
            double largest = 0;
            int began = -1, halfway = -1;
            for (int i = hz / 3; i < renders.length; i++) {
                double turned = angle(renders[i - 1].prey()[0], renders[i].prey()[0], FX);
                assertTrue(turned <= 18.0 / hz + 1e-3, hz + " Hz, render " + i + " turned " + turned);
                largest = Math.max(largest, turned);
                if (began < 0 && turned > 1e-3) {
                    began = i;
                }
                if (halfway < 0 && renders[i].prey()[0][FX] < 0) {
                    halfway = i;
                }
            }
            assertTrue(largest > 0.9 * 18 / hz, hz + " Hz: it turns as fast as it may: " + largest * hz + " rad/s");
            half[f] = (halfway - began) / (double) hz;
        }
        assertEquals(half[0], half[1], 0.08, "seconds to come half way round at 30 and at 60 Hz");
    }

    @Test
    void atPlaybackSpeedTwoTheSpeciesRateIsTheLimit() {
        // A prey's 4.5 rad per simulation second is 9 a second on screen at speed 2; at 30 Hz that is 0.3 a render.
        var renders = play("{ hz: 30, frames: 80, entities: one((k) => [k < 30 ? 2 * k : 116 - 2 * k, 0, 0]) }");
        double largest = 0;
        for (int i = 10; i < renders.length; i++) {
            largest = Math.max(largest, angle(renders[i - 1].prey()[0], renders[i].prey()[0], FX));
        }
        assertEquals(0.3, largest, 0.01);
    }

    @Test
    void theRollIsBoundedByTheRenderToo() {
        // Speed 8, a unit a tick: level, then a half loop that leaves the fish on its back, then straight and level, so
        // it has a half turn to roll. A limit of 6 a second on screen here, under what the species may roll at this
        // speed, so that it is the render limit that bounds it.
        motion = page.module("predator-prey-grid-motion.js").getMember("createEntityMotion")
                     .execute(page.eval("({ maxTurnRate: 6 })"));
        var renders = play("{ frames: 70, tick: (k) => 8 * k, entities: one((k) => { const t = 8 * k; "
                           + "if (t < 100) return [t - 100, 0, 0]; "
                           + "if (t < 150) return [16 * Math.sin((t - 100) / 16), 16 * (1 - Math.cos((t - 100) / 16)), 0]; "
                           + "return [16 * Math.sin(3.125) - (t - 150), 16 * (1 - Math.cos(3.125)), 0]; }) }");
        double largest = 0;
        for (int i = 20; i < renders.length; i++) {
            double rolled = roll(renders[i - 1].prey()[0], renders[i].prey()[0]);
            assertTrue(rolled <= 0.2 + 1e-3, "render " + i + " rolled " + rolled);
            largest = Math.max(largest, rolled);
        }
        assertTrue(largest > 0.18, "it rolled as fast as it may: " + largest);
        assertEquals(1, renders[renders.length - 1].prey()[0][UX + 1], 0.02, "and ends upright");
    }

    /**
     * How far a render rolled a body: the up it had, carried by the smallest rotation from the heading it had to the one
     * it has, against the up it has.
     */
    private static double roll(double[] before, double[] after) {
        double[] a = { before[FX], before[FX + 1], before[FX + 2] }, b = { after[FX], after[FX + 1], after[FX + 2] };
        double[] u = { before[UX], before[UX + 1], before[UX + 2] };
        double[] axis = cross(a, b);
        double sine = Math.sqrt(dot(axis, axis)), cosine = dot(a, b);
        if (sine > 1e-7) {
            for (int k = 0; k < 3; k++) {
                axis[k] /= sine;
            }
            double[] side = cross(axis, u);
            double along = dot(axis, u) * (1 - cosine);
            for (int k = 0; k < 3; k++) {
                u[k] = u[k] * cosine + side[k] * sine + axis[k] * along;
            }
        }
        return Math.acos(Math.max(-1, Math.min(1, u[0] * after[UX] + u[1] * after[UX + 1] + u[2] * after[UX + 2])));
    }

    private static double[] cross(double[] a, double[] b) {
        return new double[] { a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0] };
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    @Test
    void theBeatRateHasNoStepWhenAnEntitySpeedsUp() {
        // 8 units a second, then 24 from frame 60 on.
        var renders = play("{ frames: 140, entities: one((k) => [k < 60 ? 0.8 * k : 48 + 2.4 * (k - 60), 0, 0]) }");
        double largest = 0;
        for (int i = 62; i < renders.length; i++) {
            double change = advance(renders[i - 1].prey()[0], renders[i].prey()[0])
                            - advance(renders[i - 2].prey()[0], renders[i - 1].prey()[0]);
            largest = Math.max(largest, Math.abs(change));
        }
        // 0.04 rad a render is a change of 0.4 Hz from one render to the next; the effort alone is 1.6 Hz.
        assertTrue(largest < 0.04, "the beat per render changed by " + largest);
    }

    @Test
    void whatTheFramesCarryIsReadOneTickBehindItsFrameOnThePlayhead() {
        // Each frame carries its own tick, so what is read is a place on the timeline: it describes one tick earlier.
        var renders = play("{ frames: 60, entities: one((k) => [2 * k, 0, 0]), attach: (k) => 2 * k }");
        int between = 0;
        for (var r : renders) {
            if (r.now() < 1500) {
                continue;
            }
            double from = r.carried().getArrayElement(0).asDouble();
            double to = r.carried().getArrayElement(1).asDouble();
            double a = r.carried().getArrayElement(2).asDouble();
            assertEquals(r.head() + 1, from + a * (to - from), 1e-6, "at " + r.now());
            if (a > 0.01 && a < 0.99) {
                assertEquals(2, to - from, 1e-9, "the two frames around it");
                between++;
            }
        }
        assertTrue(between > 30, "renders between two frames: " + between);

        motion.getMember("dropAttached").execute();
        var dropped = motion.getMember("attached").execute();
        assertTrue(dropped.getMember("from").isNull() && dropped.getMember("to").isNull(), "forgotten at once");
        var render = page.eval("globalThis").getMember("render");
        render.execute(motion, "PREY", 4000);
        dropped = motion.getMember("attached").execute();
        assertTrue(dropped.getMember("from").isNull() && dropped.getMember("to").isNull(), "and stays forgotten");
    }

    @Test
    void framesWithoutATickCarryWithoutTheLag() {
        var renders = play("{ frames: 60, tick: null, entities: one((k) => [k, 0, 0]), attach: (k) => k }");
        for (var r : renders) {
            if (r.now() < 1500) {
                continue;
            }
            double from = r.carried().getArrayElement(0).asDouble();
            double to = r.carried().getArrayElement(1).asDouble();
            double a = r.carried().getArrayElement(2).asDouble();
            assertEquals(r.head(), from + a * (to - from), 1e-6, "at " + r.now());
        }
    }
}
