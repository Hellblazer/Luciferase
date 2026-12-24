// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** A forest entity manager's update and migration file an entity at the level it was held at. */
class ForestEntityManagerLevelTest {

    private static final LongEntityID ID    = new LongEntityID(1);
    private static final Point3f      HERE  = new Point3f(500, 500, 500);
    private static final Point3f      NEAR  = new Point3f(2000, 2000, 2000);
    private static final Point3f      THERE = new Point3f(20000, 2000, 2000);

    private final Forest<MortonKey, LongEntityID, String> forest = new Forest<>();
    private       Octree<LongEntityID, String>            first;
    private       Octree<LongEntityID, String>            second;

    /** Entities go into the first tree, and move to the second past x = 10000. */
    private ForestEntityManager<MortonKey, LongEntityID, String> manager(int secondDepth) {
        first = tree(21);
        second = tree(secondDepth);
        var firstId = forest.addTree(first);
        var secondId = forest.addTree(second);
        return new ForestEntityManager<>(forest, new SequentialLongIDGenerator(),
                                         new ForestEntityManager.TreeAssignmentStrategy<>() {
                                             @Override
                                             public String selectTree(LongEntityID id, Point3f position,
                                                                      EntityBounds bounds,
                                                                      Forest<MortonKey, LongEntityID, String> f) {
                                                 return firstId;
                                             }

                                             @Override
                                             public String shouldMigrate(LongEntityID id, String current, Point3f to,
                                                                         Forest<MortonKey, LongEntityID, String> f) {
                                                 return to.x > 10000 ? secondId : null;
                                             }
                                         });
    }

    private static Octree<LongEntityID, String> tree(int depth) {
        return new Octree<>(new SequentialLongIDGenerator(), 10, (byte) depth, EntitySpanningPolicy.withSpanning());
    }

    private static Set<Integer> levels(Octree<LongEntityID, String> tree) {
        return tree.getEntityLocations(ID).stream().map(key -> (int) key.getLevel()).collect(Collectors.toSet());
    }

    @Test
    void anUpdateWithinATreeKeepsTheLevel() {
        var manager = manager(21);
        manager.insert(ID, "a", HERE, null);
        first.updateEntity(ID, HERE, (byte) 12);

        manager.updatePosition(ID, NEAR);

        assertEquals(Set.of(12), levels(first));
        assertTrue(first.lookup(NEAR, (byte) 12).contains(ID));
    }

    @Test
    void aMigrationKeepsTheLevel() {
        var manager = manager(21);
        manager.insert(ID, "a", HERE, null);
        first.updateEntity(ID, HERE, (byte) 12);

        manager.updatePosition(ID, THERE);

        assertFalse(first.containsEntity(ID));
        assertEquals(Set.of(12), levels(second));
        assertTrue(second.lookup(THERE, (byte) 12).contains(ID));
    }

    @Test
    void aMigrationIntoAShallowerTreeStopsAtItsDepth() {
        var manager = manager(8);
        manager.insert(ID, "a", HERE, null);
        first.updateEntity(ID, HERE, (byte) 12);

        manager.updatePosition(ID, THERE);

        assertEquals(Set.of(8), levels(second));
    }

    @Test
    void aSpanningEntityKeepsItsLevelThroughAnUpdateAndAMigration() {
        var manager = manager(21);
        manager.insert(ID, "a", HERE, new EntityBounds(new Point3f(400, 400, 400), new Point3f(600, 600, 600)));
        first.updateEntity(ID, HERE, (byte) 15);
        var span = first.getEntitySpanCount(ID);
        assertTrue(span > 1);

        manager.updatePosition(ID, NEAR);

        assertEquals(Set.of(15), levels(first));
        assertTrue(first.lookup(new Point3f(2090, 2090, 2090), (byte) 15).contains(ID), "far corner");

        manager.updatePosition(ID, THERE);

        assertEquals(Set.of(15), levels(second));
        assertTrue(second.lookup(new Point3f(20090, 2090, 2090), (byte) 15).contains(ID), "far corner");
    }
}
