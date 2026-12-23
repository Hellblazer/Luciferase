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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The demo page draws the entities and their leaves' boxes on one clock (Luciferase-rfxk9): the outlines
 * {@code predator-prey-grid-boxes.js} puts up are measured against the positions {@code predator-prey-grid-motion.js}
 * writes, render by render, under GraalJS ({@link PageScript}).
 * <p>
 * The server takes a frame's boxes one tick before the frame's positions, grouped by the leaves of that tick. The
 * fixtures here move at most 1.25 units a tick, and on them the page holds these bounds:
 * <ul>
 * <li>an entity that stays in its leaf is inside that leaf's drawn box, exactly when there is a frame every tick, and
 *     within one tick's travel with more ticks to a frame;
 * <li>an entity changing leaf is within one frame's travel (1.25 per tick of the frame) of the drawn box of a leaf it
 *     is in around that instant, so another leaf's box lying over it does not stand for its own.
 * </ul>
 * The second is a property of these fixtures and not of every stream. A box is the box of the records a leaf held, not
 * the leaf's region, so no travel bounds how far a newcomer is from it. The recording is of 48 entities at 25 units a
 * second, and the demo's bursting hunter now covers about 6 units a tick. Over 1,000 ticks of all 2,000 entities of the
 * demo (2026-12-23), a settled entity was inside its box with a frame every tick and at most 6.6 outside it with two
 * ticks to a frame. An entity changing leaf was up to 35 (one tick a frame), 29 (two) and 244 (five) outside every box
 * of its own. It was more than a frame's travel out in 20 of 487,000 such samples, and in each the leaf it had left was
 * gone by then or it had crossed a leaf between two frames.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridPageContainmentTest {

    private static final double TICK_TRAVEL = 1.25;

    /*
     * measure(motion, boxesModule, frames) plays frames ({at, tick, entities, boxes}) with a render every 60th of a
     * second and returns how far drawn positions lie outside drawn boxes. One drawer per leaf, so each outline's leaf is
     * known. An entity is settled at a render when it is in one leaf in the two frames around the playhead, the one
     * before and the one after.
     */
    private static final String HARNESS = """
        globalThis.measure = (createEntityMotion, module, frames) => {
            const motion = createEntityMotion();
            const carried = frames.map((f) => module.boxesById(f.boxes));
            const leaves = [...new Set(frames.flatMap((f) => f.boxes.map((b) => b.id)))];
            const drawers = new Map(leaves.map((id) => {
                const lines = [];
                const vector = () => ({ set(x, y, z) { this.x = x; this.y = y; this.z = z; } });
                return [id, { lines, boxes: module.createEntityBoxes({
                    toggle: { checked: false, addEventListener() {} },
                    worldSize: () => 1,
                    createLines: () => { const o = { position: vector(), scale: vector() }; lines.push(o); return o; },
                    show: () => {},
                    hide: (o) => { lines.splice(lines.indexOf(o), 1); }
                }) }];
            }));
            const only = (map, id) => map && map.has(id) ? new Map([[id, map.get(id)]]) : new Map();
            const outside = (p, id) => {
                const box = drawers.get(id)?.lines[0];
                if (!box) return Infinity;
                const d = ['x', 'y', 'z'].map((k, i) => Math.max(Math.abs(p[i] - box.position[k]) - box.scale[k] / 2, 0));
                return Math.hypot(...d);
            };
            const count = Math.max(...frames.map((f) => f.entities.length));
            const matrices = new Float32Array(16 * count), swim = new Float32Array(3 * count);
            const leafOf = frames.map((f) => new Map(f.entities.map((e) => [e.id, e.bubbleId])));
            const result = { renders: 0, settled: 0, settledMax: 0, changing: 0, ownMax: 0, nearMax: 0 };
            let next = 0;
            for (let now = frames[0].at; now <= frames[frames.length - 1].at; now += 1000 / 60) {
                while (next < frames.length && frames[next].at <= now) {
                    motion.frame(frames[next].entities, frames[next].at, frames[next].tick, carried[next]);
                    next++;
                }
                const n = motion.write('PREY', now, matrices, swim, 1);
                const at = motion.attached();
                const head = motion.playhead();
                let lo = next - 1;
                while (lo > 0 && frames[lo].tick > head) lo--;
                if (now < frames[0].at + 600 || lo < 1 || lo + 2 >= next) continue;
                for (const [id, drawer] of drawers) drawer.boxes.draw(only(at.from, id), only(at.to, id), at.a);
                result.renders++;
                const newest = frames[next - 1].entities;
                for (let i = 0; i < n; i++) {
                    const id = newest[i].id, m = 16 * i;
                    const p = [matrices[m + 12], matrices[m + 13], matrices[m + 14]];
                    const around = [lo - 1, lo, lo + 1, lo + 2].map((k) => leafOf[k].get(id));
                    let d = outside(p, around[1]);
                    if (around.every((leaf) => leaf === around[1])) {
                        result.settled++;
                        result.settledMax = Math.max(result.settledMax, d);
                    } else {
                        result.changing++;
                        // to the nearest box of a leaf it has been in: another leaf's box lying over it does not count
                        result.ownMax = Math.max(result.ownMax, Math.min(...around.map((leaf) => outside(p, leaf))));
                    }
                    for (const leaf of leaves) {
                        if (d === 0) break;
                        d = Math.min(d, outside(p, leaf));
                    }
                    result.nearMax = Math.max(result.nearMax, d);
                }
            }
            return result;
        };
        """;

    /*
     * A stream as the demo's server makes it: sixty entities in a row of leaves 20 units wide, moving at up to 1.25
     * units a tick, so they cross from leaf to leaf; `stride` ticks a frame; each frame's boxes around the members of the
     * tick before. Frames arrive up to 15 ms early or late, and frames 40 to 45 arrive together, 250 ms after the first
     * of them was due.
     */
    private static final String SYNTHETIC = """
        globalThis.synthetic = (stride) => {
            let seed = 20261222;
            const random = () => (seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0) / 4294967296;
            const size = [400, 100, 100];
            const entities = Array.from({ length: 60 }, () => {
                const v = [random() - 0.5, random() - 0.5, random() - 0.5];
                const speed = 1.25 * (0.3 + 0.7 * random()) / Math.hypot(...v);
                return { p: size.map((s) => s * random()), v: v.map((c) => c * speed) };
            });
            const leafAt = (p) => 'leaf' + Math.floor(p[0] / 20);
            const ticks = [];
            for (let t = 0; t <= 100 * stride; t++) {
                ticks.push(entities.map((e) => e.p.slice()));
                for (const e of entities) {
                    for (let k = 0; k < 3; k++) {
                        if (e.p[k] + e.v[k] < 0 || e.p[k] + e.v[k] >= size[k]) e.v[k] = -e.v[k];
                        e.p[k] += e.v[k];
                    }
                }
            }
            const frames = [];
            for (let f = 0; f < 100; f++) {
                const tick = 1 + f * stride;
                const boxes = new Map();
                for (const p of ticks[tick - 1]) {
                    const id = leafAt(p);
                    let box = boxes.get(id);
                    if (!box) {
                        box = { id, empty: false, min: { x: p[0], y: p[1], z: p[2] }, max: { x: p[0], y: p[1], z: p[2] }, r: 1 };
                        boxes.set(id, box);
                    }
                    ['x', 'y', 'z'].forEach((axis, k) => {
                        box.min[axis] = Math.min(box.min[axis], p[k]);
                        box.max[axis] = Math.max(box.max[axis], p[k]);
                    });
                }
                const due = 1000 + 50 * f + (f * 7919) % 31 - 15;
                frames.push({
                    at: f >= 40 && f <= 45 ? 1000 + 50 * 45 : due,
                    tick,
                    entities: ticks[tick].map((p, i) => ({ id: 'e' + i, x: p[0], y: p[1], z: p[2], type: 'PREY',
                                                          bubbleId: leafAt(p) })),
                    boxes: [...boxes.values()]
                });
            }
            return frames;
        };
        """;

    /* The recorded frames' compact rows as the frames measure() takes; everything recorded is drawn as prey. */
    private static final String RECORDED = """
        globalThis.recorded = (data) => data.frames.map(([at, tick, entities, boxes]) => ({
            at: 1000 + at,
            tick,
            entities: entities.map(([id, leaf, x, y, z]) => ({ id: 'e' + id, bubbleId: 'leaf' + leaf, x, y, z, type: 'PREY' })),
            boxes: boxes.map(([leaf, ax, ay, az, bx, by, bz]) => ({ id: 'leaf' + leaf, empty: false, r: 1,
                min: { x: ax, y: ay, z: az }, max: { x: bx, y: by, z: bz } }))
        }));
        """;

    private PageScript page;
    private Value createMotion;
    private Value boxes;

    @BeforeEach
    void open() {
        page = new PageScript();
        createMotion = page.module("predator-prey-grid-motion.js").getMember("createEntityMotion");
        boxes = page.module("predator-prey-grid-boxes.js");
        page.eval(HARNESS);
    }

    @AfterEach
    void close() {
        if (page != null) {
            page.close();
        }
    }

    private void assertContained(String what, Value frames, int stride, int settledAtLeast, int changingAtLeast) {
        var result = page.eval("globalThis").getMember("measure").execute(createMotion, boxes, frames);
        int renders = result.getMember("renders").asInt();
        int settled = result.getMember("settled").asInt();
        int changing = result.getMember("changing").asInt();
        double settledMax = result.getMember("settledMax").asDouble();
        double nearMax = result.getMember("nearMax").asDouble();
        double ownMax = result.getMember("ownMax").asDouble();
        var seen = what + ": " + renders + " renders, " + settled + " settled (furthest out " + settledMax + "), "
                   + changing + " changing leaf, furthest from the boxes of its own leaves " + ownMax
                   + ", furthest from any box " + nearMax;
        assertTrue(renders > 100 && settled > settledAtLeast && changing > changingAtLeast, seen);
        assertTrue(settledMax <= (stride == 1 ? 1e-3 : TICK_TRAVEL), seen);
        assertTrue(ownMax <= TICK_TRAVEL * stride + 1e-3, seen);
        assertTrue(nearMax <= TICK_TRAVEL * stride + 1e-3, seen);
    }

    @Test
    void everyDrawnEntityIsInItsDrawnBoxWithLateAndBunchedFrames() {
        page.eval(SYNTHETIC);
        for (int stride : new int[] { 1, 2, 5 }) {
            var frames = page.eval("globalThis").getMember("synthetic").execute(stride);
            assertContained("synthetic, " + stride + " ticks a frame", frames, stride, 5000, 200);
        }
    }

    @Test
    void everyDrawnEntityOfARecordedStreamIsInItsDrawnBox() throws IOException {
        String data;
        try (var in = getClass().getResourceAsStream("/predator-prey-recorded-frames.json")) {
            data = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        page.eval(RECORDED);
        var frames = page.eval("globalThis").getMember("recorded").execute(page.eval("(" + data + ")"));
        assertContained("recorded at speed 2", frames, 2, 2000, 50);
    }
}
