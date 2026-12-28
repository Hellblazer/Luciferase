/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien;

import static org.junit.jupiter.api.Assertions.assertFalse;
import java.util.Map;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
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

    // No lock is held by a visibility search: an entity removed while it runs is not reported.

    @Test
    void theViewConeSearchLeavesOutAnEntityRemovedWhileItRuns() {
        // the second snapshot is the line-of-sight test's, after the search has read where the entity is
        var vanishing = new Vanishing(2, Integer.MAX_VALUE);

        var visible = VisibilitySearch.findVisibleEntities(new Point3f(100, 100, 100), new Vector3f(1, 0, 0), 0.5f,
                                                           1000, vanishing);

        assertFalse(vanishing.containsEntity(vanishing.victim), "the entity was removed during the search");
        assertEquals(List.of(), visible.stream().map(r -> r.id).toList());
    }

    @Test
    void theOcclusionSearchLeavesOutAnEntityRemovedWhileItRuns() {
        var vanishing = new Vanishing(Integer.MAX_VALUE, 1);

        var occluders = VisibilitySearch.findOccludingEntities(new Point3f(100, 100, 100), new Point3f(400, 100, 100),
                                                               vanishing);

        assertFalse(vanishing.containsEntity(vanishing.victim), "the entity was removed during the search");
        assertEquals(List.of(), occluders.stream().map(r -> r.id).toList());
    }

    /** Holds one entity, which it removes at the given call that snapshots positions, or that asks for bounds. */
    private static final class Vanishing extends Octree<LongEntityID, String> {
        private final LongEntityID victim;
        private int                snapshotsLeft;
        private int                boundsLeft;

        Vanishing(int snapshots, int bounds) {
            super(new SequentialLongIDGenerator());
            victim = insert(new Point3f(200, 100, 100), LEVEL, "leaving");
            this.snapshotsLeft = snapshots;
            this.boundsLeft = bounds;
        }

        @Override
        public Map<LongEntityID, Point3f> getEntitiesWithPositions() {
            if (--snapshotsLeft == 0) {
                removeEntity(victim);
            }
            return super.getEntitiesWithPositions();
        }

        @Override
        public EntityBounds getEntityBounds(LongEntityID entityId) {
            if (--boundsLeft == 0) {
                removeEntity(victim);
            }
            return super.getEntityBounds(entityId);
        }
    }
}
