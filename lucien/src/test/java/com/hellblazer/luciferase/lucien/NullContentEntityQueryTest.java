/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.visitor.EntityCollectorVisitor;
import com.hellblazer.luciferase.lucien.visitor.TraversalStrategy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Content is what an entity carries and may be null: an entity inserted with none is in the index, and every query that
 * answers with entities answers with it (Luciferase-nojc7).
 */
class NullContentEntityQueryTest {

    private static final byte LEVEL = 15;

    private Octree<LongEntityID, String> octree;
    private LongEntityID                 bare;

    @BeforeEach
    void insertOneEntityWithoutContent() {
        octree = new Octree<>(new SequentialLongIDGenerator());
        bare = octree.insert(new Point3f(200, 100, 100), LEVEL, null);
    }

    @Test
    void theFrustumCullReturnsIt() {
        var eye = new Point3f(300, 50, 10);
        var frustum = Frustum3D.createOrthographic(eye, new Point3f(300, 50, 1000), new Vector3f(0, 1, 0), 0, 200, 0,
                                                   200, 1, 500);
        assertTrue(frustum.containsPoint(new Point3f(200, 100, 100)), "the entity is in the frustum");

        var visible = octree.frustumCullVisible(frustum, eye);

        assertEquals(List.of(bare), visible.stream().map(FrustumIntersection::entityId).toList());
    }

    @Test
    void aPlaneQueryReturnsIt() {
        var cut = octree.planeIntersectAll(Plane3D.parallelToYZ(200), 1.0f);

        assertEquals(List.of(bare), cut.stream().map(PlaneIntersection::entityId).toList());
    }

    @Test
    void theViewConeSearchReturnsIt() {
        var visible = VisibilitySearch.findVisibleEntities(new Point3f(100, 100, 100), new Vector3f(1, 0, 0), 0.5f,
                                                           1000, octree);

        assertEquals(List.of(bare), visible.stream().map(r -> r.id).toList());
    }

    @Test
    void itOccludesTheLineOfSight() {
        var occluders = VisibilitySearch.findOccludingEntities(new Point3f(100, 100, 100), new Point3f(400, 100, 100),
                                                               octree);

        assertEquals(List.of(bare), occluders.stream().map(r -> r.id).toList());
    }

    @Test
    void theNeighbourSearchReturnsIt() {
        var neighbours = octree.findNeighborsIncludingGhosts(new Point3f(201, 100, 100), 5.0f);

        assertEquals(List.of(bare), neighbours.stream().map(AbstractSpatialIndex.NeighborResult::entityId).toList());
    }

    @Test
    void theCollectorCollectsItAndAContentFilterIsNotAskedAboutIt() {
        var everything = new EntityCollectorVisitor<MortonKey, LongEntityID, String>();
        octree.traverse(everything, TraversalStrategy.DEPTH_FIRST);
        var filtered = new EntityCollectorVisitor<MortonKey, LongEntityID, String>(c -> c.isEmpty());
        octree.traverse(filtered, TraversalStrategy.DEPTH_FIRST);

        assertEquals(List.of(bare), everything.getCollectedEntities().stream().map(m -> m.entityId()).toList());
        assertEquals(List.of(), filtered.getCollectedEntities());
    }
}
