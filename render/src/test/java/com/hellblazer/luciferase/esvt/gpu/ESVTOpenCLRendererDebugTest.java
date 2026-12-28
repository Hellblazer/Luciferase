/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.esvt.gpu;

import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.traversal.ESVTRay;
import com.hellblazer.luciferase.esvt.traversal.ESVTTraversal;
import com.hellblazer.luciferase.esvt.traversal.MollerTrumboreIntersection;
import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Debug test to examine GPU rendering pipeline output directly without UI.
 * Helps diagnose the black screen / peachy color issues.
 *
 * <p>The CPU traversal of the same tree and camera runs in every build. The renders need a device:
 * RUN_GPU_TESTS=true mvn test -Dtest=ESVTOpenCLRendererDebugTest
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class ESVTOpenCLRendererDebugTest {

    private static final int   WIDTH         = 64;
    private static final int   HEIGHT        = 64;
    private static final float FIELD_OF_VIEW = 60.0f;

    /** The centroid of the type 0 root tetrahedron. */
    private static final Vector3f CENTROID = new Vector3f(0.75f, 0.25f, 0.5f);

    private ESVTOpenCLRenderer renderer;
    private ESVTData           testData;

    /** How many of a view's pixels hit the tree and how many show the background. */
    private record Coverage(int hits, int misses) {
    }

    @BeforeAll
    void setup() {
        // Build simple ESVT data - a few points inside the S0 tetrahedron
        testData = buildSimpleESVT();
    }

    @AfterAll
    void teardown() {
        if (renderer != null) {
            renderer.close();
        }
    }

    @Test
    @DisplayName("Trace single ray through intersection logic")
    void testSingleRayTrace() {
        // Type 0 is x >= z >= y inside the unit cube. From (2.25, 1.0, 0.5) towards the centroid the ray enters through
        // the x = 1 face (opposite v0) at 5/6 of the way to the centroid and leaves through x = z (opposite v1) at 7/6
        var origin = new Point3f(2.25f, 1.0f, 0.5f);
        var toCentroid = new Vector3f(CENTROID.x - origin.x, CENTROID.y - origin.y, CENTROID.z - origin.z);
        var distance = toCentroid.length();
        toCentroid.normalize();
        var result = new MollerTrumboreIntersection.TetrahedronResult();

        assertTrue(MollerTrumboreIntersection.create()
                                             .intersectTetrahedron(origin, toCentroid, new Point3f(0, 0, 0),
                                                                   new Point3f(1, 0, 0), new Point3f(1, 0, 1),
                                                                   new Point3f(1, 1, 1), result));

        assertEquals(0, result.entryFace);
        assertEquals(1, result.exitFace);
        assertEquals(distance * 5 / 6, result.tEntry, 1e-5f);
        assertEquals(distance * 7 / 6, result.tExit, 1e-5f);
    }

    @Test
    @DisplayName("The diagnostic cameras see the tree on the CPU traversal")
    void testDiagnosticCamerasSeeTheTree() {
        for (int i = 0; i < 8; i++) {
            var view = cpuCoverage(orbitCamera(i), CENTROID);
            assertTrue(view.hits() > 0, "Angle " + i + " sees none of the tree: " + view);
            assertTrue(view.misses() > 0, "Angle " + i + " is all tree: " + view);
        }
    }

    @Test
    @DisplayName("Render from diagnostic camera and analyze output")
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true")
    void testDiagnosticCameraRender() {
        // Use the same camera setup as the diagnostic mode in ESVTInspectorApp
        assertRenderAgreesWithCpu(orbitCamera(0), CENTROID);
    }

    @Test
    @DisplayName("Render from inside tetrahedron")
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true")
    void testRenderFromInside() {
        // Camera at the centroid, looking toward the v3 direction
        assertRenderAgreesWithCpu(CENTROID, new Vector3f(1.0f, 0.5f, 0.5f));
    }

    @Test
    @DisplayName("Render from multiple angles")
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true")
    void testMultipleAngles() {
        for (int i = 0; i < 8; i++) {
            assertRenderAgreesWithCpu(orbitCamera(i), CENTROID);
        }
    }

    /** Camera {@code step} of eight on a circle of radius 1.5 around the centroid, raised by half the radius. */
    private Vector3f orbitCamera(int step) {
        var angle = 2 * Math.PI * step / 8;
        var radius = 1.5f;
        return new Vector3f(CENTROID.x + radius * (float) Math.cos(angle), CENTROID.y + radius * 0.5f,
                            CENTROID.z + radius * (float) Math.sin(angle));
    }

    /** Whether a view holds tree, and whether it holds background, must be the same on the device as on the CPU. */
    private void assertRenderAgreesWithCpu(Vector3f cameraPos, Vector3f lookAt) {
        if (renderer == null) {
            Assumptions.assumeTrue(ESVTOpenCLRenderer.isOpenCLAvailable(), "OpenCL not available");
            renderer = new ESVTOpenCLRenderer(WIDTH, HEIGHT);
            renderer.initialize();
            renderer.uploadData(testData);
        }
        renderer.renderFrame(cameraPos, lookAt, FIELD_OF_VIEW);
        var device = coverage(renderer.getOutputImage());
        var cpu = cpuCoverage(cameraPos, lookAt);

        assertEquals(cpu.hits() > 0, device.hits() > 0, "tree in view: CPU " + cpu + ", device " + device);
        assertEquals(cpu.misses() > 0, device.misses() > 0, "background in view: CPU " + cpu + ", device " + device);
    }

    private Coverage coverage(ByteBuffer output) {
        output.rewind();
        int misses = 0;
        for (int i = 0; i < WIDTH * HEIGHT; i++) {
            int r = output.get() & 0xFF;
            int g = output.get() & 0xFF;
            int b = output.get() & 0xFF;
            output.get();
            // The renderer's background colour
            if (r == 20 && g == 20 && b == 30) {
                misses++;
            }
        }
        return new Coverage(WIDTH * HEIGHT - misses, misses);
    }

    /** A pinhole camera with +y up, one CPU ray through the middle of each pixel. */
    private Coverage cpuCoverage(Vector3f cameraPos, Vector3f lookAt) {
        var forward = new Vector3f();
        forward.sub(lookAt, cameraPos);
        forward.normalize();
        var right = new Vector3f();
        right.cross(forward, new Vector3f(0, 1, 0));
        right.normalize();
        var up = new Vector3f();
        up.cross(right, forward);

        var halfExtent = (float) Math.tan(Math.toRadians(FIELD_OF_VIEW / 2));
        var traversal = new ESVTTraversal();
        int hits = 0;
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                var across = (2 * (x + 0.5f) / WIDTH - 1) * halfExtent;
                var upward = (1 - 2 * (y + 0.5f) / HEIGHT) * halfExtent;
                var direction = new Vector3f(forward);
                direction.scaleAdd(across, right, direction);
                direction.scaleAdd(upward, up, direction);
                direction.normalize();
                var ray = new ESVTRay(new Point3f(cameraPos), direction);
                if (traversal.castRay(ray, testData.nodes(), testData.contours(), testData.farPointers(), 0).hit) {
                    hits++;
                }
            }
        }
        return new Coverage(hits, WIDTH * HEIGHT - hits);
    }

    private ESVTData buildSimpleESVT() {
        var tetree = new Tetree<>(new SequentialLongIDGenerator());
        var builder = new ESVTBuilder();

        // Insert a few points to create a simple tree
        // Using positions that should be inside the S0 tetrahedron
        float scale = Constants.lengthAtLevel((byte) 0);

        // Insert at centroid-ish positions at low depth
        tetree.insert(new Point3f(0.5f * scale, 0.2f * scale, 0.3f * scale), (byte) 2, "p1");
        tetree.insert(new Point3f(0.6f * scale, 0.1f * scale, 0.4f * scale), (byte) 2, "p2");
        tetree.insert(new Point3f(0.7f * scale, 0.15f * scale, 0.35f * scale), (byte) 2, "p3");

        return builder.build(tetree);
    }
}
