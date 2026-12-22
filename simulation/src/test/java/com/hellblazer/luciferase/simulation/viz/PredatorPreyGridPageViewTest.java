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
        assertEquals(1, call("readBodySize", "", null).asDouble());
        assertEquals(0.5, call("readBodySize", "", "0.5").asDouble());
        assertEquals(0.33, call("readBodySize", "?bodySize=0.33", "0.5").asDouble(), "the address wins");
        assertEquals(0.4, call("readBodySize", "?a=1&bodySize=0.4&b=2", null).asDouble());
        assertEquals(0.25, call("readBodySize", "?bodySize=0.01", null).asDouble());
        assertEquals(1.5, call("readBodySize", "", "9").asDouble());
        for (var junk : new String[] { "?bodySize=", "?bodySize=big", "?bodySize=-1" }) {
            assertEquals(1, call("readBodySize", junk, "0.5").asDouble(), junk);
        }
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
        assertTrue(call("lowDetail", 2000, 25, false).asBoolean(), "small on screen");
        assertTrue(call("lowDetail", 3800, 100, true).asBoolean(), "still many");
        assertFalse(call("lowDetail", 3800, 100, false).asBoolean(), "the same count, coming from the other side");
        assertTrue(call("lowDetail", 2000, 44, true).asBoolean(), "still small");
        assertFalse(call("lowDetail", 2000, 44, false).asBoolean());
        assertFalse(call("lowDetail", 3000, 60, true).asBoolean(), "back to the full mesh");
        // a body 61 units long seen from 1921 units on a 900 pixel view with a 60 degree field of view
        assertEquals(24.7, call("projectedPixels", 61, 1921, 60, 900).asDouble(), 0.1);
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
        assertEquals("low", run.execute(40, 10).getMember("geometry").asString());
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
