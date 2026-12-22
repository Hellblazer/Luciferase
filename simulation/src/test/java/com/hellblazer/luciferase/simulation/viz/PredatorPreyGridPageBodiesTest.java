/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The demo page's fish and shark bodies and their swimming shader (Luciferase-rfxk9):
 * {@code predator-prey-grid-bodies.js}, run under GraalJS ({@link PageScript}). The shader is text here; nothing in
 * these tests compiles it.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridPageBodiesTest {

    private static final String[] SPECIES = { "PREY", "PREDATOR", "DEFAULT" };

    private PageScript page;
    private Value module;

    @BeforeEach
    void open() {
        page = new PageScript();
        module = page.module("predator-prey-grid-bodies.js");
    }

    @AfterEach
    void close() {
        if (page != null) {
            page.close();
        }
    }

    private record Body(double[] positions, double[] normals, double[] colors, int[] indices, double length, double nose,
                        int bodyVertices) {}

    private Body body(String type) {
        var out = module.getMember("createBody").execute(type);
        var indices = doubles(out.getMember("indices"));
        var asInts = new int[indices.length];
        for (int i = 0; i < indices.length; i++) {
            asInts[i] = (int) indices[i];
        }
        return new Body(doubles(out.getMember("positions")), doubles(out.getMember("normals")),
                        doubles(out.getMember("colors")), asInts, out.getMember("length").asDouble(),
                        out.getMember("nose").asDouble(), out.getMember("bodyVertices").asInt());
    }

    private static double[] doubles(Value array) {
        var out = new double[(int) array.getArraySize()];
        for (int i = 0; i < out.length; i++) {
            out[i] = array.getArrayElement(i).asDouble();
        }
        return out;
    }

    @Test
    void eachBodyRunsNoseToTailAlongZWithUnitNormals() {
        for (var type : SPECIES) {
            var b = body(type);
            assertEquals(b.positions().length, b.normals().length, type);
            assertEquals(b.positions().length, b.colors().length, type);
            double front = -1e9, back = 1e9;
            for (int i = 0; i < b.positions().length; i += 3) {
                front = Math.max(front, b.positions()[i + 2]);
                back = Math.min(back, b.positions()[i + 2]);
                assertEquals(1, Math.hypot(Math.hypot(b.normals()[i], b.normals()[i + 1]), b.normals()[i + 2]), 1e-5,
                             type + " normal of vertex " + i / 3);
            }
            assertEquals(b.length() / 2, front, 1e-5, type + " nose");
            assertEquals(-b.length() / 2, back, 1e-5, type + " tail tip");
            assertEquals(b.length() / 2, b.nose(), 1e-9, type);
            for (int index : b.indices()) {
                assertTrue(index >= 0 && index < b.positions().length / 3, type + " index " + index);
            }
        }
    }

    @Test
    void theBodyIsClosedAndFacesOutward() {
        for (var type : SPECIES) {
            var b = body(type);
            var edges = new HashMap<Long, Integer>();
            double volume = 0;
            for (int f = 0; f < b.indices().length; f += 3) {
                int i = b.indices()[f], j = b.indices()[f + 1], k = b.indices()[f + 2];
                if (i >= b.bodyVertices() || j >= b.bodyVertices() || k >= b.bodyVertices()) {
                    continue;          // a fin or an eye
                }
                edges.merge((long) i << 32 | j, 1, Integer::sum);
                edges.merge((long) j << 32 | k, 1, Integer::sum);
                edges.merge((long) k << 32 | i, 1, Integer::sum);
                volume += signedVolume(b.positions(), i, j, k);
            }
            assertFalse(edges.isEmpty(), type);
            for (var edge : edges.entrySet()) {
                long reverse = (edge.getKey() << 32) | (edge.getKey() >>> 32);
                assertEquals(1, edge.getValue(), type + " edge used twice one way");
                assertEquals(1, edges.getOrDefault(reverse, 0), type + " a hole in the body");
            }
            assertTrue(volume > 0, type + " faces point inward: " + volume);
        }
    }

    private static double signedVolume(double[] p, int i, int j, int k) {
        double ax = p[3 * i], ay = p[3 * i + 1], az = p[3 * i + 2];
        double bx = p[3 * j], by = p[3 * j + 1], bz = p[3 * j + 2];
        double cx = p[3 * k], cy = p[3 * k + 1], cz = p[3 * k + 2];
        return (ax * (by * cz - bz * cy) - ay * (bx * cz - bz * cx) + az * (bx * cy - by * cx)) / 6;
    }

    @Test
    void theBackIsDarkerThanTheBelly() {
        for (var type : SPECIES) {
            var b = body(type);
            int top = 0, bottom = 0;
            for (int v = 0; v < b.bodyVertices(); v++) {
                if (b.positions()[3 * v + 1] > b.positions()[3 * top + 1]) {
                    top = v;
                }
                if (b.positions()[3 * v + 1] < b.positions()[3 * bottom + 1]) {
                    bottom = v;
                }
            }
            assertTrue(light(b.colors(), top) < 0.5 * light(b.colors(), bottom),
                       type + " back " + light(b.colors(), top) + " belly " + light(b.colors(), bottom));
        }
    }

    private static double light(double[] c, int v) {
        return 0.2126 * c[3 * v] + 0.7152 * c[3 * v + 1] + 0.0722 * c[3 * v + 2];
    }

    @Test
    void aSharkIsMuchLargerAndHeavierThanAFish() {
        var fish = body("PREY");
        var shark = body("PREDATOR");
        assertTrue(shark.length() >= 1.8 * fish.length(), "length " + shark.length() + " against " + fish.length());
        assertTrue(volume(shark) >= 5 * volume(fish), "volume " + volume(shark) + " against " + volume(fish));
    }

    private static double volume(Body b) {
        double volume = 0;
        for (int f = 0; f < b.indices().length; f += 3) {
            int i = b.indices()[f], j = b.indices()[f + 1], k = b.indices()[f + 2];
            if (i < b.bodyVertices() && j < b.bodyVertices() && k < b.bodyVertices()) {
                volume += signedVolume(b.positions(), i, j, k);
            }
        }
        return volume;
    }

    @Test
    void theLegendUsesTheBodiesColours() throws IOException {
        String html;
        try (var in = getClass().getResourceAsStream("/web/predator-prey-grid.html")) {
            html = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        for (var type : new String[] { "PREY", "PREDATOR" }) {
            var colours = module.getMember("BODIES").getMember(type).getMember("colours");
            var gradient = "linear-gradient(" + colours.getMember("back").asString() + ", "
                           + colours.getMember("flank").asString() + " 50%, " + colours.getMember("belly").asString() + ")";
            assertTrue(html.contains(gradient), type + " swatch: " + gradient);
        }
    }

    @Test
    void theSwimShaderAddsTheWaveToPositionAndNormal() {
        var source = "#include <common>\nvoid main() {\n#include <beginnormal_vertex>\n#include <begin_vertex>\n}\n";
        var out = module.getMember("swimShader").execute(source).asString();
        assertTrue(out.indexOf("attribute vec3 aSwim;") > out.indexOf("#include <common>"), out);
        assertTrue(out.indexOf("objectNormal.z -= swimAt(position.z).y * objectNormal.x;")
                   > out.indexOf("#include <beginnormal_vertex>"), out);
        assertTrue(out.indexOf("transformed.x += swimAt(position.z).x;") > out.indexOf("#include <begin_vertex>"), out);
        var missing = assertThrows(PolyglotException.class,
                                   () -> module.getMember("swimShader").execute("#include <common>\n"));
        assertTrue(missing.getMessage().contains("beginnormal_vertex"), missing.getMessage());
    }
}
