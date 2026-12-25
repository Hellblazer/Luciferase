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
import com.hellblazer.luciferase.common.time.TestClock;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RunnableScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A split or a merge copies each entity into another tree and then takes it out of its own. These tests make the copy
 * fail and check what is left: the entity stays where it was, and a tree that still holds an entity is not removed.
 */
@Timeout(60)
class DynamicForestManagerFailureTest {

    /** An Octree whose insert throws for the entities in {@link #refused}, unless this index is in {@link #immune}. */
    static class RefusingOctree extends Octree<LongEntityID, String> {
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

        @Override
        public void insert(LongEntityID entityId, Point3f position, byte level, String content) {
            if (refused.contains(entityId) && !immune.contains(this)) {
                throw new IllegalStateException("refused " + entityId);
            }
            super.insert(entityId, position, level, content);
        }
    }

    private final Set<LongEntityID> refused = ConcurrentHashMap.newKeySet();
    private final Set<Object> immune = ConcurrentHashMap.newKeySet();
    /** Indexes that cannot be read. */
    private final Set<Object> broken = ConcurrentHashMap.newKeySet();
    private Forest<MortonKey, LongEntityID, String> forest;
    private ForestEntityManager<MortonKey, LongEntityID, String> entityManager;
    private DynamicForestManager<MortonKey, LongEntityID, String> manager;
    private ListAppender<ILoggingEvent> logged;
    private ch.qos.logback.classic.Logger managerLogger;
    private final TestClock clock = new TestClock(1_000L);

