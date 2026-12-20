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
package com.hellblazer.luciferase.lucien.forest;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityIDGenerator;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A split or a merge removes each entity from its tree and inserts it into another. These tests make the insert fail
 * and check what is left: no entity vanishes without a report, and a tree that still holds an entity is not removed.
 */
@Timeout(60)
class DynamicForestManagerFailureTest {

    /** An Octree whose insert throws for the entities in {@link #refused}, unless this index is in {@link #immune}. */
    static final class RefusingOctree extends Octree<LongEntityID, String> {
        private final Set<LongEntityID> refused;
        private final Set<Object> immune;

        RefusingOctree(EntityIDGenerator<LongEntityID> generator, Set<LongEntityID> refused, Set<Object> immune) {
            super(generator);
            this.refused = refused;
            this.immune = immune;
        }

        @Override
        public void insert(LongEntityID entityId, Point3f position, byte level, String content, EntityBounds bounds) {
            if (refused.contains(entityId) && !immune.contains(this)) {
                throw new IllegalStateException("refused " + entityId);
            }
            super.insert(entityId, position, level, content, bounds);
        }
    }

    private final Set<LongEntityID> refused = ConcurrentHashMap.newKeySet();
    private final Set<Object> immune = ConcurrentHashMap.newKeySet();
    private Forest<MortonKey, LongEntityID, String> forest;
    private ForestEntityManager<MortonKey, LongEntityID, String> entityManager;
    private DynamicForestManager<MortonKey, LongEntityID, String> manager;
    private ListAppender<ILoggingEvent> logged;
    private ch.qos.logback.classic.Logger managerLogger;

    @BeforeEach
    void setUp() {
        forest = new Forest<>(ForestConfig.builder().build());
        var idGenerator = new SequentialLongIDGenerator();
        entityManager = new ForestEntityManager<>(forest, idGenerator);
        manager = new DynamicForestManager<>(forest, entityManager,
                                             () -> new RefusingOctree(idGenerator, refused, immune));
        managerLogger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(DynamicForestManager.class);
        logged = new ListAppender<>();
        logged.start();
        managerLogger.addAppender(logged);
    }

    @AfterEach
    void tearDown() {
        managerLogger.detachAppender(logged);
        logged.stop();
        manager.shutdown();
    }

    private String addTree(String name, float x) {
        return manager.addTree(TreeMetadata.TreeType.OCTREE, name,
                               new EntityBounds(new Point3f(x, 0, 0), new Point3f(x + 100, 100, 100)));
    }

    /** Insert entities first..first+count-1 into the tree, each with content "e" + id. */
    private void fill(String treeId, int first, int count, float x) {
        for (var i = first; i < first + count; i++) {
            var pos = new Point3f(x + 5 + (i % 10) * 9, 5 + (i % 7) * 13, 5 + (i % 5) * 17);
            assertEquals(treeId, entityManager.insertInto(treeId, new LongEntityID(i), "e" + i, pos,
                                                          new EntityBounds(pos, pos)));
        }
        forest.refreshAllStatistics();
    }

    private long loggedErrors(String fragment) {
        return logged.list.stream()
                     .filter(e -> e.getLevel() == Level.ERROR && e.getFormattedMessage().contains(fragment))
                     .count();
    }

    private String locationOf(int id) {
        var location = entityManager.getEntityLocation(new LongEntityID(id));
        return location == null ? null : location.getTreeId();
    }

