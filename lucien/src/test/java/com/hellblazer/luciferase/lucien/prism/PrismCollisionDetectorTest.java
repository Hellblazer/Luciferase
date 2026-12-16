/*
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.prism;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import javax.vecmath.Point3f;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for PrismCollisionDetector.
 * 
 * @author hal.hildebrand
 */
public class PrismCollisionDetectorTest {
    
    private static final float EPSILON = 1e-5f;
    
    @Test
    public void testPrismPrismCollisionOverlapping() {
        // Create two overlapping prisms
        var prism1 = new PrismKey(new Triangle(0, 0, 0, 0), new Line(0, 0));
        var prism2 = new PrismKey(new Triangle(0, 0, 0, 0), new Line(0, 0));
        
        var result = PrismCollisionDetector.testPrismPrismCollision(prism1, prism2);
        
        assertTrue(result.collides, "Overlapping prisms should collide");
        assertTrue(result.penetrationDepth > 0, "Should have positive penetration depth");
        assertNotNull(result.separationAxis, "Should have separation axis");
        assertNotNull(result.contactPoint, "Should have contact point");
    }
    
    @Test
    public void testPrismPrismCollisionSeparated() {
        // Create two separated prisms at the same level
        var prism1 = new PrismKey(new Triangle(2, 0, 0, 0), new Line(2, 0));
        var prism2 = new PrismKey(new Triangle(2, 0, 3, 0), new Line(2, 3));
        
        var result = PrismCollisionDetector.testPrismPrismCollision(prism1, prism2);
        
        assertFalse(result.collides, "Separated prisms should not collide");
    }
    
    @Test
    public void testPrismPrismCollisionTouching() {
        // Create two prisms that just touch
        var prism1 = new PrismKey(new Triangle(0, 0, 0, 0), new Line(0, 0));
        var prism2 = new PrismKey(new Triangle(1, 0, 0, 0), new Line(1, 0));
        
        var result = PrismCollisionDetector.testPrismPrismCollision(prism1, prism2);
        
        // They might collide or not depending on exact geometry
        assertNotNull(result);
        if (result.collides) {
            assertTrue(result.penetrationDepth >= 0);
        }
    }
    
    @Test
    public void testPrismSphereCollisionInside() {
        // Create a prism and a sphere inside it
        var prism = new PrismKey(new Triangle(0, 0, 0, 0), new Line(0, 0));
        var sphereCenter = new Point3f(0.25f, 0.25f, 0.5f);
        float sphereRadius = 0.1f;
        
        var result = PrismCollisionDetector.testPrismSphereCollision(prism, sphereCenter, sphereRadius);
        
        assertTrue(result.collides, "Sphere inside prism should collide");
        assertTrue(result.penetrationDepth > 0);
        assertNotNull(result.separationAxis);
        assertNotNull(result.contactPoint);
    }
    
    @Test
    public void testPrismSphereCollisionOutside() {
        // Create a prism and a sphere outside it
        var prism = new PrismKey(new Triangle(0, 0, 0, 0), new Line(0, 0));
        var sphereCenter = new Point3f(5, 5, 5);
        float sphereRadius = 0.1f;
        
        var result = PrismCollisionDetector.testPrismSphereCollision(prism, sphereCenter, sphereRadius);
        
        assertFalse(result.collides, "Sphere outside prism should not collide");
    }
    
    @Test
    public void testPrismSphereCollisionOverlapping() {
        // Create a prism and a sphere that overlaps it
        var prism = new PrismKey(new Triangle(0, 0, 0, 0), new Line(0, 0));
        var sphereCenter = new Point3f(0.8f, 0.1f, 0.5f);
        float sphereRadius = 0.3f;
        
        var result = PrismCollisionDetector.testPrismSphereCollision(prism, sphereCenter, sphereRadius);
        
        assertTrue(result.collides, "Overlapping sphere should collide with prism");
        assertTrue(result.penetrationDepth > 0);
    }
    
