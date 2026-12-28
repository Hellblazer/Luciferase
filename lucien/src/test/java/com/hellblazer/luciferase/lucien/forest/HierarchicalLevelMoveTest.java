/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Level moves of a {@link HierarchicalForest}: an entity ends at one level, held by one tree, whatever else happens
 * while it moves. What happens during a move is run from the change listener of a tree the move writes to.
 */
class HierarchicalLevelMoveTest extends ForestLockFixture {

    /** Beside the entities, so that one at any level moves to level 0. */
    private static final Point3f NEAR     = new Point3f(10, 10, 10);
    /** Five hundred away, so that one at any level moves to level 1. */
    private static final Point3f FARTHER  = new Point3f(510, 10, 10);

    private HierarchicalForest<MortonKey, LongEntityID, String> hierarchy;
    private List<String>                                        trees;

    private void createLevels() {
        var levels = HierarchicalForest.HierarchyConfig.builder()
                                                       .maxLevels(3)
                                                       .levelDistances(100f, 1000f, 100000f)
                                                       .maxEntitiesPerLevel(100, 100, 100)
                                                       .build();
        hierarchy = new HierarchicalForest<>(ForestConfig.defaultConfig(), levels, idGenerator);
        var box = new EntityBounds(new Point3f(0, 0, 0), new Point3f(100, 100, 100));
        trees = List.of(hierarchy.createLevelTree(0, box, "zero"), hierarchy.createLevelTree(1, box, "one"),
                        hierarchy.createLevelTree(2, box, "two"));
    }

    private LongEntityID at(int level, float x) {
        var id = idGenerator.generateID();
        hierarchy.insertAtLevel(id, "m", new Point3f(x, 10, 10), level, null);
        return id;
    }

    /** The levels whose trees hold this entity. */
    private List<Integer> heldAt(LongEntityID id) {
        var held = new ArrayList<Integer>();
        for (var level = 0; level < 3; level++) {
            if (hierarchy.getTree(trees.get(level)).getSpatialIndex().containsEntity(id)) {
                held.add(level);
            }
        }
        return held;
    }

    private void onChangeAt(int level, java.util.function.Consumer<LongEntityID> told) {
        hierarchy.getTree(trees.get(level)).getSpatialIndex().getEntityManager().addChangeListener(told::accept);
    }

    /** Content is what an entity carries and may be null: the entity changes level all the same. */
    @Test
    void anEntityWithoutContentChangesLevel() {
        createLevels();
        var moving = idGenerator.generateID();
        hierarchy.insertAtLevel(moving, null, new Point3f(10, 10, 10), 2, null);

        hierarchy.updateViewerPosition(NEAR);

        assertEquals(List.of(0), heldAt(moving));
        assertEquals(0, hierarchy.getEntityLevel(moving));
    }

    /**
     * A second update made while the first is between its insert into the target and its removal from the source skips
     * the entity, without waiting for the first.
     */
    @Test
    void aSecondMoveOfAnEntityBeingMovedIsSkippedAndNotWaitedFor() {
        createLevels();
        var moving = at(2, 10);
        var second = new ArrayList<FutureTask<Boolean>>();
        onChangeAt(0, id -> {
            if (second.isEmpty()) {
                second.add(elsewhere(() -> {
                    hierarchy.updateViewerPosition(FARTHER);
                    return true;
                }));
                finished(second.get(0)); // while the first move is still under way
            }
        });

        hierarchy.updateViewerPosition(NEAR);

        assertEquals(1, second.size(), "the second update ran");
        assertEquals(List.of(0), heldAt(moving));
        assertEquals(0, hierarchy.getEntityLevel(moving));
    }

    /** The entity goes into the target before it leaves the source, and a target that fails is cleared of it. */
    @Test
    void aLevelMoveWhoseTargetFailsLeavesTheEntityWhereItWas() {
        createLevels();
        var moving = at(1, 10);
        var failed = new AtomicBoolean();
        onChangeAt(0, id -> {
            if (failed.compareAndSet(false, true)) {
                throw new IllegalStateException("the target fails");
            }
        });

        assertThrows(RuntimeException.class, () -> hierarchy.updateViewerPosition(NEAR));

        assertEquals(List.of(1), heldAt(moving));
        assertEquals(1, hierarchy.getEntityLevel(moving));
    }

    @Test
    void aLevelMoveIntoATreeThatAlreadyHoldsTheIdLeavesBoth() {
        createLevels();
        var moving = at(1, 10);
        var target = hierarchy.getTree(trees.get(0)).getSpatialIndex();
        target.insert(moving, new Point3f(20, 20, 20), (byte) 10, "other");

        hierarchy.updateViewerPosition(NEAR);

        assertEquals(List.of(0, 1), heldAt(moving));
        assertEquals("other", target.getEntity(moving), "what the target held");
        assertEquals("m", hierarchy.getTree(trees.get(1)).getSpatialIndex().getEntity(moving));
        assertEquals(1, hierarchy.getEntityLevel(moving));
    }

    /**
     * An update decides its moves before it makes them. One whose entity has been filed at another level by then is not
     * made.
     */
    @Test
    void aMoveDecidedBeforeTheEntityWasFiledAtAnotherLevelIsNotMade() {
        createLevels();
        var first = at(2, 10);
        var other = at(2, 20);
        var filed = new ArrayList<LongEntityID>();
        onChangeAt(0, id -> {
            if (filed.isEmpty()) {
                // the move that has not been made yet, whichever entity is moved first
                var later = id.equals(first) ? other : first;
                filed.add(later);
                hierarchy.insertAtLevel(later, "n", new Point3f(30, 30, 30), 1, null);
            }
        });

        hierarchy.updateViewerPosition(NEAR);

        assertEquals(1, filed.size(), "the entity was filed during the other's move");
        assertEquals(List.of(1, 2), heldAt(filed.get(0)));
        assertEquals(1, hierarchy.getEntityLevel(filed.get(0)));
    }
}
