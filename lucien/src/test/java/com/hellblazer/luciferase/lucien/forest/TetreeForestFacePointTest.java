// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.TreeLevels;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A point on a face that two tetrahedra share: the cell a subdivision files it in need not be the one that locating it
 * names. Entities at such points, all over the domain, are still found after every forest move.
 */
class TetreeForestFacePointTest {

    enum Face {
        Y_EQUALS_Z, X_EQUALS_Y, CELL_FACE;

        Point3f point(Random random) {
            float a = random.nextInt(1 << 21), b = random.nextInt(1 << 21), c = random.nextInt(1 << 21);
            return switch (this) {
                case Y_EQUALS_Z -> new Point3f(a, b, b);
                case X_EQUALS_Y -> new Point3f(a, a, c);
                case CELL_FACE -> new Point3f(random.nextInt(32) << 16, b, c);
            };
        }
    }

    /** A box for an entity at a position: beside it, or off its centre under the memory-efficient strategy. */
    enum Boxed {
        OFFSET, MEMORY;

        EntitySpanningPolicy policy() {
            return this == OFFSET ? EntitySpanningPolicy.withSpanning() : EntitySpanningPolicy.memoryOptimized();
        }

        EntityBounds around(Point3f p) {
            float low = this == OFFSET ? 3000 : -100, high = this == OFFSET ? 3300 : 100_000;
            return new EntityBounds(new Point3f(p.x + low, p.y + low, p.z + low),
                                    new Point3f(p.x + high, p.y + high, p.z + high));
        }
    }

    private static final int COUNT   = 150;
    /** The first ID of the bounded entities, above those of the points that split the trees. */
    private static final int BOUNDED = 1000;

    private final Random                                                                       random = new Random(7);
    private final SequentialLongIDGenerator                                                    ids    = new SequentialLongIDGenerator();
    private final Forest<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String>              forest = new Forest<>();
    private       ForestEntityManager<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String> entities;
    private       boolean                                                                      migrating;
    private       EntitySpanningPolicy                                                         policy = new EntitySpanningPolicy();

    private Tetree<LongEntityID, String> index() {
        return new Tetree<>(new SequentialLongIDGenerator(), 4, (byte) 21, policy);
    }

    private List<Point3f> points(Face face) {
        var points = new ArrayList<Point3f>();
        for (int i = 0; i < COUNT; i++) {
            points.add(face.point(random));
        }
        return points;
    }

    private String tree(String name) {
        var box = new EntityBounds(new Point3f(0, 0, 0), new Point3f((1 << 21) - 1, (1 << 21) - 1, (1 << 21) - 1));
        var id = forest.addTree(index(), TreeMetadata.builder()
                                                     .name(name)
                                                     .treeType(TreeMetadata.TreeType.TETREE)
                                                     .property("initialBounds", new CubicBounds(box))
                                                     .build());
        forest.getTree(id).expandGlobalBounds(box);
        return id;
    }

    private static void fill(SpatialIndex<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String> tree,
                             List<Point3f> points) {
        for (int i = 0; i < points.size(); i++) {
            tree.insert(new LongEntityID(i), points.get(i), (byte) 0, "e" + i);
        }
    }

    /** All four lookups, counted so that a failure says how many of each missed. */
    private static void assertAllFound(java.util.function.Function<LongEntityID, AbstractSpatialIndex<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String>> holder,
                                       List<Point3f> points) {
        int root = 0, level = 0, nearest = 0, region = 0;
        for (int i = 0; i < points.size(); i++) {
            var id = new LongEntityID(i);
            var p = points.get(i);
            var tree = holder.apply(id);
            var locations = tree.getEntityLocations(id);
            assertFalse(locations.isEmpty(), id + " is in a node");
            root += tree.lookup(p, (byte) 0).contains(id) ? 0 : 1;
            level += locations.stream().allMatch(key -> tree.lookup(p, key.getLevel()).contains(id)) ? 0 : 1;
            nearest += tree.kNearestNeighbors(p, 1, Float.MAX_VALUE).contains(id) ? 0 : 1;
            var cube = new Spatial.Cube(Math.max(0, p.x - 1), Math.max(0, p.y - 1), Math.max(0, p.z - 1), 2);
            region += tree.entitiesInRegion(cube).contains(id) ? 0 : 1;
        }
        assertEquals("root=0 level=0 nearest=0 region=0",
                     "root=" + root + " level=" + level + " nearest=" + nearest + " region=" + region, "missed");
    }

