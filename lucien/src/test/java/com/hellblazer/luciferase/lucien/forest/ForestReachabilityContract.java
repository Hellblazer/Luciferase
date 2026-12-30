// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.TreeLevels;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;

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
    /** The spanning policy of the trees a test makes. */
    private       EntitySpanningPolicy                         policy = EntitySpanningPolicy.withSpanning();

    enum Spanning {
        ALWAYS, ADAPTIVE, MEMORY;

        EntitySpanningPolicy policy() {
            return switch (this) {
                case ALWAYS -> EntitySpanningPolicy.withSpanning();
                case ADAPTIVE -> EntitySpanningPolicy.adaptive();
                case MEMORY -> EntitySpanningPolicy.memoryOptimized();
            };
        }
    }

    abstract AbstractSpatialIndex<K, LongEntityID, String> index(int maxEntitiesPerNode, byte maxDepth,
                                                                 EntitySpanningPolicy policy);

    abstract TreeMetadata.TreeType type();

    private String tree(String name) {
        return tree(name, (byte) 21);
    }

    private String tree(String name, byte depth) {
        var box = new EntityBounds(new Point3f(0, 0, 0), new Point3f((1 << 21) - 1, (1 << 21) - 1, (1 << 21) - 1));
        var id = forest.addTree(index(4, depth, policy), TreeMetadata.builder()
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
        assertTrue(tree.kNearestNeighbors(at, 1, Float.MAX_VALUE).contains(id), "nearest neighbours");
        assertTrue(tree.entitiesInRegion(new Spatial.Cube(at.x - 1, at.y - 1, at.z - 1, 2)).contains(id), "region");
    }

    /** Entities go into the first tree, and move to the second past {@link #SECOND}. */
    private String[] manager() {
        return manager((byte) 21);
    }

    private String[] manager(byte secondDepth) {
        var first = tree("first");
        var second = tree("second", secondDepth);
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
        return new DynamicForestManager<>(forest, entities, () -> index(4, (byte) 21, policy));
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

        assertEquals(0, TreeLevels.levelFromRoot(tree, new Point3f(-5, -5, -5), (byte) 10));
        assertTrue(TreeLevels.levelFromRoot(tree, new Point3f(100, 100, 100), (byte) 3) == 3, "stops at the depth asked for");
    }

    private static final LongEntityID WIDE = new LongEntityID(99);
    private static final Point3f      FAR  = new Point3f(19_990, 590, 590);

    private static EntityBounds wideBox() {
        // Over two cells of the probe's level wide, so that the memory-efficient strategy spans it too
        return new EntityBounds(new Point3f(100, 100, 100), new Point3f(20_000, 600, 600));
    }

    /** Filed in more than one cell, of a level below the root, and found at the far end of its box. */
    private void assertSpansDeep(AbstractSpatialIndex<K, LongEntityID, String> tree, Point3f far) {
        assertTrue(tree.getEntitySpanCount(WIDE) > 1, "spans");
        var level = levels(tree, WIDE).get(0);
        var spannedAt = tree.getEntityManager().getSpanLevel(WIDE);
        assertTrue(spannedAt > 2, "recorded as spanned well below the root: " + spannedAt);
        assertTrue(levels(tree, WIDE).stream().anyMatch(l -> l > 2),
                   "in cells well below the root: " + levels(tree, WIDE));
        assertTrue(tree.getEntityLocations(WIDE)
                       .stream()
                       .noneMatch(key -> key.getLevel() < spannedAt && tree.hasChildren(key)),
                   "none left in a node split above that level: " + levels(tree, WIDE));
        assertTrue(tree.lookup(far, level).contains(WIDE), "far corner");
    }

    /** Spans the wide entity at the level of the probe's cell. */
    private void addWide(AbstractSpatialIndex<K, LongEntityID, String> tree) {
        var position = new Point3f(101, 101, 101);
        tree.insert(WIDE, position, levels(tree, PROBE).get(0), "wide", wideBox());
        assertSpansDeep(tree, FAR);
    }

    @Test
    void aSpanningEntityMovedThroughAnUnsplitPartOfATreeSpansAgain() {
        var trees = manager();
        for (int i = 0; i <= 12; i++) {
            entities.insert(new LongEntityID(i), "e" + i, spot(i), null);
        }
        var first = at(trees[0]);
        var start = new Point3f(101, 101, 101);
        entities.insert(WIDE, "wide", start, wideBox());
        first.updateEntity(WIDE, start, levels(first, PROBE).get(0));
        assertSpansDeep(first, FAR);

        entities.updatePosition(WIDE, EMPTY);
        assertTrue(levels(first, WIDE).get(0) <= 2, "fixture: coarse where the tree is not split");

        entities.updatePosition(WIDE, start);

        assertSpansDeep(first, FAR);
    }

    /** The wide entity alone in a tree merged into an empty one: one node, spanning nothing. */
    private String wideInAnUnsplitTree(DynamicForestManager<K, LongEntityID, String> manager) {
        var source = tree("source");
        var target = tree("target");
        cluster(at(source));
        addWide(at(source));
        for (int i = 0; i <= 12; i++) {
            at(source).removeEntity(new LongEntityID(i));
        }
        assertTrue(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, source), target)));
        assertEquals(1, at(target).getEntitySpanCount(WIDE),
                     "fixture: one node in the unsplit tree, not " + at(target).getEntityLocations(WIDE));
        return target;
    }

    @ParameterizedTest
    @EnumSource
    void aSpanningEntityCopiedIntoAnUnsplitTreeSpansAgainWhenCopiedIntoASplitOne(Spanning spanning) {
        policy = spanning.policy();
        var manager = dynamic();
        var unsplit = wideInAnUnsplitTree(manager);
        var deep = tree("deep");
        splitAround(at(deep), new Point3f(101, 101, 101));

        assertTrue(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(deep, unsplit), deep)));

        assertSpansDeep(at(deep), FAR);
    }

    /** The wide entity is merged first, into an empty target, which only the merge of the next source splits. */
    @ParameterizedTest
    @EnumSource
    void aSpanningEntityThatArrivesBeforeTheTreeIsSplitSpansAgainOnceItIs(Spanning spanning) {
        policy = spanning.policy();
        var manager = dynamic();
        var unsplit = wideInAnUnsplitTree(manager);
        var deep = tree("deep");
        var target = tree("merged");
        splitAround(at(deep), new Point3f(101, 101, 101));

        assertTrue(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, unsplit, deep), target)));

        assertSpansDeep(at(target), FAR);
    }

    @ParameterizedTest
    @EnumSource
    void theFarCornerStillFindsASpanningEntityOnceTheUnsplitTreeItWasCopiedIntoIsSplit(Spanning spanning) {
        policy = spanning.policy();
        var manager = dynamic();
        var unsplit = wideInAnUnsplitTree(manager);
        splitAround(at(unsplit), new Point3f(101, 101, 101));

        for (byte level = 0; level <= 12; level++) {
            assertTrue(at(unsplit).lookup(FAR, level).contains(WIDE), "far corner at level " + level);
        }
    }

    /**
     * Entities either side of a point at every scale, and then one across the domain: the split of the root that last
     * one brings cascades down, each level having some entity to send elsewhere, as a node declines to split when all
     * of its entities would go to one child.
     */
    private void splitAround(AbstractSpatialIndex<K, LongEntityID, String> tree, Point3f at) {
        long next = 200;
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
        var across = at.x > 1 << 20 ? 5 : 2_000_000;
        tree.insert(new LongEntityID(next), new Point3f(across, across, across), (byte) 0, "across");
        var depth = TreeLevels.levelFromRoot(tree, at, (byte) 21);
        assertTrue(depth >= Math.min(9, tree.getMaxDepth()), "fixture: split deep, not " + depth);
    }

    /** A split inside the index, with no move of the forest's, spans again what an unsplit tree filed at its root. */
    @ParameterizedTest
    @EnumSource
    void aSplitOfTheIndexSpansAgainWhatItFiledCoarser(Spanning spanning) {
        policy = spanning.policy();
        var unsplit = wideInAnUnsplitTree(dynamic());

        splitAround(at(unsplit), new Point3f(101, 101, 101));

        assertSpansDeep(at(unsplit), FAR);
    }

    /**
     * The tree is split deep in a far part of the box and not around the position, so the entity arrives coarse and
     * the nodes already split there have to pass it down, one below the next.
     */
    @ParameterizedTest
    @EnumSource
    void anArrivingSpanGoesDownWhereItsBoxReachesASplitPart(Spanning spanning) {
        policy = spanning.policy();
        var tree = at(tree("only"));
        splitAround(tree, FAR);
        var position = new Point3f(101, 101, 101);
        var spannedAt = (byte) 11;
        var walked = TreeLevels.levelFromRoot(tree, position, spannedAt);
        assertTrue(walked + 1 < TreeLevels.levelFromRoot(tree, FAR, spannedAt), "fixture: split further at the far corner");

        tree.insertFromRoot(WIDE, position, spannedAt, "wide", wideBox());

        assertTrue(tree.lookup(FAR, (byte) 0).contains(WIDE), "far corner");
        assertTrue(tree.getEntityLocations(WIDE)
                       .stream()
                       .noneMatch(key -> key.getLevel() < spannedAt && tree.hasChildren(key)),
                   "none left in a split node: " + levels(tree, WIDE));
    }

    /** What the balancer moved is known to the forest's later moves: the entity carries the level it was spanned at. */
    @ParameterizedTest
    @EnumSource
    void aSpanTheBalancerMovedIsSpannedAgainByAForestMerge(Spanning spanning) {
        policy = spanning.policy();
        var manager = dynamic();
        var source = tree("source");
        var mid = tree("mid");
        cluster(at(source));
        addWide(at(source));
        var trees = new HashMap<Integer, SpatialIndex<K, LongEntityID, String>>();
        trees.put(0, at(source));
        trees.put(1, at(mid));
        new ForestLoadBalancer<K, LongEntityID, String>().executeMigration(
        new ForestLoadBalancer.MigrationPlan<>(0, 1, Set.of(WIDE), 0.5), trees,
        (id, out) -> out.set(101, 101, 101));
        assertEquals(1, at(mid).getEntitySpanCount(WIDE), "fixture: one node in the unsplit tree");
        var deep = tree("deep");
        splitAround(at(deep), new Point3f(101, 101, 101));

        assertTrue(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(deep, mid), deep)));

        assertSpansDeep(at(deep), FAR);
    }

    /** A point entity is not spanned because its tree is split: only what was spanned carries a level. */
    @Test
    void aBoxThatFitsOneCellIsNotSpannedByASplitWithoutASpanningPolicy() {
        policy = new EntitySpanningPolicy();
        var tree = at(tree("only"));
        tree.insert(WIDE, new Point3f(101, 101, 101), (byte) 0, "wide", wideBox());

        splitAround(tree, new Point3f(101, 101, 101));

        assertEquals(1, tree.getEntitySpanCount(WIDE));
    }


    @Test
    void aSpanningMigrationKeepsItsSpan() {
        var trees = manager();
        for (int i = 0; i <= 12; i++) {
            entities.insert(new LongEntityID(i), "e" + i, spot(i), null);
        }
        var first = at(trees[0]);
        var start = new Point3f(101, 101, 101);
        entities.insert(WIDE, "wide", start, wideBox());
        first.updateEntity(WIDE, start, levels(first, PROBE).get(0));
        splitAround(at(trees[1]), THERE);

        entities.updatePosition(WIDE, THERE);

        assertFalse(first.containsEntity(WIDE));
        var moved = THERE.x - start.x;
        assertSpansDeep(at(trees[1]), new Point3f(FAR.x + moved, FAR.y + moved, FAR.z + moved));
    }

    @Test
    void aMigrationIntoAShallowerTreeStopsAtItsDepth() {
        var trees = manager((byte) 6);
        for (int i = 0; i <= 12; i++) {
            entities.insert(new LongEntityID(i), "e" + i, spot(i), null);
        }
        splitAround(at(trees[1]), THERE);

        entities.updatePosition(PROBE, new Point3f(THERE.x + 1, THERE.y + 1, THERE.z + 1));

        var levels = levels(at(trees[1]), PROBE);
        assertTrue(levels.stream().allMatch(level -> level <= 6), "no deeper than the tree: " + levels);
        assertReached(at(trees[1]), PROBE, new Point3f(THERE.x + 1, THERE.y + 1, THERE.z + 1));
    }
}
