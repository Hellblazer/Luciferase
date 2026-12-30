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
package com.hellblazer.luciferase.lucien.occlusion;

import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.entity.EntityIDGenerator;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.FrustumIntersection;
import com.hellblazer.luciferase.lucien.Plane3D;
import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test suite for DSOC functionality integrated into spatial indices
 *
 * @author hal.hildebrand
 */
public class HierarchicalOcclusionCullerTest {
    
    private DSOCConfiguration config;
    private Octree<LongEntityID, String> octree;
    private EntityIDGenerator<LongEntityID> idGenerator;
    private Frustum3D frustum;
    
    @BeforeEach
    void setUp() {
        config = new DSOCConfiguration()
            .withEnabled(true)
            .withEnableHierarchicalOcclusion(true)
            .withAutoDynamicsEnabled(true);
        
        idGenerator = new SequentialLongIDGenerator();
        octree = new Octree<>(idGenerator);
        
        // Create a simple frustum
        frustum = createFrustum();
    }
    
    @Test
    void testBasicDSOCCulling() {
        // Enable DSOC on the octree
        octree.enableDSOC(config, 512, 512);
        
        // Add some entities to the octree
        LongEntityID id1 = idGenerator.generateID();
        LongEntityID id2 = idGenerator.generateID();
        LongEntityID id3 = idGenerator.generateID();
        
        octree.insert(id1, new Point3f(50, 50, 50), (byte) 10, "Entity1", null);
        octree.insert(id2, new Point3f(150, 150, 150), (byte) 10, "Entity2", null);
        octree.insert(id3, new Point3f(250, 250, 250), (byte) 10, "Entity3", null);
        
        // Set up camera
        Point3f cameraPos = new Point3f(0, 0, 0);
        float[] viewMatrix = createIdentityMatrix();
        float[] projMatrix = createOrthographicMatrix(-200, 200, -200, 200, 0.1f, 1000);
        
        octree.updateCamera(viewMatrix, projMatrix, cameraPos);
        
        // Perform frustum culling with DSOC
        List<FrustumIntersection<LongEntityID, String>> visible = 
            octree.frustumCullVisible(frustum, cameraPos);
        
        // Should have some visible entities
        assertNotNull(visible);
        assertTrue(visible.size() > 0);
        
        // Check DSOC statistics
        Map<String, Object> stats = octree.getDSOCStatistics();
        assertTrue((Boolean) stats.get("dsocEnabled"));
        assertEquals(0L, stats.get("currentFrame"));
    }
    
    @Test
    void testOcclusionWithLargeOccluder() {
        // the camera looks along +z; a 200 x 200 slab 300 units away shadows 233 units about the axis at 700 units
        var eye = new Point3f(500, 500, 100);
        var target = new Point3f(500, 500, 1000);
        var view = Frustum3D.createPerspective(eye, target, new Vector3f(0, 1, 0), (float) Math.toRadians(60), 1f, 1f,
                                               5000f);
        LongEntityID occluder = idGenerator.generateID();
        octree.insert(occluder, new Point3f(500, 500, 410), (byte) 10, "Occluder",
                      new EntityBounds(new Point3f(400, 400, 400), new Point3f(600, 600, 420)));
        LongEntityID hidden = idGenerator.generateID();
        octree.insert(hidden, new Point3f(500, 500, 800), (byte) 10, "Hidden", null);
        LongEntityID beside = idGenerator.generateID();
        octree.insert(beside, new Point3f(850, 500, 800), (byte) 10, "Beside the shadow", null);
        for (int i = 0; i < 50; i++) {
            // behind the camera: the index holds enough entities for DSOC to run
            octree.insert(idGenerator.generateID(), new Point3f(300 + i * 8, 500, 20), (byte) 10, "Behind", null);
        }
        var standard = octree.frustumCullVisible(view, eye).stream().map(FrustumIntersection::entityId)
                             .collect(java.util.stream.Collectors.toSet());
        assertEquals(Set.of(occluder, hidden, beside), standard, "all three are in the view volume");

        octree.enableDSOC(config, 512, 512);
        octree.forceZBufferActivation();
        octree.updateCamera(DsocOcclusionScene.viewMatrix(eye, target),
                            DsocOcclusionScene.perspective(60, 1f, 1f, 5000f), eye);
        var visible = octree.frustumCullVisible(view, eye).stream().map(FrustumIntersection::entityId)
                            .collect(java.util.stream.Collectors.toSet());

        assertEquals(Set.of(occluder, beside), visible, "the entity behind the slab is culled");
        assertEquals(1L, octree.getDSOCStatistics().get("entitiesOccluded"));
    }
    
