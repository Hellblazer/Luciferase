/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hellblazer.luciferase.simulation.behavior.DemoScale;
import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The demo page draws the entities and their leaves' boxes on one clock (Luciferase-rfxk9): the outlines
 * {@code predator-prey-grid-boxes.js} puts up are measured against the positions {@code predator-prey-grid-motion.js}
 * writes, render by render, under GraalJS ({@link PageScript}). The server takes a frame's boxes one tick before the
 * frame's positions, grouped by the leaves of that tick.
 * <p>
 * <b>The synthetic stream</b> is made in the script: 60 entities at 1.25 units a tick, leaves that are slabs of the
 * world, late and bunched arrivals.
 * <p>
 * <b>The demo's stream</b> is recorded by the test itself each time it runs ({@link #recordTheDemo}), so it is always
 * the demo as it is now: the default configuration (seed 42), wired to a server as {@link PredatorPreyGridDemo} wires
 * it, and the frame the server publishes after each of ticks {@value #FIRST_TICK} to {@value #LAST_TICK}. Every leaf's
 * box is kept, and the positions of {@value #SAMPLE} entities: those that moved into an older leaf in the tick theirs
 * was split or collapsed away, then those that changed leaf most often. The server's frames do not depend on how often
 * it sends them, so a stream of 2 or 5 ticks a frame is every second or fifth of these, 50 ms apart.
 * <p>
 * <b>What is asserted of the recording,</b> with a travel of one tick at most ({@code HUNTER_BURST} for 50 ms, about 6
 * units):
 * <ul>
 * <li>an entity that stays in its leaf is inside that leaf's drawn box, exactly when there is a frame every tick, and
 *     within one tick's travel with more ticks to a frame;
 * <li>an entity changing leaf is within one frame's travel of the drawn box of a leaf it was in around that instant,
 *     unless one of those leaves has since been split or collapsed away;
 * <li>no entity of the recording is outside every outline. A box is the tight box of a leaf's records, so the boxes of two neighbouring
 *     leaves do not meet, and an entity on its way from one to the other between two frames is between them. There it is
 *     within one frame's travel of an outline, and the module's {@code cover()} stretches the nearest one to it.
 * </ul>
 * Over every entity of the demo for ticks 320 to 1319 (measured 2026-12-23), at 1, 2 and 5 ticks a frame, before the
 * cover: the furthest any entity was outside every box was 2.9, 7.6 and 13.9 units (a body is 21 long); it was more than
 * 0.5 outside in 0.04%, 0.11% and 0.30% of entity renders, for at most 3, 6 and 9 renders in a row at 60 a second. The
 * furthest from the boxes of its own leaves was 3.9, 8.2 and 16.0 while all of them were still listed, and 35, 29 and 244
 * when one had gone. A settled entity was at most 0.0, 6.6 and 1.1 outside its leaf's box; the second is a little over
 * one tick's travel.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridPageContainmentTest {

    /** The furthest an entity of the synthetic stream moves in a tick. */
    private static final double SYNTHETIC_TRAVEL = 1.25;
    /** The furthest an entity of the demo moves in a tick: a bursting hunter, for one tick. */
    private static final double DEMO_TRAVEL = DemoScale.HUNTER_BURST * PredatorPreyGridSimulation.TICK_MS / 1000.0;

    /** The ticks of the demo recorded, which span splits and two collapses of seven leaves, and the entities kept. */
    private static final int FIRST_TICK = 440, LAST_TICK = 679, SAMPLE = 48;

    /*
     * measure(motion, boxesModule, frames, ticks) plays frames ({at, tick, entities, boxes}) with a render every 60th of
     * a second and returns how far drawn positions lie outside drawn boxes. settledMax and ownMax are measured with one
     * drawer per leaf, so each outline's leaf is known. between and nearMax are the furthest any entity is from every
     * outline of one drawer of all the leaves, as the page has it, before and after its cover(). An entity is settled at a render when it is in one leaf in the two frames around the playhead, the one
     * before and the one after. `ticks`, when given, is the stream with a frame every tick: an entity changing leaf is then
     * measured against every leaf it was in over those ticks, and is left out, and counted as gone, when one of them is
     * no longer listed.
     */
    private static final String HARNESS = """
        globalThis.measure = (createEntityMotion, module, frames, ticks) => {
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
            // No allocation and no work that is not needed in here: the engine only interprets, and these run a million times.
            const distance = (p, box) => {
                const c = box.position, s = box.scale;
                const dx = Math.max(Math.abs(p[0] - c.x) - s.x / 2, 0);
                const dy = Math.max(Math.abs(p[1] - c.y) - s.y / 2, 0);
                const dz = Math.max(Math.abs(p[2] - c.z) - s.z / 2, 0);
                return dx === 0 && dy === 0 && dz === 0 ? 0 : Math.sqrt(dx * dx + dy * dy + dz * dz);
            };
            let playing = null, render = 0;
            // A leaf's own drawer draws this render's box the first time the render asks about the leaf.
            const outside = (p, id) => {
                const drawer = drawers.get(id);
                if (!drawer) return Infinity;
                if (drawer.render !== render) {
                    drawer.render = render;
                    drawer.boxes.draw(only(playing.from, id), only(playing.to, id), playing.a);
                }
                const box = drawer.lines[0];
                return box ? distance(p, box) : Infinity;
            };
            const outlines = [];
            const all = module.createEntityBoxes({
                toggle: { checked: false, addEventListener() {} },
                worldSize: () => 1,
                createLines: (material) => {
                    const vector = () => ({ set(x, y, z) { this.x = x; this.y = y; this.z = z; } });
                    const o = { entityBox: material.color === module.ENTITY_BOX_COLOR, position: vector(), scale: vector() };
                    outlines.push(o);
                    return o;
                },
                show: () => {},
                hide: (o) => { outlines.splice(outlines.indexOf(o), 1); }
            });
            const anyBox = (p) => {
                let least = Infinity;
                for (let i = 0; i < outlines.length && least > 0; i++) {
                    if (outlines[i].entityBox) least = Math.min(least, distance(p, outlines[i]));
                }
                return least;
            };
            const count = Math.max(...frames.map((f) => f.entities.length));
            const matrices = new Float32Array(16 * count), swim = new Float32Array(3 * count);
            const leafOf = frames.map((f) => new Map(f.entities.map((e) => [e.id, e.bubbleId])));
            const byTick = ticks && new Map(ticks.map((f) => [f.tick, new Map(f.entities.map((e) => [e.id, e.bubbleId]))]));
            const listed = ticks && new Map(ticks.map((f) => [f.tick, new Set(f.boxes.map((b) => b.id))]));
            const result = { renders: 0, settled: 0, settledMax: 0, changing: 0, ownMax: 0, between: 0, nearMax: 0, gone: 0 };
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
                playing = at;
                render++;
                result.renders++;
                const newest = frames[next - 1].entities;
                const drawn = [];
                for (let i = 0; i < n; i++) drawn.push([matrices[16 * i + 12], matrices[16 * i + 13], matrices[16 * i + 14]]);
                all.draw(at.from, at.to, at.a);
                for (const p of drawn) result.between = Math.max(result.between, anyBox(p));
                all.cover(matrices, n, n, 1);
                for (const p of drawn) result.nearMax = Math.max(result.nearMax, anyBox(p));
                for (let i = 0; i < n; i++) {
                    const id = newest[i].id;
                    const p = drawn[i];
                    const around = [lo - 1, lo, lo + 1, lo + 2].map((k) => leafOf[k].get(id));
                    if (around.every((leaf) => leaf === around[1])) {
                        result.settled++;
                        result.settledMax = Math.max(result.settledMax, outside(p, around[1]));
                    } else {
                        result.changing++;
                        // to the nearest box of a leaf it has been in: another leaf's box lying over it does not count
                        let mine = around, gone = false;
                        if (ticks) {
                            const first = frames[lo - 1].tick - 1, last = frames[lo + 2].tick;
                            const seen = new Set();
                            for (let t = first; t <= last; t++) {
                                const leaf = byTick.get(t)?.get(id);
                                if (leaf !== undefined) seen.add(leaf);
                            }
                            mine = [...seen];
                            for (let t = first; t <= last && !gone; t++) {
                                gone = listed.has(t) && mine.some((leaf) => !listed.get(t).has(leaf));
                            }
                        }
                        if (gone) {
                            result.gone++;
                        } else {
                            result.ownMax = Math.max(result.ownMax, Math.min(...mine.map((leaf) => outside(p, leaf))));
                        }
                    }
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
    /** The recording's compact form as the frames measure() plays, and every `stride`th tick of them, 50 ms apart. */
    private static final String RECORDED = """
        globalThis.recorded = (json) => JSON.parse(json).map(([tick, entities, boxes]) => ({
            tick,
            entities: entities.map(([id, leaf, x, y, z]) => ({ id: 'e' + id, bubbleId: 'leaf' + leaf, x, y, z, type: 'PREY' })),
            boxes: boxes.map(([leaf, ax, ay, az, bx, by, bz]) => ({ id: 'leaf' + leaf, empty: false, r: 1,
                min: { x: ax, y: ay, z: az }, max: { x: bx, y: by, z: bz } }))
        }));
        globalThis.atStride = (ticks, stride) => ticks.filter((f) => f.tick % stride === 0)
            .map((f, i) => ({ at: 1000 + 50 * i, tick: f.tick, entities: f.entities, boxes: f.boxes }));
        """;

    private PageScript page;
    private Value      createMotion;
    private Value      boxes;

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

    private Value measure(Value frames, Value ticks) {
        return page.eval("globalThis").getMember("measure").execute(createMotion, boxes, frames, ticks);
    }

    private void assertContained(String what, Value result, int stride, double travel, int settledAtLeast,
                                 int changingAtLeast) {
        int renders = result.getMember("renders").asInt();
        int settled = result.getMember("settled").asInt();
        int changing = result.getMember("changing").asInt();
        double settledMax = result.getMember("settledMax").asDouble();
        double between = result.getMember("between").asDouble();
        double nearMax = result.getMember("nearMax").asDouble();
        double ownMax = result.getMember("ownMax").asDouble();
        var seen = what + ": " + renders + " renders, " + settled + " settled (furthest out " + settledMax + "), "
                   + changing + " changing leaf, " + result.getMember("gone").asInt()
                   + " of them with a leaf gone, furthest from the boxes of its own leaves " + ownMax
                   + ", furthest from any box " + between + " as drawn and " + nearMax + " once covered";
        assertTrue(renders > 100 && settled > settledAtLeast && changing > changingAtLeast, seen);
        assertTrue(settledMax <= (stride == 1 ? 1e-3 : travel), seen);
        assertTrue(ownMax <= travel * stride + 1e-3, seen);
        assertTrue(between <= travel * stride + 1e-3, seen);
        assertTrue(between > 0.5, "some entity is between two boxes, so there is something to cover: " + seen);
        assertTrue(nearMax <= 1e-3, seen);
    }

    @Test
    void everyDrawnEntityIsInItsDrawnBoxWithLateAndBunchedFrames() {
        page.eval(SYNTHETIC);
        for (int stride : new int[] { 1, 2, 5 }) {
            var frames = page.eval("globalThis").getMember("synthetic").execute(stride);
            assertContained("synthetic, " + stride + " ticks a frame", measure(frames, null), stride, SYNTHETIC_TRAVEL,
                            5000, 200);
        }
    }

    @Test
    void everyDrawnEntityOfARecordedStreamIsInItsDrawnBox() throws Exception {
        page.eval(RECORDED);
        var ticks = page.eval("globalThis").getMember("recorded").execute(recordTheDemo());
        for (int stride : new int[] { 1, 2, 5 }) {
            var frames = page.eval("globalThis").getMember("atStride").execute(ticks, stride);
            var result = measure(frames, ticks);
            assertContained("the demo, " + stride + " ticks a frame", result, stride, DEMO_TRAVEL, 2000, 500);
            assertTrue(result.getMember("gone").asInt() > 20,
                       "the window holds splits and collapses, so the exception is exercised: " + result.getMember("gone"));
        }
    }

    /** A published entity: its leaf and where it is. */
    private record Dot(String leaf, float x, float y, float z) {}

    /** A published frame: its tick, its entities by id, and the box of every leaf whose box is not empty. */
    private record Published(long tick, Map<String, Dot> entities, Map<String, float[]> boxes) {}

    /**
     * Runs the demo to tick {@link #LAST_TICK} and returns the sampled frames from tick {@link #FIRST_TICK} on, as
     * {@code [[tick, [[entity, leaf, x, y, z]...], [[leaf, minX, minY, minZ, maxX, maxY, maxZ]...]]...]}. The run also
     * checks the premise of the bounds: no entity moves further than {@link #DEMO_TRAVEL} in a tick.
     */
    private static String recordTheDemo() throws Exception {
        var mapper = new ObjectMapper();
        var published = MultiBubbleVisualizationServer.class.getDeclaredField("publishedFrame");
        published.setAccessible(true);
        var frames = new ArrayList<Published>();
        var server = new MultiBubbleVisualizationServer(0);
        try (var simulation = new PredatorPreyGridSimulation(PredatorPreyGridDemo.configFrom(Map.of()))) {
            PredatorPreyGridDemo.wire(simulation, server, 1);
            while (simulation.currentTick() < LAST_TICK) {
                simulation.tick();
                if (simulation.currentTick() >= FIRST_TICK) {
                    var frame = published.get(server);
                    var json = frame.getClass().getDeclaredMethod("json");
                    json.setAccessible(true);
                    frames.add(read(mapper.readTree((String) json.invoke(frame))));
                }
            }
        } finally {
            server.stop();
        }
        var picked = sample(frames);
        var entityIds = new HashMap<String, Integer>();
        var leafIds = new HashMap<String, Integer>();
        var out = mapper.createArrayNode();
        for (var frame : frames) {
            var row = out.addArray().add(frame.tick());
            var entities = row.addArray();
            for (var id : picked) {
                var dot = frame.entities().get(id);
                entities.addArray()
                        .add(entityIds.computeIfAbsent(id, k -> entityIds.size()))
                        .add(leafIds.computeIfAbsent(dot.leaf(), k -> leafIds.size()))
                        .add(dot.x()).add(dot.y()).add(dot.z());
            }
            var boxes = row.addArray();
            frame.boxes().forEach((leaf, corners) -> {
                var box = boxes.addArray().add(leafIds.computeIfAbsent(leaf, k -> leafIds.size()));
                for (float c : corners) {
                    box.add(c);
                }
            });
        }
        return mapper.writeValueAsString(out);
    }

    private static Published read(JsonNode frame) {
        var entities = new LinkedHashMap<String, Dot>();
        for (var e : frame.get("entities")) {
            entities.put(e.get("id").asText(), new Dot(e.get("bubbleId").asText(), e.get("x").floatValue(),
                                                       e.get("y").floatValue(), e.get("z").floatValue()));
        }
        var boxes = new LinkedHashMap<String, float[]>();
        for (var b : frame.get("entityBoxes")) {
            if (!b.get("empty").asBoolean()) {
                var min = b.get("min");
                var max = b.get("max");
                boxes.put(b.get("id").asText(),
                          new float[] { min.get("x").floatValue(), min.get("y").floatValue(), min.get("z").floatValue(),
                                        max.get("x").floatValue(), max.get("y").floatValue(), max.get("z").floatValue() });
            }
        }
        return new Published(frame.get("tick").asLong(), entities, boxes);
    }

    /**
     * {@link #SAMPLE} of the entities there throughout: first those that moved into a leaf already listed in the tick
     * their own was no longer listed, then those that changed leaf most often, by id at a tie.
     */
    private static List<String> sample(List<Published> frames) {
        var throughout = new LinkedHashSet<>(frames.getFirst().entities().keySet());
        frames.forEach(frame -> throughout.retainAll(frame.entities().keySet()));
        var picked = new LinkedHashSet<String>();
        var changes = new TreeMap<String, Integer>();
        for (int i = 1; i < frames.size(); i++) {
            var before = frames.get(i - 1);
            var after = frames.get(i);
            for (var id : throughout) {
                var was = before.entities().get(id);
                var is = after.entities().get(id);
                assertTrue(Math.sqrt(Math.pow(is.x() - was.x(), 2) + Math.pow(is.y() - was.y(), 2)
                                     + Math.pow(is.z() - was.z(), 2)) <= DEMO_TRAVEL + 1e-3,
                           id + " moved further than a tick's travel at tick " + after.tick());
                if (!is.leaf().equals(was.leaf())) {
                    changes.merge(id, 1, Integer::sum);
                    if (!after.boxes().containsKey(was.leaf()) && before.boxes().containsKey(is.leaf())) {
                        picked.add(id);
                    }
                }
            }
        }
        changes.entrySet()
               .stream()
               .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())   // stable: ids stay in order
               .forEach(change -> picked.add(change.getKey()));
        assertTrue(picked.size() >= SAMPLE, "entities that change leaf: " + picked.size());
        return picked.stream().limit(SAMPLE).toList();
    }
}