    @BeforeEach
    void setUp() {
        forest = new Forest<>(ForestConfig.builder().build());
        var idGenerator = new SequentialLongIDGenerator();
        entityManager = new ForestEntityManager<>(forest, idGenerator);
        manager = new DynamicForestManager<>(forest, entityManager,
                                             () -> new RefusingOctree(idGenerator, refused, immune) {
                                                 @Override
                                                 public Map<LongEntityID, Point3f> getEntitiesWithPositions() {
                                                     if (broken.contains(this)) {
                                                         throw new IllegalStateException("cannot be read");
                                                     }
                                                     return super.getEntitiesWithPositions();
                                                 }
                                             }, clock);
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

    /** The entity never leaves its tree until its copy is made, so a source that takes no insert any more keeps it. */
    @Test
    void anEntityNeitherTreeWouldInsertStaysInItsTree() {
        var target = addTree("target", 0);
        var source = addTree("source", 100);
        fill(target, 0, 5, 0);
        fill(source, 10, 5, 100);

        // Neither the target nor the source takes entity 12
        refused.add(new LongEntityID(12));

        var merged = manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, source), target));

        assertFalse(merged, "a merge that could not move every entity is not a success");
        assertEquals(source, locationOf(12));
        assertEquals("e12", entityManager.getEntityContent(new LongEntityID(12)));
        assertEquals(10, entityManager.getEntityCount(), "no entity is gone");
        assertTrue(manager.getLostEntities().isEmpty());
        assertEquals(0, loggedErrors("declared lost"));
    }

    @Test
    void aSplitWhoseNewTreesAllRefuseAnEntityKeepsItInTheOriginal() {
        var original = addTree("original", 0);
        fill(original, 0, 20, 0);
        refused.add(new LongEntityID(7));

        var split = manager.splitTree(forest.getTree(original));

        assertFalse(split, "a split that could not move every entity is not a success");
        assertEquals(original, locationOf(7));
        assertEquals("e7", entityManager.getEntityContent(new LongEntityID(7)));
        assertEquals(20, entityManager.getEntityCount(), "no entity is gone");
        assertNotNull(forest.getTree(original));
        assertEquals(9, forest.getTreeCount());
        assertTrue(manager.getLostEntities().isEmpty());
    }

    /**
     * An index that stores the entity and then throws from a change listener has stored it: the copy is taken back out,
     * so that the entity is in one tree, not two.
     */
    @Test
    void anInsertThatStoredTheEntityAndThrewLeavesItInOneTree() {
        var target = addTree("target", 0);
        var source = addTree("source", 100);
        fill(target, 0, 5, 0);
        fill(source, 10, 5, 100);
        var moving = new LongEntityID(12);
        forest.getTree(target).getSpatialIndex().getEntityManager().addChangeListener(id -> {
            if (moving.equals(id)) {
                throw new IllegalStateException("listener");
            }
        });

        var merged = manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, source), target));

        assertFalse(merged);
        assertFalse(forest.getTree(target).getSpatialIndex().containsEntity(moving), "not left in the target");
        assertTrue(forest.getTree(source).getSpatialIndex().containsEntity(moving));
        assertEquals(source, locationOf(12));
        assertEquals("e12", entityManager.getEntityContent(moving));
        assertEquals(10, entityManager.getEntityCount());
    }

    @Test
    void aSplitOrAMergeThatKeepsFailingIsLoggedOnceForEachTree() {
        var one = addTree("one", 0);
        var two = addTree("two", 200);
        var target = addTree("target", 400);
        fill(one, 0, 10, 0);
        fill(two, 10, 10, 200);
        fill(target, 20, 2, 400);
        broken.add(forest.getTree(one).getSpatialIndex());
        broken.add(forest.getTree(two).getSpatialIndex());

        for (var round = 0; round < 2; round++) {
            assertFalse(manager.splitTree(forest.getTree(one)));
            assertFalse(manager.splitTree(forest.getTree(two)));
            assertFalse(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, one), target)));
        }

        assertEquals(1, loggedErrors("Split failed for tree " + one));
        assertEquals(1, loggedErrors("Split failed for tree " + two));
        assertEquals(1, loggedErrors("Merge failed into tree " + target));
    }

    @Test
    void aSplitOrAMergeThatStaysIncompleteIsLoggedOnce() {
        var one = addTree("one", 0);
        var target = addTree("target", 200);
        fill(one, 0, 10, 0);
        fill(target, 10, 2, 200);
        var twice = new LongEntityID(0);
        forest.getTree(target).getSpatialIndex().insert(twice, new Point3f(250, 50, 50), (byte) 10, "also here");

        for (var round = 0; round < 3; round++) {
            assertFalse(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, one), target)));
        }

        assertEquals(1, loggedErrors("Entity " + twice + " stays in tree " + one), logged.list.toString());
        assertEquals(1, loggedErrors("Source tree " + one + " is kept"), logged.list.toString());
        assertEquals(1, loggedErrors("Merge into " + target + " incomplete"), logged.list.toString());

        refused.add(new LongEntityID(10));                     // no new tree takes it, so the split cannot finish
        for (var round = 0; round < 3; round++) {
            assertFalse(manager.splitTree(forest.getTree(target)));
        }

        assertEquals(1, loggedErrors("Split of tree " + target + " incomplete"), logged.list.toString());
    }

    @Test
    void aSplitOrAMergeThatWorksLetsTheNextFailureBeAnError() {
        var stuck = addTree("stuck", 0);
        var splits = addTree("splits", 200);
        var source = addTree("source", 400);
        var target = addTree("target", 600);
        fill(stuck, 0, 10, 0);
        fill(splits, 10, 10, 200);
        fill(source, 20, 4, 400);
        fill(target, 24, 4, 600);
        broken.add(forest.getTree(stuck).getSpatialIndex());

        assertFalse(manager.splitTree(forest.getTree(stuck)));
        assertTrue(manager.splitTree(forest.getTree(splits)));
        clock.advance(60_000);
        assertFalse(manager.splitTree(forest.getTree(stuck)));

        assertEquals(2, loggedErrors("Split failed for tree " + stuck), logged.list.toString());

        var other = addTree("other", 800);
        broken.add(forest.getTree(target).getSpatialIndex());
        var failing = new DynamicForestManager.MergeGroup(List.of(other, target), other);
        assertFalse(manager.mergeTrees(failing));
        assertTrue(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(other, source), other)));
        clock.advance(60_000);
        assertFalse(manager.mergeTrees(failing));

        assertEquals(2, loggedErrors("Merge failed into tree " + other), logged.list.toString());
    }

    /** A pass whose split cannot finish is a failed pass, so the next one does not log the same split again. */
    @Test
    void aSplitThatStaysIncompleteFromPassToPassIsLoggedOnce() throws ReflectiveOperationException {
        var original = addTree("original", 0);
        fill(original, 0, 20, 0);
        refused.add(new LongEntityID(7));
        immune.add(forest.getTree(original).getSpatialIndex());
        splitOnly(original);
        manager.setMergeStrategy(trees -> List.of());
        var pass = autoManagementPass();

        pass.run();
        clock.advance(60_000);
        pass.run();

        assertEquals(17, forest.getTreeCount(), "each pass tried the split");
        assertEquals(1, loggedErrors("Split of tree " + original + " incomplete"), logged.list.toString());
    }

    /** A split, a merge or a pass that works each makes the next refusal of the same move an ERROR again. */
    @Test
    void aSplitAMergeOrAPassThatWorksLetsTheNextRefusedMoveBeAnError() throws ReflectiveOperationException {
        var stuck = addTree("stuck", 0);
        var holder = addTree("holder", 200);
        var splits = addTree("splits", 400);
        var source = addTree("source", 600);
        var target = addTree("target", 800);
        fill(stuck, 0, 10, 0);
        fill(holder, 10, 2, 200);
        fill(splits, 20, 10, 400);
        fill(source, 30, 4, 600);
        fill(target, 34, 4, 800);
        var twice = new LongEntityID(0);
        forest.getTree(holder).getSpatialIndex().insert(twice, new Point3f(250, 50, 50), (byte) 10, "also here");
        var refusal = new DynamicForestManager.MergeGroup(List.of(holder, stuck), holder);
        var line = "Entity " + twice + " stays in tree " + stuck;
        splitOnly("no tree");                       // a pass finds nothing to split or merge
        manager.setMergeStrategy(trees -> List.of());
        var pass = autoManagementPass();

        assertFalse(manager.mergeTrees(refusal));
        assertTrue(manager.splitTree(forest.getTree(splits)));
        clock.advance(60_000);
        assertFalse(manager.mergeTrees(refusal));
        assertEquals(2, loggedErrors(line), "after a split: " + logged.list);

        assertTrue(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, source), target)));
        clock.advance(60_000);
        assertFalse(manager.mergeTrees(refusal));
        assertEquals(3, loggedErrors(line), "after a merge: " + logged.list);

        pass.run();
        clock.advance(60_000);
        assertFalse(manager.mergeTrees(refusal));
        assertEquals(4, loggedErrors(line), "after a pass: " + logged.list);
    }

    /** Offer the named tree for splitting, however few entities it holds, and no other. */
    private void splitOnly(String treeId) {
        var octants = new DynamicForestManager.EntityCountSplitStrategy<MortonKey, LongEntityID, String>(1);
        manager.setSplitStrategy(new DynamicForestManager.SplitStrategy<>() {
            @Override
            public boolean shouldSplit(TreeNode<MortonKey, LongEntityID, String> tree) {
                return tree.getTreeId().equals(treeId);
            }

            @Override
            public List<DynamicForestManager.SplitSpecification> createSplits(
            TreeNode<MortonKey, LongEntityID, String> tree) {
                return octants.createSplits(tree);
            }
        });
    }

    /** The task auto-management hands its scheduler, to be run here by hand. */
    private Runnable autoManagementPass() throws ReflectiveOperationException {
        manager.enableAutoManagement(TimeUnit.HOURS.toMillis(1));
        var field = DynamicForestManager.class.getDeclaredField("scheduler");
        field.setAccessible(true);
        var scheduler = (ScheduledThreadPoolExecutor) field.get(manager);
        return (RunnableScheduledFuture<?>) scheduler.getQueue().peek();
    }
}
