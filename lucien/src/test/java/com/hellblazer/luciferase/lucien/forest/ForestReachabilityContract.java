// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * An entity the root of its tree reaches is still reached after a forest update, migration, split, merge or removal: by
 * a lookup from the root, a lookup at its node's level, a nearest neighbour query and a region query.
 */
abstract class ForestReachabilityContract<K extends SpatialKey<K>> {

    private static final LongEntityID PROBE = new LongEntityID(0);
    /** Where the second tree of {@link #manager()} begins. */
    private static final float        SECOND = 1_000_000;
    private static final Point3f      EMPTY = new Point3f(900_000, 900_000, 900_000);
    private static final Point3f      THERE = new Point3f(1_200_000, 1_200_000, 1_200_000);

    private final SequentialLongIDGenerator                  ids    = new SequentialLongIDGenerator();
    private final Forest<K, LongEntityID, String>            forest = new Forest<>();
    private       ForestEntityManager<K, LongEntityID, String> entities;

    abstract AbstractSpatialIndex<K, LongEntityID, String> index(int maxEntitiesPerNode, EntitySpanningPolicy policy);

    abstract TreeMetadata.TreeType type();

    private String tree(String name) {
        var box = new EntityBounds(new Point3f(0, 0, 0), new Point3f((1 << 21) - 1, (1 << 21) - 1, (1 << 21) - 1));
        var id = forest.addTree(index(4, EntitySpanningPolicy.withSpanning()), TreeMetadata.builder()
                                                                                        .name(name)
                                                                                        .treeType(type())
                                                                                        .property("initialBounds",
                                                                                                  new CubicBounds(box))
                                                                                        .build());
        forest.getTree(id).expandGlobalBounds(box);
        return id;
    }

    private AbstractSpatialIndex<K, LongEntityID, String> at(String treeId) {
        return forest.getTree(treeId).getSpatialIndex();
    }

    /**
     * The probe, then twelve entities each twice as far from it as the last, so that every split finds two children and
     * the probe ends well below the root.
     */
    private static Point3f spot(int i) {
        return i == 0 ? new Point3f(100, 100, 100) : new Point3f(100 + (1 << (8 + i)), 100, 100);
    }

    private List<Point3f> cluster(AbstractSpatialIndex<K, LongEntityID, String> tree) {
        var positions = new ArrayList<Point3f>();
        for (int i = 0; i <= 12; i++) {
            var position = spot(i);
            positions.add(position);
            tree.insert(new LongEntityID(i), position, (byte) 0, "e" + i);
        }
        assertTrue(levels(tree, PROBE).get(0) > 2, "fixture: the probe is deep");
        assertReached(tree, PROBE, positions.get(0));
        return positions;
    }

    private static <K extends SpatialKey<K>> List<Byte> levels(AbstractSpatialIndex<K, LongEntityID, String> tree,
                                                               LongEntityID id) {
        return tree.getEntityLocations(id).stream().map(key -> key.getLevel()).distinct().toList();
    }

    private static <K extends SpatialKey<K>> void assertReached(AbstractSpatialIndex<K, LongEntityID, String> tree,
                                                                LongEntityID id, Point3f at) {
        var levels = levels(tree, id);
        assertFalse(levels.isEmpty(), id + " is in a node");
        assertTrue(tree.lookup(at, (byte) 0).contains(id), "lookup from the root of " + id + " at levels " + levels);
        levels.forEach(level -> assertTrue(tree.lookup(at, level).contains(id), "lookup at level " + level));
        assertTrue(tree.kNearestNeighbors(at, 100, Float.MAX_VALUE).contains(id), "nearest neighbours");
        assertTrue(tree.entitiesInRegion(new Spatial.Cube(at.x - 1, at.y - 1, at.z - 1, 2)).contains(id), "region");
    }

    /** Entities go into the first tree, and move to the second past {@link #SECOND}. */
    private String[] manager() {
        var first = tree("first");
        var second = tree("second");
        entities = new ForestEntityManager<>(forest, ids, new ForestEntityManager.TreeAssignmentStrategy<>() {
            @Override
            public String selectTree(LongEntityID id, Point3f position, EntityBounds bounds,
                                     Forest<K, LongEntityID, String> f) {
                return first;
            }

            @Override
            public String shouldMigrate(LongEntityID id, String current, Point3f to,
                                        Forest<K, LongEntityID, String> f) {
                return to.x > SECOND ? second : null;
            }
        });
        return new String[] { first, second };
    }

    @Test
    void anUpdateWithinATreeLeavesTheEntityReached() {
        var trees = manager();
        var positions = new ArrayList<Point3f>();
        for (int i = 0; i <= 12; i++) {
            var position = spot(i);
            positions.add(position);
            entities.insert(new LongEntityID(i), "e" + i, position, null);
        }
        assertTrue(levels(at(trees[0]), PROBE).get(0) > 2, "fixture: the probe is deep");

        assertTrue(entities.updatePosition(PROBE, EMPTY));

        assertReached(at(trees[0]), PROBE, EMPTY);
    }