    @Test
    void testStatisticsCollection() {
        // Enable DSOC on the octree
        octree.enableDSOC(config, 512, 512);
        
        // Add multiple entities
        for (int i = 0; i < 10; i++) {
            float x = 50 + i * 20;
            float y = 50 + i * 20;
            float z = 50 + i * 20;
            LongEntityID id = idGenerator.generateID();
            octree.insert(id, new Point3f(x, y, z), (byte) 10, "Entity" + i, null);
        }
        
        Point3f cameraPos = new Point3f(0, 0, 0);
        float[] viewMatrix = createIdentityMatrix();
        float[] projMatrix = createOrthographicMatrix(-300, 300, -300, 300, 0.1f, 1000);
        
        octree.updateCamera(viewMatrix, projMatrix, cameraPos);
        
        // Perform multiple frames
        for (int frame = 0; frame < 5; frame++) {
            octree.nextFrame();
            octree.frustumCullVisible(frustum, cameraPos);
        }
        
        Map<String, Object> stats = octree.getDSOCStatistics();
        assertEquals(5L, stats.get("currentFrame"));
        
        // Check totalEntities
        Object totalEntitiesObj = stats.get("totalEntities");
        assertNotNull(totalEntitiesObj, "totalEntities should not be null in stats");
        long totalEntities = ((Number) totalEntitiesObj).longValue();
        assertEquals(10L, totalEntities, "Expected 10 entities in statistics");
    }
    
    @Test
    void testResetStatistics() {
        // 100 entities behind 5 occluders: the first cull finds the occluders and allocates the Z-buffer, the second
        // tests nodes and entities against it
        var scene = new DsocOcclusionScene(DsocOcclusionScene.OCTREE, 100, 5, 20_261_220L);
        scene.index.enableDSOC(scene.config(), 512, 512);
        scene.applyCameraToIndex();
        for (int cull = 0; cull < 2; cull++) {
            scene.index.nextFrame();
            scene.index.frustumCullVisible(scene.frustum, scene.eye);
        }
        var counters = List.of("nodesTested", "entitiesTested", "entitiesVisible", "occludersRendered");
        var before = scene.index.getDSOCStatistics();
        for (var counter : counters) {
            assertTrue((Long) before.get(counter) > 0, counter + " counted by the DSOC cull: " + before);
        }

        scene.index.resetDSOCStatistics();

        var after = scene.index.getDSOCStatistics();
        for (var counter : counters) {
            assertEquals(0L, after.get(counter), counter);
        }
    }
    
