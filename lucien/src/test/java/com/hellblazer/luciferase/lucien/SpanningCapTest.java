// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.CubicBounds;
import com.hellblazer.luciferase.lucien.forest.DynamicForestManager;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ForestEntityManager;
import com.hellblazer.luciferase.lucien.forest.ForestLoadBalancer;
import com.hellblazer.luciferase.lucien.forest.TreeMetadata;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.HashMap;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A box is spanned over cells only where it has at most {@link Constants#MAX_SPANNING_CELLS} of them at the level to
 * be used, inside the domain or past it. Over that it is held in one node, and the queries that go by boxes look at it
 * directly. The boxes here lie inside the domain and have some 10^16 cells at {@link #LEVEL}: a path that enumerated
 * them would run out of time or heap, and a path that completes is asserted by the number of nodes it files in.
 */
@Timeout(60)
class SpanningCapTest {
    /** Unit cells. */
    private static final byte         LEVEL = 21;
    private static final LongEntityID ID    = new LongEntityID(1_000);
    private static final LongEntityID OTHER = new LongEntityID(1_001);
    private static final Point3f      AT    = new Point3f(1_000_001, 1_000_003, 1_000_007);

    enum Kind {
        OCTREE(200), SFC(200), TETREE(112);

        /**
         * The box's side in units of 1024, chosen so that the cells of level 9, 4096 wide, are under the cap and those
         * of level 10 over it; a tetree has six tetrahedra to a cube.
         */
        final int side;

        Kind(int side) {
            this.side = side;
        }

        @SuppressWarnings("unchecked")
        <K extends SpatialKey<K>> AbstractSpatialIndex<K, LongEntityID, String> index() {
            var ids = new SequentialLongIDGenerator();
            var policy = EntitySpanningPolicy.withSpanning();
            return (AbstractSpatialIndex<K, LongEntityID, String>) switch (this) {
                case OCTREE -> new Octree<LongEntityID, String>(ids, 4, (byte) 21, policy);
                case SFC -> new SFCArrayIndex<LongEntityID, String>(ids, 4, (byte) 21, policy);
                case TETREE -> new Tetree<LongEntityID, String>(ids, 4, (byte) 21, policy);
            };
        }

        EntityBounds box() {
            return new EntityBounds(AT, side * 512f);
        }

        /** A small cube in a corner of the box, far from its position. */
        Spatial.Cube corner() {
            var box = box();
            return new Spatial.Cube(box.getMinX() + 10, box.getMinY() + 10, box.getMinZ() + 10, 5);
        }

        Point3f inCorner() {
            var box = box();
            return new Point3f(box.getMinX() + 12, box.getMinY() + 12, box.getMinZ() + 12);
        }
    }

    /**
     * Entities either side of a point at every scale, and then one across the domain, so that the split of the root
     * cascades down around the point.
     */
    private static void splitAround(AbstractSpatialIndex<?, LongEntityID, String> tree, Point3f at) {
        long next = 1;
        for (int i = 0; i < 20; i++) {
            for (var sign : new int[] { 1, -1 }) {
                var offset = sign * (1 << i);
                for (var near : List.of(new Point3f(at.x + offset, at.y, at.z), new Point3f(at.x, at.y + offset, at.z),
                                        new Point3f(at.x, at.y, at.z + offset))) {
                    if (near.x >= 0 && near.y >= 0 && near.z >= 0 && near.x < 1 << 21 && near.y < 1 << 21
                    && near.z < 1 << 21) {
                        tree.insert(new LongEntityID(next++), near, (byte) 0, "near");
                    }
                }
            }
        }
        tree.insert(new LongEntityID(next), new Point3f(2_000_000, 2_000_000, 2_000_000), (byte) 0, "across");
    }

    private static List<Integer> levels(AbstractSpatialIndex<?, LongEntityID, String> tree, LongEntityID id) {
        return tree.getEntityLocations(id).stream().map(key -> (int) key.getLevel()).sorted().toList();
    }

    /** One node, and no more than a second for its position where the tree is split below the level asked for. */
    private static void assertOneNode(AbstractSpatialIndex<?, LongEntityID, String> tree, LongEntityID id) {
        var nodes = tree.getEntitySpanCount(id);
        assertTrue(nodes == 1 || nodes == 2, () -> nodes + " nodes, at levels " + levels(tree, id));
    }

    /** By its box far from its position, and by its position. */
    private static void assertFound(AbstractSpatialIndex<?, LongEntityID, String> tree, Kind kind, LongEntityID id) {
        var cube = kind.corner();
        if (!tree.containsEntity(OTHER)) {
            // At the finest level: a tetree's one cell at level 0 does not hold every point of the domain
            tree.insert(OTHER, kind.inCorner(), (byte) 21, "other");
        }
        assertTrue(tree.entitiesInRegion(cube).contains(id), "entitiesInRegion");
        assertTrue(tree.findCollisionsInRegion(cube)
                       .stream()
                       .anyMatch(pair -> id.equals(pair.entityId1()) || id.equals(pair.entityId2())),
                   "findCollisionsInRegion");
        assertTrue(tree.planeIntersectAll(Plane3D.parallelToYZ(kind.inCorner().x))
                       .stream()
                       .anyMatch(met -> id.equals(met.entityId())), "planeIntersectAll");
        // Where no walk from the root reaches it, a lookup finds it at the level it is held at
        var level = tree.isReachedFromRoot(id) ? tree.levelFromRoot(AT, (byte) 21)
                                               : tree.getEntityLocations(id).iterator().next().getLevel();
        assertTrue(tree.lookup(AT, level).contains(id),
                   "lookup at its position, level " + level + ", held " + tree.getEntityLocations(id));
        assertTrue(tree.kNearestNeighbors(AT, 1, Float.MAX_VALUE).contains(id), "nearest neighbours");
    }

    @ParameterizedTest
    @EnumSource
    void aBoxOverTheCapInsideTheDomainIsFiledInOneNode(Kind kind) {
        insertAndUpdate(kind);
    }

    private static <K extends SpatialKey<K>> void insertAndUpdate(Kind kind) {
        AbstractSpatialIndex<K, LongEntityID, String> index = kind.index();

        index.insert(ID, AT, LEVEL, "a", kind.box());

        assertOneNode(index, ID);
        assertFound(index, kind, ID);
        index.updateEntity(ID, AT, LEVEL);
        assertOneNode(index, ID);
        assertFound(index, kind, ID);
    }

    @ParameterizedTest
    @EnumSource
    void aBatchFilesABoxOverTheCapInOneNode(Kind kind) {
        batch(kind);
    }

    private static <K extends SpatialKey<K>> void batch(Kind kind) {
        AbstractSpatialIndex<K, LongEntityID, String> index = kind.index();

        var id = index.insertBatchWithSpanning(List.of(kind.box()), List.of("a"), LEVEL).get(0);

        assertOneNode(index, id);
        assertFound(index, kind, id);
    }

    @Test
    void aPyramidBoxOverTheCapIsFoundByItsBox() {
        var index = new PyramidIndex<LongEntityID, String>(new SequentialLongIDGenerator(), 4, (byte) 21,
                                                           EntitySpanningPolicy.withSpanning());

        index.insert(ID, AT, LEVEL, "a", Kind.OCTREE.box());

        assertOneNode(index, ID);
        assertFound(index, Kind.OCTREE, ID);
    }

    /** As a copy of it arrives: coarse in an unsplit tree, then spanned again as the tree splits. */
    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "TETREE" })
    void aSplitDoesNotSpanABoxBelowTheLevelTheCapAllows(Kind kind) {
        respan(kind);
    }

    private static <K extends SpatialKey<K>> void respan(Kind kind) {
        AbstractSpatialIndex<K, LongEntityID, String> index = kind.index();
        index.insertFromRoot(ID, AT, LEVEL, "a", kind.box());
        assertEquals(List.of(0), levels(index, ID), "fixture: one root cell in an unsplit tree");

        splitAround(index, AT);

        assertTrue(levels(index, ID).stream().allMatch(level -> level > 0 && level <= 9),
                   "as far as the cap allows: " + levels(index, ID));
        assertTrue(index.getEntitySpanCount(ID) < 500, "nodes: " + index.getEntitySpanCount(ID));
        assertFound(index, kind, ID);
    }

    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "TETREE" })
    void anUnreachedCopyIsFiledAtTheLevelItIsHeld(Kind kind) {
        unreachedCopy(kind);
    }

    private static <K extends SpatialKey<K>> void unreachedCopy(Kind kind) {
        AbstractSpatialIndex<K, LongEntityID, String> source = kind.index();
        AbstractSpatialIndex<K, LongEntityID, String> target = kind.index();
        source.insert(ID, AT, (byte) 8, "a", kind.box());
        assertFalse(source.isReachedFromRoot(ID), "fixture: nothing is split above it");
        var cells = source.getEntityLocations(ID);
        assertTrue(cells.size() > 1, "fixture: spanned");
        // Held coarser than it is recorded as spanned, which no walk from a root bounds
        source.getEntityManager().setSpanLevel(ID, LEVEL);

        balance(source, target);

        assertEquals(cells, target.getEntityLocations(ID), "filed as it was held, at levels " + levels(target, ID));
        assertEquals(LEVEL, target.getEntityManager().getSpanLevel(ID), "and recorded as before");
    }

    @ParameterizedTest
    @EnumSource
    void aBalancerMoveKeepsABoxOverTheCapInOneNode(Kind kind) {
        balancerMove(kind);
    }

    private static <K extends SpatialKey<K>> void balancerMove(Kind kind) {
        AbstractSpatialIndex<K, LongEntityID, String> source = kind.index();
        AbstractSpatialIndex<K, LongEntityID, String> target = kind.index();
        source.insert(ID, AT, LEVEL, "a", kind.box());
        splitAround(source, AT);
        splitAround(target, AT);
        // The points that split the source have the same IDs in the target; only the box moves

        balance(source, target);

        assertOneNode(target, ID);
        assertFound(target, kind, ID);
    }

    @ParameterizedTest
    @EnumSource
    void aForestMigrationKeepsABoxOverTheCapInOneNode(Kind kind) {
        migration(kind);
    }

    private static <K extends SpatialKey<K>> void migration(Kind kind) {
        var forest = new Forest<K, LongEntityID, String>();
        var first = addTree(forest, kind);
        var second = addTree(forest, kind);
        var entities = new ForestEntityManager<K, LongEntityID, String>(
        forest, new SequentialLongIDGenerator(), new ForestEntityManager.TreeAssignmentStrategy<>() {
            @Override
            public String selectTree(LongEntityID id, Point3f position, EntityBounds bounds,
                                     Forest<K, LongEntityID, String> f) {
                return first;
            }

            @Override
            public String shouldMigrate(LongEntityID id, String current, Point3f to,
                                        Forest<K, LongEntityID, String> f) {
                return to.x > AT.x ? second : null;
            }
        });
        var from = forest.getTree(first).getSpatialIndex();
        var to = forest.getTree(second).getSpatialIndex();
        entities.insert(ID, "a", AT, kind.box());
        // The manager inserts at level 0; this records it as spanned at a level where it is over the cap
        from.updateEntity(ID, AT, LEVEL);
        splitAround(to, AT);

        assertTrue(entities.updatePosition(ID, new Point3f(AT.x + 64, AT.y, AT.z)));
        assertTrue(to.containsEntity(ID), "fixture: migrated");
        assertTrue(entities.updatePosition(ID, AT));

        assertOneNode(to, ID);
        assertFound(to, kind, ID);
    }

    @ParameterizedTest
    @EnumSource
    void aForestMergeKeepsABoxOverTheCapInOneNode(Kind kind) {
        merge(kind);
    }

    private static <K extends SpatialKey<K>> void merge(Kind kind) {
        var forest = new Forest<K, LongEntityID, String>();
        var source = addTree(forest, kind);
        var target = addTree(forest, kind);
        var manager = new DynamicForestManager<>(forest, new ForestEntityManager<>(forest, new SequentialLongIDGenerator()),
                                                 () -> kind.<K>index());
        var from = forest.getTree(source).getSpatialIndex();
        var to = forest.getTree(target).getSpatialIndex();
        from.insert(ID, AT, LEVEL, "a", kind.box());
        splitAround(to, AT);

        assertTrue(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, source), target)));

        assertOneNode(to, ID);
        assertFound(to, kind, ID);
    }

    private static <K extends SpatialKey<K>> String addTree(Forest<K, LongEntityID, String> forest, Kind kind) {
        var box = new EntityBounds(new Point3f(0, 0, 0), new Point3f((1 << 21) - 1, (1 << 21) - 1, (1 << 21) - 1));
        var id = forest.addTree(kind.<K>index(), TreeMetadata.builder()
                                                            .name(kind.name())
                                                            .treeType(kind == Kind.TETREE ? TreeMetadata.TreeType.TETREE
                                                                                          : TreeMetadata.TreeType.OCTREE)
                                                            .property("initialBounds", new CubicBounds(box))
                                                            .build());
        forest.getTree(id).expandGlobalBounds(box);
        return id;
    }

    private static <K extends SpatialKey<K>> void balance(AbstractSpatialIndex<K, LongEntityID, String> source,
                                                          AbstractSpatialIndex<K, LongEntityID, String> target) {
        var trees = new HashMap<Integer, SpatialIndex<K, LongEntityID, String>>();
        trees.put(0, source);
        trees.put(1, target);
        new ForestLoadBalancer<K, LongEntityID, String>().executeMigration(
        new ForestLoadBalancer.MigrationPlan<>(0, 1, Set.of(ID), 0.5), trees, (id, out) -> out.set(AT));
        assertTrue(target.containsEntity(ID), "fixture: moved");
    }
}