    @Test
    void anUpdateOfTheOnlyEntityUnderASplitPathLeavesItReached() {
        var trees = manager();
        for (int i = 0; i <= 12; i++) {
            entities.insert(new LongEntityID(i), "e" + i, spot(i), null);
        }
        for (int i = 1; i <= 12; i++) {
            assertTrue(entities.remove(new LongEntityID(i)));
        }
        assertTrue(levels(at(trees[0]), PROBE).get(0) > 2, "fixture: the probe is deep");
        var next = new Point3f(101, 101, 101);

        entities.updatePosition(PROBE, next);

        assertReached(at(trees[0]), PROBE, next);
    }

    @Test
    void aMigrationLeavesTheEntityReached() {
        var trees = manager();
        for (int i = 0; i <= 12; i++) {
            entities.insert(new LongEntityID(i), "e" + i, spot(i), null);
        }
        assertTrue(levels(at(trees[0]), PROBE).get(0) > 2, "fixture: the probe is deep");

        entities.updatePosition(PROBE, THERE);

        assertFalse(at(trees[0]).containsEntity(PROBE));
        assertReached(at(trees[1]), PROBE, THERE);
    }

    private DynamicForestManager<K, LongEntityID, String> dynamic() {
        entities = new ForestEntityManager<>(forest, ids);
        return new DynamicForestManager<>(forest, entities, () -> index(4, EntitySpanningPolicy.withSpanning()));
    }

    private void assertAllReached(List<Point3f> positions) {
        for (int i = 0; i < positions.size(); i++) {
            var id = new LongEntityID(i);
            var holders = forest.getAllTrees()
                                .stream()
                                .filter(tree -> tree.getSpatialIndex().containsEntity(id))
                                .toList();
            assertEquals(1, holders.size(), "one tree holds " + id);
            assertReached(holders.get(0).getSpatialIndex(), id, positions.get(i));
        }
    }

    @Test
    void theEntitiesASplitCopiesAreReached() {
        var manager = dynamic();
        var source = tree("source");
        var positions = cluster(at(source));

        assertTrue(manager.splitTree(forest.getTree(source)));

        assertNull(forest.getTree(source));
        assertAllReached(positions);
    }

    @Test
    void theEntitiesAMergeCopiesAreReached() {
        var manager = dynamic();
        var source = tree("source");
        var target = tree("target");
        var positions = cluster(at(source));

        assertTrue(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, source), target)));

        assertAllReached(positions);
    }

    @Test
    void theEntitiesARemovalCopiesAreReached() {
        var manager = dynamic();
        var source = tree("source");
        var target = tree("target");
        var positions = cluster(at(source));

        assertTrue(manager.removeTree(source, target));

        assertAllReached(positions);
    }

    @Test
    void aSpanningEntityAMergeCopiesIsReached() {
        var manager = dynamic();
        var source = tree("source");
        var target = tree("target");
        cluster(at(source));
        var spanning = new LongEntityID(99);
        var position = new Point3f(101, 101, 101);
        at(source).insert(spanning, position, levels(at(source), PROBE).get(0), "wide",
                          new EntityBounds(new Point3f(100, 100, 100), new Point3f(5000, 600, 600)));
        assertTrue(at(source).getEntitySpanCount(spanning) > 1, "fixture: it spans");
        assertReached(at(source), spanning, position);

        assertTrue(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, source), target)));

        assertReached(at(target), spanning, position);
    }

    @Test
    void aSpanningEntityKeepsItsSpanWhereTheTreeIsSplitAndIsReachedWhereItIsNot() {
        var trees = manager();
        var positions = new ArrayList<Point3f>();
        for (int i = 0; i <= 12; i++) {
            var position = spot(i);
            positions.add(position);
            entities.insert(new LongEntityID(i), "e" + i, position, null);
        }
        var first = at(trees[0]);
        var spanning = new LongEntityID(99);
        var start = new Point3f(101, 101, 101);
        entities.insert(spanning, "wide", start,
                        new EntityBounds(new Point3f(100, 100, 100), new Point3f(5000, 600, 600)));
        first.updateEntity(spanning, start, levels(first, PROBE).get(0));
        assertTrue(first.getEntitySpanCount(spanning) > 1, "fixture: it spans");

        var near = new Point3f(102, 102, 102);
        entities.updatePosition(spanning, near);

        assertTrue(first.getEntitySpanCount(spanning) > 1, "still spanning where the tree is split");
        assertTrue(levels(first, spanning).get(0) > 2, "in the cells of the level the tree is split to");
        assertReached(first, spanning, near);

        entities.updatePosition(spanning, EMPTY);

        assertReached(first, spanning, EMPTY);
    }

    @Test
    void aPositionOutsideTheDomainHasNoLevelFromTheRoot() {
        var tree = at(tree("only"));
        cluster(tree);

        assertEquals(0, tree.levelFromRoot(new Point3f(-5, -5, -5), (byte) 10));
        assertTrue(tree.levelFromRoot(new Point3f(100, 100, 100), (byte) 3) == 3, "stops at the depth asked for");
    }
}
