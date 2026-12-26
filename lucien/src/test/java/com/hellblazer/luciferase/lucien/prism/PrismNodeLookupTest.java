// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.prism;

import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.SpatialNodeImpl;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.occlusion.DSOCConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.Random;
import java.util.concurrent.ConcurrentNavigableMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A prism key has no ranges, so the standard cull, the occlusion cull and a region query of a {@link Prism} walk every
 * node. What they read of a node on that walk is counted here: no lookup of the node by its key, one test of its cell,
 * and for a node whose cell the frustum misses the union of its boxes that the node keeps.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class PrismNodeLookupTest {

    /** The entities are in [0, SPAN) along each axis, inside the index's world of 65536. */
    private static final float SPAN  = 60_000;
    /** The level of cells 2048 wide. */
    private static final byte  LEVEL = 5;

    private final AtomicInteger lookups    = new AtomicInteger();
    private final AtomicInteger cellTests  = new AtomicInteger();
    private final AtomicInteger boundsRead = new AtomicInteger();

    @Test
    void theStandardCullLooksNoNodeUpByKey() {
        var index = filled(false);
        var eye = new Point3f(100, 100, 1);
        reset();

        assertTrue(index.frustumCullVisible(wide(eye), eye).size() > 100, "entities in view");

        assertEquals(0, lookups.get(), "nodes looked up by key");
    }

    @Test
    void theStandardCullTestsEachCellOnce() {
        var index = filled(false);
        var eye = new Point3f(100, 100, 1);
        var nodes = (int) index.nodes().count();
        reset();

        assertTrue(index.frustumCullVisible(wide(eye), eye).size() > 100, "entities in view");

        assertEquals(nodes, cellTests.get(), "cell tests of " + nodes + " nodes");
    }

    @Test
    void aRegionQueryLooksNoNodeUpByKey() {
        var index = filled(false);
        var region = new Spatial.Cube(1_000, 1_000, 1_000, 30_000);
        reset();

        assertTrue(index.bounding(region).count() > 10, "nodes that meet the region");
        assertTrue(index.boundedBy(region).count() > 10, "nodes inside the region");

        assertEquals(0, lookups.get(), "nodes looked up by key");
    }

    /** The occlusion cull walks the same nodes, and like the standard one takes them as it finds them. */
    @Test
    void theOcclusionCullLooksNoNodeUpByKeyAndTestsEachCellOnce() {
        var index = filled(true);
        var eye = new Point3f(100, 100, 1);
        var frustum = wide(eye);
        index.enableDSOC(DSOCConfiguration.defaultConfig().withEnabled(true).withEnableHierarchicalOcclusion(true), 256,
                         256);
        index.updateCamera(identity(), identity(), eye);
        index.forceZBufferActivation();
        var nodes = (int) index.nodes().count();
        // the first occlusion cull also times the standard cull against itself (the auto-disable's sample)
        index.frustumCullVisible(frustum, eye);
        reset();

        assertTrue(index.frustumCullVisible(frustum, eye).size() > 100, "entities in view");

        assertEquals(0, lookups.get(), "nodes looked up by key");
        assertEquals(nodes, cellTests.get(), "cell tests of " + nodes + " nodes");
        assertTrue(((Number) index.getDSOCStatistics().get("nodesTested")).longValue() > 0, "the occlusion cull ran");
    }

    /**
     * The second cull of an unchanged index takes each rejected node's kept union, and reads no entity's bounds to make
     * it again.
     */
    @Test
    void aRejectedNodeIsNotReadAgain() {
        var index = filled(true);
        var eye = new Point3f(100, 100, 1);
        var away = Frustum3D.createPerspective(eye, new Point3f(100, 100, -1_000), new Vector3f(0, 1, 0), 0.01f, 1f, 1f,
                                               60_000f);
        assertEquals(0, index.frustumCullVisible(away, eye).size(), "nothing in view");
        reset();

        assertEquals(0, index.frustumCullVisible(away, eye).size(), "nothing in view");

        assertTrue(cellTests.get() > 100, "cells tested: " + cellTests.get());
        assertEquals(0, boundsRead.get(), "entity bounds read to make unions");
    }

    private static float[] identity() {
        return new float[] { 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1 };
    }

    private void reset() {
        lookups.set(0);
        cellTests.set(0);
        boundsRead.set(0);
    }

    private static Frustum3D wide(Point3f eye) {
        return Frustum3D.createPerspective(eye, new Point3f(30_000, 30_000, 30_000), new Vector3f(0, 1, 0), 1.2f, 1f,
                                           1f, 120_000f);
    }

    private Prism<LongEntityID, String> filled(boolean boxed) {
        var index = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), 65_536, 21) {
            @Override
            protected ConcurrentNavigableMap<PrismKey, SpatialNodeImpl<LongEntityID>> createSpatialIndexMap() {
                return new ConcurrentSkipListMap<>() {
                    @Override
                    public SpatialNodeImpl<LongEntityID> get(Object key) {
                        lookups.incrementAndGet();
                        return super.get(key);
                    }

                    @Override
                    public SpatialNodeImpl<LongEntityID> getOrDefault(Object key, SpatialNodeImpl<LongEntityID> none) {
                        lookups.incrementAndGet();
                        return super.getOrDefault(key, none);
                    }

                    @Override
                    public boolean containsKey(Object key) {
                        lookups.incrementAndGet();
                        return super.containsKey(key);
                    }
                };
            }

            @Override
            protected SpatialNodeImpl<LongEntityID> createNode() {
                return new SpatialNodeImpl<>(100) {
                    @Override
                    public EntityBounds boundsUnion(Function<LongEntityID, EntityBounds> boundsOf) {
                        return super.boundsUnion(entityId -> {
                            boundsRead.incrementAndGet();
                            return boundsOf.apply(entityId);
                        });
                    }
                };
            }

            @Override
            protected boolean doesFrustumIntersectNode(PrismKey key, Frustum3D frustum) {
                cellTests.incrementAndGet();
                return super.doesFrustumIntersectNode(key, frustum);
            }
        };
        var random = new Random(0x1001);
        for (var i = 0; i < 1500; i++) {
            var p = new Point3f(random.nextFloat() * SPAN, random.nextFloat() * SPAN, random.nextFloat() * SPAN);
            var bounds = boxed ? new EntityBounds(new Point3f(p.x, p.y, p.z), new Point3f(p.x + 1, p.y + 1, p.z + 1))
                               : null;
            index.insert(new LongEntityID(i), p, LEVEL, "e" + i, bounds);
        }
        return index;
    }
}