    private void assertAllFoundInForest(List<Point3f> points) {
        assertAllFound(id -> {
            var holders = forest.getAllTrees()
                                .stream()
                                .filter(tree -> tree.getSpatialIndex().containsEntity(id))
                                .toList();
            assertEquals(1, holders.size(), "one tree holds " + id);
            return holders.get(0).getSpatialIndex();
        }, points);
    }

    private String[] twoTrees() {
        var first = tree("first");
        var second = tree("second");
        entities = new ForestEntityManager<>(forest, ids, new ForestEntityManager.TreeAssignmentStrategy<>() {
            @Override
            public String selectTree(LongEntityID id, Point3f position, EntityBounds bounds,
                                     Forest<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String> f) {
                return first;
            }

            @Override
            public String shouldMigrate(LongEntityID id, String current, Point3f to,
                                        Forest<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String> f) {
                return migrating ? second : null;
            }
        });
        return new String[] { first, second };
    }

    private void updateAll(Face face) {
        var from = points(face);
        for (int i = 0; i < COUNT; i++) {
            entities.insert(new LongEntityID(i), "e" + i, from.get(i), null);
        }
        var to = points(face);
        for (int i = 0; i < COUNT; i++) {
            assertTrue(entities.updatePosition(new LongEntityID(i), to.get(i)));
        }
        assertAllFoundInForest(to);
    }

    @ParameterizedTest
    @EnumSource
    void afterUpdates(Face face) {
        twoTrees();
        updateAll(face);
    }

    @ParameterizedTest
    @EnumSource
    void afterMigrations(Face face) {
        var trees = twoTrees();
        migrating = true;
        updateAll(face);
        assertEquals(0, forest.getTree(trees[0]).getSpatialIndex().entityCount());
    }

    private DynamicForestManager<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String> dynamic() {
        entities = new ForestEntityManager<>(forest, ids);
        return new DynamicForestManager<>(forest, entities, this::index);
    }

    @ParameterizedTest
    @EnumSource
    void afterASplit(Face face) {
        var manager = dynamic();
        var source = tree("source");
        var points = points(face);
        fill(forest.getTree(source).getSpatialIndex(), points);

        assertTrue(manager.splitTree(forest.getTree(source)));

        assertAllFoundInForest(points);
    }

