/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.forest.ghost;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A ghost is made from one read of its entity, so its content and position are of one state of it, and an entity with no
 * content is told from one that is gone.
 */
class GhostEntityReadTest {

    private static final byte    LEVEL  = 10;
    private static final Point3f BEFORE = new Point3f(10, 10, 10);
    private static final Point3f AFTER  = new Point3f(12, 12, 12);

    @Test
    void theViewTellsAnEntityWithoutContentFromOneThatIsNotHeld() {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var bare = octree.insert(BEFORE, LEVEL, null);

        var view = octree.getEntityView(bare).orElseThrow();

        assertNull(view.content());
        assertEquals(BEFORE, view.position());
        assertNull(view.bounds());
        octree.removeEntity(bare);
        assertTrue(octree.getEntityView(bare).isEmpty());
    }

    @Test
    void aPublishedGhostIsOfOneStateOfItsEntity() {
        var octree = new Rewritten();
        var channel = new Capturing();
        var detector = new GhostBoundaryDetector<>(octree, octree.getNeighborDetector(), GhostType.FACES,
                                                   GhostAlgorithm.MINIMAL);
        var manager = new DistributedGhostManager<>(octree, channel, detector);
        var key = octree.getSpatialKeys().iterator().next();
        var absent = octree.getNeighborDetector()
                           .findFaceNeighbors(key)
                           .stream()
                           .filter(neighbor -> !octree.containsSpatialKey(neighbor))
                           .findFirst()
                           .orElseThrow();
        manager.setElementOwner(absent, 1);
        manager.addKnownProcess(1);
        octree.armed = true;

        manager.createDistributedGhostLayer();

        assertFalse(channel.queued.isEmpty(), "a ghost was published");
        for (var ghost : channel.queued) {
            assertOneState(ghost);
        }
    }

    // The detector's own boundary scan asks only for keys the index does not hold, so it never reaches this loop; a
    // caller that names a held key does.
    @Test
    void theDetectorMakesAGhostOfEachEntityAtAHeldKey() {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var held = octree.insert(BEFORE, LEVEL, "held");
        var bare = octree.insert(BEFORE, LEVEL, null);
        var key = octree.getSpatialKeys().iterator().next();
        var detector = new GhostBoundaryDetector<>(octree, octree.getNeighborDetector(), GhostType.FACES,
                                                   GhostAlgorithm.MINIMAL);

        detector.createGhostElement(key, 3);

        var ghosts = detector.getGhostLayer().getGhostElements(key);
        assertEquals(2, ghosts.size());
        for (var ghost : ghosts) {
            assertEquals(3, ghost.getOwnerRank());
            assertEquals(BEFORE, ghost.getPosition());
            assertEquals(ghost.getEntityId().equals(held) ? "held" : null, ghost.getContent(),
                         ghost.getEntityId().equals(bare) ? "the entity without content" : "the other");
        }
    }

    @Test
    void theDetectorsGhostIsOfOneStateOfItsEntity() {
        var octree = new Rewritten();
        var key = octree.getSpatialKeys().iterator().next();
        var detector = new GhostBoundaryDetector<>(octree, octree.getNeighborDetector(), GhostType.FACES,
                                                   GhostAlgorithm.MINIMAL);
        octree.armed = true;

        detector.createGhostElement(key, 3);

        var ghosts = detector.getGhostLayer().getGhostElements(key);
        assertEquals(1, ghosts.size());
        assertOneState(ghosts.getFirst());
    }

    private static void assertOneState(GhostElement<MortonKey, LongEntityID, String> ghost) {
        var expected = "before".equals(ghost.getContent()) ? BEFORE : AFTER;
        assertEquals(expected, ghost.getPosition(), "content " + ghost.getContent() + " with another state's position");
    }

    /**
     * Holds one entity. Once armed, the entity is replaced, content and position, by the first position lookup, which is
     * between the two lookups of a reader that asks for content and then for position.
     */
    private static final class Rewritten extends Octree<LongEntityID, String> {
        private final LongEntityID entity;
        private boolean            armed;

        Rewritten() {
            super(new SequentialLongIDGenerator());
            entity = insert(BEFORE, LEVEL, "before");
        }

        @Override
        public Point3f getEntityPosition(LongEntityID entityId) {
            if (armed) {
                armed = false;
                getEntityManager().removeEntity(entity);
                getEntityManager().createOrUpdateEntity(entity, "after", AFTER, null);
            }
            return super.getEntityPosition(entityId);
        }
    }

    private static final class Capturing implements GhostChannel<MortonKey, LongEntityID, String> {
        final List<GhostElement<MortonKey, LongEntityID, String>> queued = new ArrayList<>();

        @Override
        public void queueGhost(int targetRank, GhostElement<MortonKey, LongEntityID, String> element) {
            queued.add(element);
        }

        @Override
        public CompletableFuture<Void> flushToTarget(int targetRank) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public int getTotalPendingCount() {
            return queued.size();
        }

        @Override
        public void clear() {
            queued.clear();
        }

        @Override
        public int getCurrentRank() {
            return 0;
        }

        @Override
        public long getTreeId() {
            return 42L;
        }

        @Override
        public GhostType getGhostType() {
            return GhostType.FACES;
        }
    }
}