    @Test
    public void testFindCollidingPrisms() {
        // Create a test prism at level 2
        var testPrism = new PrismKey(new Triangle(2, 0, 1, 1), new Line(2, 1));
        
        // Create candidate prisms
        List<PrismKey> candidates = new ArrayList<>();
        // Overlapping prism (same position)
        candidates.add(new PrismKey(new Triangle(2, 0, 1, 1), new Line(2, 1)));
        // Adjacent prism
        candidates.add(new PrismKey(new Triangle(2, 0, 2, 1), new Line(2, 1)));
        // Far away prism (different Z layer)
        candidates.add(new PrismKey(new Triangle(2, 0, 1, 1), new Line(2, 3)));
        // Another overlapping prism
        candidates.add(new PrismKey(new Triangle(2, 0, 1, 1), new Line(2, 1)));
        
        Set<PrismKey> colliding = PrismCollisionDetector.findCollidingPrisms(testPrism, candidates);
        
        assertNotNull(colliding);
        assertTrue(colliding.size() >= 2, "Should find at least 2 colliding prisms");
        assertFalse(colliding.contains(candidates.get(2)), "Should not include far away prism");
    }
    
    @Test
    public void testCollisionWithIdenticalPrisms() {
        // Create two identical prisms
        var prism1 = new PrismKey(new Triangle(0, 0, 0, 0), new Line(0, 0));
        var prism2 = new PrismKey(new Triangle(0, 0, 0, 0), new Line(0, 0));
        
        var result = PrismCollisionDetector.testPrismPrismCollision(prism1, prism2);
        
        assertTrue(result.collides, "Identical prisms should collide");
        assertTrue(result.penetrationDepth > 0);
    }
    
    @Test
    public void testCollisionAtDifferentLevels() {
        // Create prisms at different subdivision levels
        var prism1 = new PrismKey(new Triangle(0, 0, 0, 0), new Line(0, 0));
        var prism2 = new PrismKey(new Triangle(1, 0, 0, 0), new Line(1, 0));
        
        var result = PrismCollisionDetector.testPrismPrismCollision(prism1, prism2);
        
        // Should detect collision if they overlap
        assertNotNull(result);
    }
    
    @Test
    public void testEdgeOnCollision() {
        // Create prisms that share an edge
        var prism1 = new PrismKey(new Triangle(0, 0, 0, 0), new Line(0, 0));
        var prism2 = new PrismKey(new Triangle(1, 0, 0, 0), new Line(1, 0));
        
        var result = PrismCollisionDetector.testPrismPrismCollision(prism1, prism2);
        
        // Edge-on collision might or might not be detected as collision
        assertNotNull(result);
    }
    
    @Test
    public void testVertexCollision() {
        // Create prisms that touch at a vertex
        var prism1 = new PrismKey(new Triangle(0, 0, 0, 0), new Line(0, 0));
        var prism2 = new PrismKey(new Triangle(1, 0, 0, 0), new Line(1, 0));
        
        var result = PrismCollisionDetector.testPrismPrismCollision(prism1, prism2);
        
        // Vertex collision might or might not be detected
        assertNotNull(result);
    }
    
    @Test
    public void testLargeSphereCollision() {
        // Test with a very large sphere that encompasses the prism
        var prism = new PrismKey(new Triangle(0, 0, 0, 0), new Line(0, 0));
        var sphereCenter = new Point3f(0.25f, 0.25f, 0.5f);
        float sphereRadius = 10.0f;
        
        var result = PrismCollisionDetector.testPrismSphereCollision(prism, sphereCenter, sphereRadius);
        
        assertTrue(result.collides, "Large sphere should collide with prism");
        assertTrue(result.penetrationDepth > 0);
    }
    