    /**
     * H2: setClock before zBuffer allocation — the zBuffer created after setClock must use the
     * injected clock, not Clock.system().  Verified by observing that adaptResolution cooldown
     * is governed by the TestClock: advancing the TestClock by less than ADAPTATION_COOLDOWN_MS
     * (5000 ms) must keep the cooldown active, and advancing past it must allow adaptation.
     */
    /**
     * H2: setClock before zBuffer allocation — the zBuffer created after setClock must use the
     * injected clock, not Clock.system().  Verified by observing that adaptResolution cooldown
     * is governed by the TestClock: advancing the TestClock by less than ADAPTATION_COOLDOWN_MS
     * (5000 ms) must keep the cooldown active, and advancing past it must allow adaptation.
     * <p>
     * Uses upgrade params (high effectiveness, low memory pressure) for the first call because
     * forceActivate() supplies occluderCount=0 (density 0.0) which causes calculateOptimalDimensions
     * to produce MINIMAL — the lowest tier — so downgrade would be a no-op.  Upgrade params trigger
     * MINIMAL→SMALL which is a valid change.
     */
    @Test
    void testZBufferCreatedAfterSetClockUsesInjectedClock() {
        var culler = new HierarchicalOcclusionCuller<>(512, 512,
                new DSOCConfiguration().withEnabled(true));

        // zBuffer is null at this point; inject clock BEFORE activation
        var testClock = new TestClock(6000L); // start well past any 0-based cooldown
        culler.setClock(testClock);

        // Trigger lazy activation — zBuffer is created here and must receive the injected clock
        culler.forceActivate();
        assertNotNull(culler.getZBuffer(), "zBuffer must be non-null after forceActivate");

        // First adapt call: upgrade (MINIMAL→SMALL). Cooldown gate open (time=6000, lastAdapt=0).
        assertTrue(culler.getZBuffer().adaptResolution(0.9, 0.1),
                "First adaptResolution (upgrade) must succeed (no prior cooldown)");

        // Advance TestClock by 4999 ms — still inside 5000 ms cooldown
        testClock.advance(4999L);
        assertFalse(culler.getZBuffer().adaptResolution(0.9, 0.1),
                "adaptResolution must be blocked within cooldown window");

        // Advance 1 ms more — cooldown crossed; downgrade path (low-eff, high-mem): SMALL→MINIMAL
        testClock.advance(1L);
        assertTrue(culler.getZBuffer().adaptResolution(0.05, 0.8),
                "adaptResolution must succeed once cooldown expires; " +
                "failure means zBuffer uses Clock.system() instead of injected TestClock");
    }

    /**
     * Frame timing comes from the injected clock. The octree path cannot pin this: DsocController returns the
     * standard cull before beginFrame/endFrame run until a Z-buffer is activated, so no frame is recorded and
     * the statistics hold no avgFrameTimeMs. This test drives the culler's frame bracket directly and advances
     * the clock by a known interval inside each frame.
     */
    @Test
    void testFrameTimingIsDeterministicWithInjectedClock() {
        var culler = new HierarchicalOcclusionCuller<MortonKey, LongEntityID, String>(512, 512, config);
        var testClock = new TestClock(0L);
        culler.setClock(testClock);
        testClock.setNanos(1_000_000_000L); // a non-zero anchor: a wall-clock read would not match it

        float[] viewMatrix = createIdentityMatrix();
        float[] projMatrix = createOrthographicMatrix(-300, 300, -300, 300, 0.1f, 1000);
        int frames = 3;
        for (int f = 0; f < frames; f++) {
            culler.beginFrame(viewMatrix, projMatrix, frustum);
            testClock.advanceNanos(2_000_000L); // each frame takes exactly 2 ms
            culler.endFrame();
        }

        Map<String, Object> stats = culler.getStatistics();
        assertEquals((long) frames, ((Number) stats.get("frameCount")).longValue(), "all frames must be recorded");
        assertEquals(2.0, ((Number) stats.get("avgFrameTimeMs")).doubleValue(), 1e-9,
            "avgFrameTimeMs must be exactly the injected clock's 2 ms per frame; any other value means " +
            "System.nanoTime() is still in use");
    }

    // Helper methods

    private Frustum3D createFrustum() {
        // Create a simple frustum using createOrthographic
        Point3f cameraPos = new Point3f(100, 100, 0);
        Point3f lookAt = new Point3f(100, 100, 100);
        Vector3f up = new Vector3f(0, 1, 0);
        
        return Frustum3D.createOrthographic(cameraPos, lookAt, up, 
                                           0, 200,    // left, right
                                           0, 200,    // bottom, top
                                           0.1f, 500); // near, far
    }
    
    private float[] createIdentityMatrix() {
        float[] matrix = new float[16];
        for (int i = 0; i < 16; i++) {
            matrix[i] = (i % 5 == 0) ? 1.0f : 0.0f;
        }
        return matrix;
    }
    
    private float[] createOrthographicMatrix(float left, float right, float bottom, float top, 
                                             float near, float far) {
        float[] matrix = new float[16];
        Arrays.fill(matrix, 0.0f);
        
        matrix[0] = 2.0f / (right - left);
        matrix[5] = 2.0f / (top - bottom);
        matrix[10] = -2.0f / (far - near);
        matrix[12] = -(right + left) / (right - left);
        matrix[13] = -(top + bottom) / (top - bottom);
        matrix[14] = -(far + near) / (far - near);
        matrix[15] = 1.0f;
        
        return matrix;
    }
}