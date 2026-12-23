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
 * The demo page's drawing decisions (Luciferase-rfxk9): {@code predator-prey-grid-view.js}, run under GraalJS
 * ({@link PageScript}) with fake meshes. {@code drawSpecies} is what the page runs for each species on each rendered
 * frame.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridPageViewTest {

    /*
     * A species as the page keeps it, with fake instanced attributes that record what is to be uploaded: `ranges` as
     * addUpdateRange was called since the last clearUpdateRanges, `uploads` how often needsUpdate was set. run(total)
     * draws one frame of `total` entities and returns what happened.
     */
    private static final String FAKES = """
        (view, hardMax) => {
            const attribute = (length) => ({
                array: new Float32Array(length), ranges: [], uploads: 0,
                clearUpdateRanges() { this.ranges = []; },
                addUpdateRange(start, count) { this.ranges.push([start, count]); },
                set needsUpdate(v) { if (v) this.uploads++; }
            });
            const grown = [];
            const build = (species, capacity) => {
                species.mesh = { count: 0, instanceMatrix: attribute(16 * capacity), geometry: null };
                species.swim = attribute(3 * capacity);
                species.capacity = capacity;
            };
            const species = { type: 'PREY', capacity: 0, low: false, total: 0, mesh: null, swim: null,
                              geometries: { high: 'high', low: 'low' } };
            build(species, 100);
            let total = 0, asked = null;
            const motion = {
                count: () => total,
                drawable: () => total,
                write: (type, now, matrices, swim, scale, max) => { asked = max; return Math.min(total, max); }
            };
            return {
                species, grown,
                run(entities, pixels) {
                    total = entities;
                    const drawn = view.drawSpecies(species, motion, 0, 1,
                        (s, capacity) => { grown.push(capacity); build(s, capacity); }, { pixels }, hardMax);
                    const m = species.mesh.instanceMatrix, w = species.swim;
                    return { drawn, count: species.mesh.count, total: species.total, asked, capacity: species.capacity,
                             geometry: species.mesh.geometry, matrixRanges: m.ranges.flat().join(), swimRanges: w.ranges.flat().join(),
                             uploads: m.uploads + w.uploads };
                }
            };
        }
        """;

    private PageScript page;
    private Value view;

    @BeforeEach
    void open() {
        page = new PageScript();
        view = page.module("predator-prey-grid-view.js");
    }

    @AfterEach
    void close() {
        if (page != null) {
            page.close();
        }
    }

    private Value call(String function, Object... args) {
        return view.getMember(function).execute(args);
    }

    @Test
    void theBodySizeComesFromTheAddressThenFromWhatWasStoredAndStaysInRange() {
        assertEquals(0.35, call("readBodySize", null, null).asDouble(), "the size to start with");
        assertEquals(0.5, call("readBodySize", null, "0.5").asDouble());
        assertEquals(0.33, call("readBodySize", "0.33", "0.5").asDouble(), "the address wins");
        assertEquals(0.25, call("readBodySize", "0.25", null).asDouble(), "the smallest the control allows");
        assertEquals(1.5, call("readBodySize", null, "1.5").asDouble(), "the largest");
        // What the address holds when it says ?bodySize=50% or ?bodySize=% and the rest: as if it were not there.
        for (var junk : new String[] { "", "%", "50%", "%zz", "big", "-1", "0", "0.01", "9", "NaN", "Infinity" }) {
            assertEquals(0.5, call("readBodySize", junk, "0.5").asDouble(), "address " + junk);
            assertEquals(0.35, call("readBodySize", null, junk).asDouble(), "stored " + junk);
        }
        assertEquals(1.5, call("clampBodySize", "9").asDouble(), "the slider stays in range");
    }

    @Test
    void theBodySizeSliderShowsItsSizeAndGivesItToWhatIsDrawnFromThenOn() {
        var host = page.eval("""
            (() => {
                const slider = { listeners: {}, addEventListener(type, listener) { this.listeners[type] = listener; },
                                 move(value) { this.value = value; this.listeners.input(); } };
                const label = {}, remembered = [];
                return { slider, label, remembered,
                         deps: { slider, label, initial: 0.5, remember: (size) => remembered.push(size) } };
            })()
            """);
        var control = call("createBodySizeControl", host.getMember("deps"));
        var slider = host.getMember("slider");
        var label = host.getMember("label");
        assertEquals(0.25, slider.getMember("min").asDouble());
        assertEquals(1.5, slider.getMember("max").asDouble());
        assertEquals(0.05, slider.getMember("step").asDouble());
        assertEquals(0.5, slider.getMember("value").asDouble());
        assertEquals("0.50x", label.getMember("textContent").asString());
        assertEquals(0.5, control.getMember("size").execute().asDouble());

        slider.getMember("move").execute("1.2");       // a range input's value is text
        assertEquals(1.2, control.getMember("size").execute().asDouble());
        assertEquals("1.20x", label.getMember("textContent").asString());
        assertEquals(1.2, host.getMember("remembered").getArrayElement(0).asDouble());
        assertEquals(1, host.getMember("remembered").getArraySize(), "nothing is stored until the slider moves");
    }

    @Test
    void theLeafOutlinesAreThoseOfTheFrameDrawnUnlessNoneIsOrTheStreamIsSilent() {
        var due = page.eval("""
            (view) => {
                const old = ['old'], newest = ['new'];
                const names = (list) => list === null ? null : list[0];
                return [
                    { from: { bubbles: old }, to: { bubbles: newest }, a: 0.5 },   // drawn between an old and a new frame
                    { from: { bubbles: newest }, to: { bubbles: newest }, a: 0 },  // the display has reached the new one
                    null,                                                          // nothing drawn yet
                    { from: null, to: null, a: 0 },                                // the frames' attachments dropped
                    { from: { bubbles: null }, to: { bubbles: null }, a: 0 }       // frames from before the first list
                ].map((carried) => names(view.outlinesDue(carried, newest, false))).concat(
                    names(view.outlinesDue({ from: { bubbles: old } }, newest, true)),
                    names(view.outlinesDue(null, null, false))).join();
            }
            """).execute(view);
        assertEquals("old,new,new,new,new,new,", due.asString());
    }

    @Test
    void aMeshGrowsByAtLeastDoubleAndStopsAtTheHardMaximum() {
        assertEquals(2500, call("instanceCapacity", 2500, 2500, 20000).asInt(), "they fit");
        assertEquals(5000, call("instanceCapacity", 2500, 2501, 20000).asInt());
        assertEquals(7500, call("instanceCapacity", 2500, 6000, 20000).asInt());
        assertEquals(20000, call("instanceCapacity", 7500, 18000, 20000).asInt());
        assertEquals(20000, call("instanceCapacity", 20000, 25000, 20000).asInt(), "no rebuild once at the maximum");
    }

    @Test
    void thePlainMeshIsUsedForManyOrSmallBodiesAndNotSwitchedToAndFro() {
        assertFalse(call("lowDetail", 2000, 100, false).asBoolean());
        assertTrue(call("lowDetail", 4001, 100, false).asBoolean(), "many");
        assertTrue(call("lowDetail", 2000, 4, false).asBoolean(), "small on screen");
        assertTrue(call("lowDetail", 3800, 100, true).asBoolean(), "still many");
        assertFalse(call("lowDetail", 3800, 100, false).asBoolean(), "the same count, coming from the other side");
        assertTrue(call("lowDetail", 2000, 5, true).asBoolean(), "still small");
        assertFalse(call("lowDetail", 2000, 5, false).asBoolean());
        assertFalse(call("lowDetail", 3000, 60, true).asBoolean(), "back to the full mesh");
        // a body 61 units long seen from 1921 units on a 900 pixel view with a 60 degree field of view
        assertEquals(24.7, call("projectedPixels", 61, 1921, 60, 900).asDouble(), 0.1);
    }

    @Test
    void theDefaultViewDrawsTheDetailedFish() {
        // The reset view on a 1024 world at the initial body size, a 60 degree field of view; a prey is 6 model units at
        // 0.02 / 2 of the world edge each. The default run has 1,929 prey.
        double size = view.getMember("BODY_SIZE").getMember("initial").asDouble();
        var reset = view.getMember("RESET_VIEW");
        double squared = 0;
        for (int i = 0; i < 3; i++) {
            double d = reset.getMember("position").getArrayElement(i).asDouble()
                       - reset.getMember("target").getArrayElement(i).asDouble();
            squared += d * d;
        }
        double length = 6 * 0.02 * 1024 / 2 * size;
        assertEquals(0.35, size);
        assertEquals(21.5, length, 0.01, "a prey in world units");
        double tall = call("projectedPixels", length, 1024 * Math.sqrt(squared), 60, 1000).asDouble();
        assertEquals(11.9, tall, 0.1, "pixels long in a window 1000 high");
        for (double pixels : new double[] { tall, tall / 2 }) {
            assertFalse(call("lowDetail", 1929, pixels, false).asBoolean(), "at " + pixels);
            assertFalse(call("lowDetail", 1929, pixels, true).asBoolean(), "also back from the plain mesh at " + pixels);
        }
    }

    @Test
    void drawingASpeciesUploadsOnlyTheDrawnSlotsAndNothingWhenThereAreNone() {
        var fakes = page.eval(FAKES).execute(view, 20000);
        var run = fakes.getMember("run");
        var none = run.execute(0, 100);
        assertEquals(0, none.getMember("count").asInt());
        assertEquals(0, none.getMember("uploads").asInt(), "an empty mesh sends nothing");
        var some = run.execute(40, 100);
        assertEquals(40, some.getMember("drawn").asInt());
        assertEquals(40, some.getMember("count").asInt());
        assertEquals("0,640", some.getMember("matrixRanges").asString(), "16 numbers for each drawn");
        assertEquals("0,120", some.getMember("swimRanges").asString(), "3 for each");
        assertEquals(2, some.getMember("uploads").asInt());
        assertEquals("high", some.getMember("geometry").asString());
        assertEquals("low", run.execute(40, 3).getMember("geometry").asString());
    }

    /*
     * The page's own motion module, a species mesh of the page's starting room, and frames of prey with ids first..last.
     * draw(now) is one render; it returns how many were drawn and the mesh's room.
     */
    private static final String BOUNDARY = """
        (view, motion) => {
            const attribute = (length) => ({ array: new Float32Array(length), clearUpdateRanges() {},
                                             addUpdateRange() {}, set needsUpdate(v) {} });
            const build = (species, capacity) => {
                species.mesh = { count: 0, instanceMatrix: attribute(16 * capacity), geometry: null };
                species.swim = attribute(3 * capacity);
                species.capacity = capacity;
            };
            const species = { type: 'PREY', capacity: 0, low: false, total: 0, geometries: {} };
            build(species, 2500);
            return {
                frame(first, last, now, tick) {
                    const entities = [];
                    for (let i = first; i <= last; i++) {
                        entities.push({ id: 'p' + i, x: i % 100, y: i % 7, z: 0, type: 'PREY' });
                    }
                    motion.frame(entities, now, tick);
                },
                draw(now) {
                    const drawn = view.drawSpecies(species, motion, now, 1, build, { pixels: 100 });
                    return { drawn, capacity: species.capacity, total: species.total };
                }
            };
        }
        """;

    private Value boundary() {
        var motion = page.module("predator-prey-grid-motion.js").getMember("createEntityMotion").execute();
        return page.eval(BOUNDARY).execute(view, motion);
    }

    /** A frame as full as the mesh, in which ten have gone and ten are new: the ten gone are still to be drawn. */
    @Test
    void thoseStillOnTheirWayOutAreDrawnWhenTheNewestFrameFillsTheMesh() {
        var run = boundary();
        for (int k = 0; k < 10; k++) {
            run.invokeMember("frame", 1, 2500, 1000 + 50 * k, 2 * k);
            run.invokeMember("draw", 1000 + 50 * k);
        }
        assertEquals(2500, run.invokeMember("draw", 1452).getMember("capacity").asInt(), "they fit so far");
        run.invokeMember("frame", 11, 2510, 1500, 20);
        var drawn = run.invokeMember("draw", 1501);
        assertEquals(2500, drawn.getMember("total").asInt());
        assertEquals(2510, drawn.getMember("drawn").asInt(), "the newest frame's and the ten on their way out");
        assertTrue(drawn.getMember("capacity").asInt() >= 2510, "the mesh grew for them");
        // The stream goes on: the display gets to the frame, the ten shrink away, and their instances go with them.
        int last = 2510, whileShrinking = 0;
        for (int now = 1516, k = 11; now <= 2300; now += 16) {
            if (now >= 1000 + 50 * k) {
                run.invokeMember("frame", 11, 2510, 1000 + 50 * k, 2 * k);
                k++;
            }
            int count = run.invokeMember("draw", now).getMember("drawn").asInt();
            assertTrue(count == 2500 || count == 2510 && last == 2510, "at " + now + ": " + count + " after " + last);
            if (count == 2510 && now > 1600) {
                whileShrinking++;
            }
            last = count;
        }
        assertEquals(2500, last, "gone");
        assertTrue(whileShrinking > 10, "drawn well after the display reached the frame: " + whileShrinking);
    }

    @Test
    void theMeshGrowsPastItsStartingRoom() {
        var run = boundary();
        run.invokeMember("frame", 1, 2600, 1000, 0);
        var drawn = run.invokeMember("draw", 1001);
        assertEquals(2600, drawn.getMember("drawn").asInt(), "all of them");
        assertEquals(5000, drawn.getMember("capacity").asInt());
    }

    @Test
    void drawingMoreEntitiesThanTheMeshHoldsGrowsItAndAboveTheMaximumCountsTheShortfall() {
        var fakes = page.eval(FAKES).execute(view, 1000);
        var run = fakes.getMember("run");
        var grown = run.execute(400, 100);
        assertEquals(500, grown.getMember("capacity").asInt());
        assertEquals(400, grown.getMember("drawn").asInt(), "all of them, on the frame that brought them");
        assertEquals(500, grown.getMember("asked").asInt(), "the motion is asked for no more than the mesh holds");
        var full = run.execute(1500, 100);
        assertEquals(1000, full.getMember("drawn").asInt());
        assertEquals(1500, full.getMember("total").asInt());
        run.execute(1500, 100);
        assertEquals(2, fakes.getMember("grown").getArraySize(), "one rebuild for each growth");
        var list = page.eval("(a) => [a]").execute(fakes.getMember("species"));
        assertEquals("Drawn 1000 of 1500 prey", call("shortfallText", list).asString());
        run.execute(900, 100);
        assertEquals("", call("shortfallText", list).asString());
        assertEquals("Drawn 2 of 3 prey; drawn 0 of 1 predators", call("shortfallText", page.eval(
            "[{ type: 'PREY', mesh: { count: 2 }, total: 3 }, { type: 'PREDATOR', mesh: { count: 0 }, total: 1 }]")).asString());
    }
}