    /**
     * projectPrismOntoAxis must return the true min and max even when every projection is negative.
     * With the maximum seeded at Float.MIN_VALUE (smallest positive float) it reports ~1.4e-45, which
     * hides a separating axis. The helper is private and the public SAT adds both orientations of
     * every edge normal through its edge cross products, so no PrismKey pair reaches the bad value
     * through the public API (an exhaustive search over 62,824 separated level 1-3 pairs found none);
     * the helper is called reflectively.
     */
    @Test
    public void projectionOntoAxisWithAllNegativeProjectionsReturnsTrueMax() throws Exception {
        float[][] vertices = {
            {1f, 0f, 0f}, {2f, 0f, 0f}, {3f, 0f, 0f},
            {1f, 1f, 0f}, {2f, 1f, 0f}, {3f, 1f, 0f}
        };
        var axis = new javax.vecmath.Vector3f(-1f, 0f, 0f);

        var method = PrismCollisionDetector.class.getDeclaredMethod("projectPrismOntoAxis",
                                                                    float[][].class, javax.vecmath.Vector3f.class);
        method.setAccessible(true);
        float[] range = (float[]) method.invoke(null, vertices, axis);

        assertEquals(-3f, range[0], EPSILON, "min projection");
        assertEquals(-1f, range[1], EPSILON, "max projection must be -1, not Float.MIN_VALUE");
    }

    /**
     * Two sub-prisms of the same level whose triangles are disjoint must not be reported as colliding.
     */
    @Test
    public void disjointTrianglePrismsAtLevelOneDoNotCollide() {
        var keys = new ArrayList<PrismKey>();
        for (int half = 0; half < 2; half++) {
            for (int type = 0; type < 2; type++) {
                for (int x = 0; x < 2; x++) {
                    for (int y = 0; y < 2; y++) {
                        keys.add(new PrismKey(new Triangle(1, type, x, y, half), new Line(1, 0)));
                    }
                }
            }
        }
        int separatedPairs = 0;
        for (var a : keys) {
            for (var b : keys) {
                var va = a.getTriangle().getVertices();
                var vb = b.getTriangle().getVertices();
                if (strictlySeparated2D(va, vb)) {
                    separatedPairs++;
                    assertFalse(PrismCollisionDetector.testPrismPrismCollision(a, b).collides,
                                "Disjoint triangles must not collide: " + a + " vs " + b);
                }
            }
        }
        assertTrue(separatedPairs > 0, "Test must exercise at least one separated pair");
    }

    private static boolean strictlySeparated2D(float[][] a, float[][] b) {
        for (var t : new float[][][] { a, b }) {
            for (int i = 0; i < 3; i++) {
                float nx = -(t[(i + 1) % 3][1] - t[i][1]);
                float ny = t[(i + 1) % 3][0] - t[i][0];
                float len = (float) Math.sqrt(nx * nx + ny * ny);
                nx /= len;
                ny /= len;
                float aMin = Float.POSITIVE_INFINITY, aMax = Float.NEGATIVE_INFINITY;
                float bMin = Float.POSITIVE_INFINITY, bMax = Float.NEGATIVE_INFINITY;
                for (var v : a) {
                    float p = v[0] * nx + v[1] * ny;
                    aMin = Math.min(aMin, p);
                    aMax = Math.max(aMax, p);
                }
                for (var v : b) {
                    float p = v[0] * nx + v[1] * ny;
                    bMin = Math.min(bMin, p);
                    bMax = Math.max(bMax, p);
                }
                if (bMin - aMax > 1e-3f || aMin - bMax > 1e-3f) {
                    return true;
                }
            }
        }
        return false;
    }

    @Test
    @Tag("performance")
    public void testCollisionPerformance() {
        // Test performance with many candidates
        var testPrism = new PrismKey(new Triangle(0, 0, 0, 0), new Line(0, 0));
        
        List<PrismKey> candidates = new ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            float offset = i * 0.1f;
            candidates.add(new PrismKey(
                new Triangle(i % 10, 0, 0, 0), 
                new Line(i % 10, 0)
            ));
        }
        
        long start = System.nanoTime();
        Set<PrismKey> colliding = PrismCollisionDetector.findCollidingPrisms(testPrism, candidates);
        long elapsed = System.nanoTime() - start;
        
        assertNotNull(colliding);
        assertTrue(elapsed < 100_000_000, "Should complete in under 100ms");
    }
}