    @Test
    void aFailedInsertDuringAMergeKeepsTheEntityAndTheSourceTree() {
        var target = addTree("target", 0);
        var source = addTree("source", 100);
        fill(target, 0, 5, 0);
        fill(source, 10, 5, 100);

        // The target takes no entity 12; the source does
        refused.add(new LongEntityID(12));
        immune.add(forest.getTree(source).getSpatialIndex());

        var merged = manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, source), target));

        assertFalse(merged, "a merge that could not move every entity is not a success");
        assertNotNull(forest.getTree(source), "the source tree still holds an entity, so it stays");
        assertEquals(source, locationOf(12), "entity 12 is back in the source tree");
        assertEquals("e12", entityManager.getEntityContent(new LongEntityID(12)));
        assertTrue(forest.getTree(source).getSpatialIndex().containsEntity(new LongEntityID(12)));
        for (var id : List.of(10, 11, 13, 14)) {
            assertEquals(target, locationOf(id), "entity " + id + " moved into the target");
        }
        assertEquals(10, entityManager.getEntityCount(), "no entity is gone");
        assertTrue(manager.getLostEntities().isEmpty());
    }

    @Test
    void aFailedInsertDuringASplitKeepsTheEntity() {
        var original = addTree("original", 0);
        fill(original, 0, 20, 0);
        var originalTree = forest.getTree(original);

        // The new trees take no entity 7; the original does
        refused.add(new LongEntityID(7));
        immune.add(originalTree.getSpatialIndex());

        var split = manager.splitTree(originalTree);

        assertFalse(split, "a split that could not move every entity is not a success");
        assertNotNull(forest.getTree(original), "the original tree still holds an entity, so it stays");
        assertEquals(original, locationOf(7), "entity 7 stays in the original tree");
        assertEquals("e7", entityManager.getEntityContent(new LongEntityID(7)));
        assertEquals(9, forest.getTreeCount(), "the original and the eight new trees are kept");
        for (var id = 0; id < 20; id++) {
            assertNotNull(locationOf(id), "entity " + id + " is in a tree");
        }
        assertEquals(1, entityManager.getEntitiesInTree(original).size());
        assertEquals(20, entityManager.getEntityCount(), "no entity is gone");
        assertTrue(manager.getLostEntities().isEmpty());
    }

    @Test
    void aFailedInsertThatCannotBePutBackIsLoggedInFullAndReported() {
        var target = addTree("target", 0);
        var source = addTree("source", 100);
        fill(target, 0, 5, 0);
        fill(source, 10, 5, 100);

        // Neither the target nor the source takes entity 12
        refused.add(new LongEntityID(12));

        var merged = manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, source), target));

        assertFalse(merged, "a merge that lost an entity is not a success");
        var lost = manager.getLostEntities();
        assertEquals(1, lost.size());
        assertEquals(new LongEntityID(12), lost.get(0).entityId());
        assertEquals("e12", lost.get(0).content());
        assertEquals(source, lost.get(0).sourceTreeId());
        assertNotNull(lost.get(0).position());
        assertNull(locationOf(12), "a lost entity is in no tree");
        assertEquals(1, loggedErrors("declared lost"), "one ERROR line for the one lost entity");
        assertEquals(1, logged.list.stream()
                                   .filter(e -> e.getLevel() == Level.ERROR
                                                && e.getFormattedMessage().contains("content=e12")
                                                && e.getFormattedMessage().contains("position=")
                                                && e.getFormattedMessage().contains("bounds="))
                                   .count(), "the ERROR line carries the entity's content, position and bounds");
        assertNull(forest.getTree(source), "the source tree holds nothing any more, so it goes");
        assertEquals(9, entityManager.getEntityCount());
    }

    @Test
    void aSplitThatLosesAnEntityReportsIt() {
        var original = addTree("original", 0);
        fill(original, 0, 20, 0);
        refused.add(new LongEntityID(7));

        var split = manager.splitTree(forest.getTree(original));

        assertFalse(split, "a split that lost an entity is not a success");
        assertEquals(1, manager.getLostEntities().size());
        assertEquals(new LongEntityID(7), manager.getLostEntities().get(0).entityId());
        assertNull(locationOf(7));
        assertEquals(1, loggedErrors("declared lost"));
        assertEquals(19, entityManager.getEntityCount());
        assertNull(forest.getTree(original), "nothing is left in the original tree, so it goes");
        assertEquals(8, forest.getTreeCount());
    }
}