    @ParameterizedTest
    @EnumSource
    void afterAMerge(Face face) {
        var manager = dynamic();
        var source = tree("source");
        var target = tree("target");
        var points = points(face);
        fill(forest.getTree(source).getSpatialIndex(), points);

        assertTrue(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, source), target)));

        assertAllFoundInForest(points);
    }

    @ParameterizedTest
    @EnumSource
    void afterARemoval(Face face) {
        var manager = dynamic();
        var source = tree("source");
        var target = tree("target");
        var points = points(face);
        fill(forest.getTree(source).getSpatialIndex(), points);

        assertTrue(manager.removeTree(source, target));

        assertAllFoundInForest(points);
    }

    @ParameterizedTest
    @EnumSource
    void afterABalancerMigration(Face face) {
        var source = index();
        var target = index();
        var points = points(face);
        fill(source, points);
        var positions = new HashMap<LongEntityID, Point3f>();
        for (int i = 0; i < COUNT; i++) {
            positions.put(new LongEntityID(i), points.get(i));
        }
        var trees = new HashMap<Integer, SpatialIndex<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String>>();
        trees.put(0, source);
        trees.put(1, target);
        var all = LongStream.range(0, COUNT).mapToObj(LongEntityID::new).collect(Collectors.toSet());

        new ForestLoadBalancer<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String>().executeMigration(
        new ForestLoadBalancer.MigrationPlan<>(0, 1, all, 0.5), trees, (id, out) -> out.set(positions.get(id)));

        assertAllFound(id -> target, points);
    }

    private static void assertReachedFromRoot(AbstractSpatialIndex<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String> tree,
                                              LongEntityID id, Point3f p, int[] missed) {
        missed[0] += tree.lookup(p, (byte) 0).contains(id) ? 0 : 1;
        missed[1] += tree.isReachedFromRoot(id) ? 0 : 1;
    }

    private static void assertNoneMissed(int[] missed) {
        assertEquals("lookup=0 reached=0", "lookup=" + missed[0] + " reached=" + missed[1], "missed");
    }

    /** The reviewer's case: a box beside a point on the face y = z of a split tree. */
    @Test
    void anOffsetBoxAtAFacePointIsInsertedWhereTheRootReachesIt() {
        policy = EntitySpanningPolicy.withSpanning();
        var tree = index();
        var spread = new Random(3);
        for (int i = 0; i < 12; i++) {
            tree.insert(new LongEntityID(i), new Point3f(spread.nextInt(1 << 21), spread.nextInt(1 << 21),
                                                         spread.nextInt(1 << 21)), (byte) 0, "e" + i);
        }
        var p = new Point3f(1_703_936, 262_144, 1_048_576);
        var id = new LongEntityID(BOUNDED);

        tree.insertFromRoot(id, p, (byte) 21, "b", Boxed.OFFSET.around(p));

        var missed = new int[2];
        assertReachedFromRoot(tree, id, p, missed);
        assertNoneMissed(missed);
    }

    /** An insert at the level the tree is split to around the position, on every face. */
    @ParameterizedTest
    @EnumSource
    void aBoundedEntityInsertedAtAFacePointIsReachedFromTheRoot(Boxed boxed) {
        policy = boxed.policy();
        var missed = new int[2];
        for (var face : Face.values()) {
            var tree = index();
            fill(tree, points(face));
            var points = points(face);
            for (int i = 0; i < COUNT; i++) {
                var id = new LongEntityID(BOUNDED + i);
                var p = points.get(i);
                tree.insert(id, p, TreeLevels.levelFromRoot(tree, p, (byte) 21), "b", boxed.around(p));
                assertReachedFromRoot(tree, id, p, missed);
            }
        }
        assertNoneMissed(missed);
    }

    /**
     * A box over the cap is in one node, which has to be on the way from the root as well: inserted alone, and by the
     * batch, which files each entity at the centre of its box.
     */
    @Test
    void aBoxOverTheCapAtAFacePointIsReachedFromTheRoot() {
        policy = EntitySpanningPolicy.withSpanning();
        var huge = new EntityBounds(new Point3f(0, 0, 0), new Point3f((1 << 21) + 10, (1 << 21) + 10, (1 << 21) + 10));
        var missed = new int[2];
        for (var face : Face.values()) {
            for (var p : points(face).subList(0, 20)) {
                var tree = index();
                long next = 0;
                for (int i = 0; i < 20; i++) {
                    for (var sign : new int[] { 1, -1 }) {
                        var offset = sign * (1 << i);
                        for (var near : List.of(new Point3f(p.x + offset, p.y, p.z), new Point3f(p.x, p.y + offset, p.z),
                                                new Point3f(p.x, p.y, p.z + offset))) {
                            if (near.x >= 0 && near.y >= 0 && near.z >= 0 && near.x < 1 << 21 && near.y < 1 << 21
                            && near.z < 1 << 21) {
                                tree.insert(new LongEntityID(next++), near, (byte) 0, "near");
                            }
                        }
                    }
                }
                var across = p.x > 1 << 20 ? 5 : 2_000_000;
                tree.insert(new LongEntityID(next), new Point3f(across, across, across), (byte) 0, "across");
                var level = TreeLevels.levelFromRoot(tree, p, (byte) 21);
                assertTrue(level >= 7, "fixture: split deep enough to be over the cap, not " + level);
                var id = new LongEntityID(BOUNDED);

                tree.insert(id, p, level, "b", huge);
                var centred = new EntityBounds(new Point3f(p.x - 4_194_304, p.y - 4_194_304, p.z - 4_194_304),
                                               new Point3f(p.x + 4_194_304, p.y + 4_194_304, p.z + 4_194_304));
                var batched = tree.insertBatchWithSpanning(List.of(centred), List.of("c"), level).get(0);

                assertReachedFromRoot(tree, id, p, missed);
                assertReachedFromRoot(tree, batched, p, missed);
            }
        }
        assertNoneMissed(missed);
    }

    /** Points that split the tree, then bounded entities filed from the root among them. */
    private List<Point3f> fillBounded(AbstractSpatialIndex<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String> tree,
                                      Boxed boxed, Face face) {
        fill(tree, points(face));
        var points = points(face);
        for (int i = 0; i < COUNT; i++) {
            var p = points.get(i);
            tree.insertFromRoot(new LongEntityID(BOUNDED + i), p, (byte) 21, "b", boxed.around(p));
        }
        return points;
    }

    private void assertBoundedReachedInForest(List<Point3f> points) {
        var missed = new int[2];
        for (int i = 0; i < COUNT; i++) {
            var id = new LongEntityID(BOUNDED + i);
            var holders = forest.getAllTrees()
                                .stream()
                                .filter(tree -> tree.getSpatialIndex().containsEntity(id))
                                .toList();
            assertEquals(1, holders.size(), "one tree holds " + id);
            assertReachedFromRoot((AbstractSpatialIndex<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String>) holders.get(
            0).getSpatialIndex(), id, points.get(i), missed);
        }
        assertNoneMissed(missed);
    }

    enum Move {
        SPLIT, MERGE, REMOVAL
    }

    @ParameterizedTest
    @CsvSource({ "OFFSET, SPLIT", "OFFSET, MERGE", "OFFSET, REMOVAL", "MEMORY, SPLIT", "MEMORY, MERGE",
                 "MEMORY, REMOVAL" })
    void boundedEntitiesAreReachedAfterAMove(Boxed boxed, Move move) {
        policy = boxed.policy();
        for (var face : Face.values()) {
            var manager = dynamic();
            var source = tree("source-" + face);
            var points = fillBounded(forest.getTree(source).getSpatialIndex(), boxed, face);
            switch (move) {
                case SPLIT -> assertTrue(manager.splitTree(forest.getTree(source)));
                case MERGE -> {
                    var target = tree("target-" + face);
                    assertTrue(manager.mergeTrees(
                    new DynamicForestManager.MergeGroup(List.of(target, source), target)));
                }
                case REMOVAL -> assertTrue(manager.removeTree(source, tree("target-" + face)));
            }

            assertBoundedReachedInForest(points);
            forest.getAllTrees().forEach(tree -> tree.getSpatialIndex().getEntityManager().clear());
            forest.getAllTrees().stream().map(TreeNode::getTreeId).toList().forEach(forest::removeTree);
        }
    }

    @ParameterizedTest
    @EnumSource
    void boundedEntitiesAreReachedAfterAMigration(Boxed boxed) {
        policy = boxed.policy();
        var trees = twoTrees();
        var first = forest.getTree(trees[0]).getSpatialIndex();
        var second = forest.getTree(trees[1]).getSpatialIndex();
        for (var face : Face.values()) {
            var from = points(face);
            var to = points(face);
            // The points that split both trees go in under IDs below BOUNDED
            fill(first, points(face));
            fill(second, points(face));
            migrating = false;
            for (int i = 0; i < COUNT; i++) {
                var id = new LongEntityID(BOUNDED + i);
                var p = from.get(i);
                entities.insert(id, "b", p, boxed.around(p));
                first.updateEntity(id, p, TreeLevels.levelFromRoot((AbstractSpatialIndex<?, ?, ?>) first, p, (byte) 21));
            }
            migrating = true;

            for (int i = 0; i < COUNT; i++) {
                assertTrue(entities.updatePosition(new LongEntityID(BOUNDED + i), to.get(i)));
            }

            assertBoundedReachedInForest(to);
            for (int i = 0; i < COUNT; i++) {
                assertTrue(entities.remove(new LongEntityID(BOUNDED + i)));
                first.removeEntity(new LongEntityID(i));
                second.removeEntity(new LongEntityID(i));
            }
        }
    }

    @ParameterizedTest
    @EnumSource
    void boundedEntitiesAreReachedAfterABalancerMigration(Boxed boxed) {
        policy = boxed.policy();
        for (var face : Face.values()) {
            var source = index();
            var target = index();
            var points = fillBounded(source, boxed, face);
            fill(target, points(face).stream().toList());
            var positions = new HashMap<LongEntityID, Point3f>();
            for (int i = 0; i < COUNT; i++) {
                positions.put(new LongEntityID(BOUNDED + i), points.get(i));
            }
            var trees = new HashMap<Integer, SpatialIndex<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String>>();
            trees.put(0, source);
            trees.put(1, target);
            // The points of the source go first, so that neither tree is left to hold an ID twice
            for (int i = 0; i < COUNT; i++) {
                source.removeEntity(new LongEntityID(i));
            }

            new ForestLoadBalancer<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String>().executeMigration(
            new ForestLoadBalancer.MigrationPlan<>(0, 1, positions.keySet(), 0.5), trees,
            (id, out) -> out.set(positions.get(id)));

            var missed = new int[2];
            positions.forEach((id, p) -> assertReachedFromRoot(target, id, p, missed));
            assertNoneMissed(missed);
        }
    }
}
