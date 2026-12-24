// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.params.ParameterizedTest;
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

    private static final int COUNT = 150;

    private final Random                                                                       random = new Random(7);
    private final SequentialLongIDGenerator                                                    ids    = new SequentialLongIDGenerator();
    private final Forest<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String>              forest = new Forest<>();
    private       ForestEntityManager<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String> entities;
    private       boolean                                                                      migrating;

    private static Tetree<LongEntityID, String> index() {
        return new Tetree<>(new SequentialLongIDGenerator(), 4, (byte) 21);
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
        return new DynamicForestManager<>(forest, entities, TetreeForestFacePointTest::index);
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
}
