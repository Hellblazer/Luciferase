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
        return body(type, "high");
    }

    private Body body(String type, String detail) {
        var out = module.getMember("createBody").execute(type, detail);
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

    @Test
    void thePlainMeshIsAQuarterOfTheTrianglesInTheSameShapeAndStillClosed() {
        for (var type : SPECIES) {
            var full = body(type);
            var out = module.getMember("createBody").execute(type, "low");
            var positions = doubles(out.getMember("positions"));
            var indices = doubles(out.getMember("indices"));
            assertTrue(indices.length / 3 <= 70, type + " triangles " + indices.length / 3);
            assertTrue(indices.length < 0.25 * full.indices().length, type + " against " + full.indices().length / 3);
            double front = -1e9, back = 1e9;
            for (int i = 2; i < positions.length; i += 3) {
                front = Math.max(front, positions[i]);
                back = Math.min(back, positions[i]);
            }
            assertEquals(full.length() / 2, front, 1e-5, type + " nose");
            assertEquals(-full.length() / 2, back, 1e-5, type + " tail tip");
            int bodyVertices = out.getMember("bodyVertices").asInt();
            var edges = new HashMap<Long, Integer>();
            for (int f = 0; f < indices.length; f += 3) {
                int i = (int) indices[f], j = (int) indices[f + 1], k = (int) indices[f + 2];
                if (i < bodyVertices && j < bodyVertices && k < bodyVertices) {
                    edges.merge((long) i << 32 | j, 1, Integer::sum);
                    edges.merge((long) j << 32 | k, 1, Integer::sum);
                    edges.merge((long) k << 32 | i, 1, Integer::sum);
                }
            }
            for (var edge : edges.keySet()) {
                assertEquals(1, edges.getOrDefault((edge << 32) | (edge >>> 32), 0), type + " a hole in the body");
            }
        }
    }

    @Test
    void thePectoralFinsAreNoPalerThanTheFlank() {
        for (var type : new String[] { "PREY", "PREDATOR" }) {
            for (var detail : new String[] { "high", "low" }) {
                var b = body(type, detail);
                var flank = doubles(module.getMember("linearRgb")
                                          .execute(module.getMember("BODIES").getMember(type).getMember("colours")
                                                         .getMember("flank")));
                double limit = light(flank, 0) + 1e-6;
                int checked = 0;
                for (int v = b.bodyVertices(); v < b.positions().length / 3; v++) {
                    // the pectorals stand out to the sides: every other fin is thin about the middle plane
                    if (Math.abs(b.positions()[3 * v]) < 0.05 * b.length()) {
                        continue;
                    }
                    assertTrue(light(b.colors(), v) <= limit, type + " " + detail + " pectoral vertex " + v + " is as light as "
                                                              + light(b.colors(), v) + ", the flank " + (limit - 1e-6));
                    checked++;
                }
                assertTrue(checked >= 6, type + " " + detail + " pectoral vertices: " + checked);
            }
        }
    }

    @Test
    void aFinHasThicknessAtItsRootAndTheColourOfTheBodyThere() {
        for (var type : new String[] { "PREY", "PREDATOR" }) {
            var b = body(type);
            double length = b.length();
            double top = 0;
            for (int v = 0; v < b.bodyVertices(); v++) {
                top = Math.max(top, b.positions()[3 * v + 1]);
            }
            var back = module.getMember("linearRgb")
                             .execute(module.getMember("BODIES").getMember(type).getMember("colours").getMember("back"));
            double widest = 0, tip = 0;
            boolean rootInTheBacksColour = false;
            for (int v = b.bodyVertices(); v < b.positions().length / 3; v++) {
                double x = b.positions()[3 * v], y = b.positions()[3 * v + 1], z = b.positions()[3 * v + 2];
                // the dorsal fin: above the body's top or rooted just inside it, ahead of the tail
                if (Math.abs(x) < 0.05 * length && y > 0.6 * top && z > -0.25 * length) {
                    widest = Math.max(widest, Math.abs(x));
                    tip = Math.max(tip, y);
                    boolean same = true;
                    for (int c = 0; c < 3; c++) {
                        same &= Math.abs(b.colors()[3 * v + c] - back.getArrayElement(c).asDouble()) < 1e-3;
                    }
                    rootInTheBacksColour |= same && Math.abs(x) > 0.005 * length;
                }
            }
            assertTrue(widest > 0.008 * length, type + " dorsal half thickness " + widest / length);
            assertTrue(tip > top + 0.05 * length, type + " dorsal stands above the back: " + (tip - top) / length);
            assertTrue(rootInTheBacksColour, type + " a root in the colour of the back");
        }
    }

    /*
     * The shader's own wave, run as JavaScript: the text of swimAt and of the two statements that use it, taken from what
     * swimShader returns, with GLSL's declarations and vectors rewritten.
     */
    private static final String RUN_WAVE = """
        (shader, uBody, uWave, aSwim) => {
            const start = shader.indexOf('vec2 swimAt(float z) {'), end = shader.indexOf('\\n}', start);
            const body = shader.slice(start + 'vec2 swimAt(float z) {'.length, end)
                .replace(/\\bfloat /g, 'let ').replace(/return vec2\\(([^;]*)\\);/, 'return [$1];');
            const line = (name) => shader.split('\\n').find((l) => l.startsWith(name))
                .replace('swimAt(position.z).y', 'swimAt(position.z)[1]')
                .replace('swimAt(position.z).x', 'swimAt(position.z)[0]');
            return new Function('uBody', 'uWave', 'aSwim', `
                const { sin, cos, pow, max } = Math, clamp = (v, lo, hi) => Math.min(hi, Math.max(lo, v));
                function swimAt(z) {${body}}
                return {
                    offset: (z) => swimAt(z)[0],
                    deform: (position, objectNormal) => {
                        const transformed = { ...position };
                        ${line('objectNormal.z -=')}
                        ${line('transformed.x +=')}
                        return { position: transformed, normal: objectNormal };
                    }
                };`)(uBody, uWave, aSwim);
        }
        """;

    @Test
    void theWaveMovesPointsSidewaysAndTurnsTheirNormalsToMatch() {
        var source = "#include <common>\nvoid main() {\n#include <beginnormal_vertex>\n#include <begin_vertex>\n}\n";
        var shader = module.getMember("swimShader").execute(source).asString();
        var run = page.eval(RUN_WAVE);
        for (var type : new String[] { "PREY", "PREDATOR" }) {
            var wave = module.getMember("BODIES").getMember(type).getMember("wave");
            var b = body(type);
            var fish = run.execute(shader, page.eval("({ x: " + b.nose() + ", y: " + b.length() + " })"),
                                   page.eval("({ x: " + wave.getMember("number") + ", y: " + wave.getMember("head")
                                             + ", z: " + wave.getMember("power") + " })"),
                                   page.eval("({ x: 1.1, y: 0.08, z: 0.15 })"));
            double moved = 0;
            // A surface given as x(y, z) = 0.4 y + 0.3 z: tangents (0.4, 1, 0) and (0.3, 0, 1), normal (1, -0.4, -0.3).
            for (double z = -0.45 * b.length(); z < 0.45 * b.length(); z += 0.07 * b.length()) {
                double h = 1e-5 * b.length();
                double slope = (fish.getMember("offset").execute(z + h).asDouble()
                                - fish.getMember("offset").execute(z - h).asDouble()) / (2 * h);
                var out = fish.getMember("deform").execute(page.eval("({ x: 0.5, y: 0.2, z: " + z + " })"),
                                                           page.eval("({ x: 1, y: -0.4, z: -0.3 })"));
                var n = out.getMember("normal");
                double nx = n.getMember("x").asDouble(), ny = n.getMember("y").asDouble(), nz = n.getMember("z").asDouble();
                // the tangents after x has been moved by offset(z)
                assertEquals(0, nx * 0.4 + ny, 1e-4, type + " across y at " + z);
                assertEquals(0, nx * (0.3 + slope) + nz, 1e-3, type + " along z at " + z + ", slope " + slope);
                double offset = fish.getMember("offset").execute(z).asDouble();
                assertEquals(0.5 + offset, out.getMember("position").getMember("x").asDouble(), 1e-12);
                moved = Math.max(moved, Math.abs(offset));
            }
            assertTrue(moved > 0.02 * b.length(), type + " the wave moves it: " + moved);
        }
    }

    @Test
    void aShaderWithoutAChunkIsLeftAsItIsAndReportedOnce() {
        var result = page.eval("""
            (createSwimPatch) => {
                const warnings = [];
                const apply = createSwimPatch((error) => warnings.push(String(error.message)));
                const odd = { uniforms: {}, vertexShader: '#include <common>\\nvoid main() {}' };
                const first = apply(odd, { uBody: 1 }), second = apply(odd, { uBody: 1 });
                const good = { uniforms: { kept: 2 },
                               vertexShader: '#include <common>\\n#include <beginnormal_vertex>\\n#include <begin_vertex>' };
                const third = apply(good, { uBody: 1 });
                return { first, second, third, warnings: warnings.length, about: warnings[0],
                         odd: odd.vertexShader, oddUniforms: Object.keys(odd.uniforms).length,
                         patched: good.vertexShader.includes('swimAt'), uniforms: Object.keys(good.uniforms).join() };
            }
            """).execute(module.getMember("createSwimPatch"));
        assertFalse(result.getMember("first").asBoolean());
        assertFalse(result.getMember("second").asBoolean());
        assertEquals(1, result.getMember("warnings").asInt(), "reported once");
        assertTrue(result.getMember("about").asString().contains("beginnormal_vertex"));
        assertEquals("#include <common>\nvoid main() {}", result.getMember("odd").asString(), "left as it was");
        assertEquals(0, result.getMember("oddUniforms").asInt());
        assertTrue(result.getMember("third").asBoolean());
        assertTrue(result.getMember("patched").asBoolean());
        assertEquals("kept,uBody", result.getMember("uniforms").asString());
    }
}
