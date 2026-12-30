// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.balancing.DefaultBalancingStrategy;
import com.hellblazer.luciferase.lucien.balancing.TreeBalancer;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.octree.OctreeBalancer;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeBalancer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a node holds once it has been split: an entity inserted at its key afterwards goes down to a child, and a split
 * moves no spanning entity out of the cell it covers.
 */
class SplitNodeInsertTest {

    private static final byte LEVEL    = 14; // cells 128 wide
    private static final byte DEPTH    = 21;
    private static final int  CAPACITY = 4;

    /**
     * Positions inside one level 14 cell: for the Tetree, the type 0 tetrahedron (x >= z >= y) of the cube at the
     * origin, so that the same points serve both. {@code NEAR} is in the child at the origin corner and spread over its
     * children; {@code FAR} is in the child at the opposite corner.
     */
    private static final Point3f[] NEAR = { p(12, 4, 8), p(60, 4, 40), p(50, 4, 8), p(60, 44, 50), p(30, 20, 25),
                                            p(14, 6, 10), p(58, 6, 38), p(52, 6, 10), p(56, 42, 48), p(34, 22, 28),
                                            p(48, 24, 30), p(62, 2, 60) };
    private static final Point3f[] FAR  = { p(120, 100, 110), p(124, 108, 116), p(112, 96, 104), p(126, 120, 124) };

    enum Kind {
        OCTREE, TETREE;

        AbstractSpatialIndex<?, LongEntityID, String> create(EntitySpanningPolicy policy) {
            var generator = new SequentialLongIDGenerator();
            return switch (this) {
                case OCTREE -> new Octree<LongEntityID, String>(generator, CAPACITY, DEPTH, policy);
                case TETREE -> new Tetree<LongEntityID, String>(generator, CAPACITY, DEPTH, policy);
            };
        }

        AbstractSpatialIndex<?, LongEntityID, String> create() {
            return create(new EntitySpanningPolicy());
        }
    }

    private static Point3f p(float x, float y, float z) {
        return new Point3f(x, y, z);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void anEntityInsertedAfterASplitLandsInAChild(Kind kind) {
        var index = kind.create();
        for (int i = 0; i < CAPACITY; i++) {
            index.insert(NEAR[i], LEVEL, "near");
        }
        index.insert(FAR[0], LEVEL, "far"); // one over capacity: the cell splits

        var added = index.insert(FAR[1], LEVEL, "after the split");

        assertDeeperThan(index, added, LEVEL);
        assertTrue(index.lookup(FAR[1], LEVEL).contains(added), "lookup at the split level finds the new entity");
        assertEquals(0, entitiesAt(index, LEVEL), "the split node holds nothing");
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aSplitLeavesNoChildOverCapacity(Kind kind) {
        var index = kind.create();
        // All in one child: the split is declined however many arrive
        for (var position : NEAR) {
            index.insert(position, LEVEL, "near");
        }
        // The first entity for another child makes the split, and the full child has to split in turn
        index.insert(FAR[0], LEVEL, "far");

        for (var node : index.nodes().toList()) {
            assertTrue(node.entityIds().size() <= CAPACITY,
                       "node " + node.sfcIndex() + " holds " + node.entityIds().size());
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void theOrderOfInsertionDoesNotChangeTheIndex(Kind kind) {
        var random = new Random(7);
        var positions = new ArrayList<Point3f>();
        for (int i = 0; i < 1500; i++) {
            positions.add(p(random.nextFloat() * 1000, random.nextFloat() * 1000, random.nextFloat() * 1000));
        }
        var order = new ArrayList<Integer>();
        for (int i = 0; i < positions.size(); i++) {
            order.add(i);
        }
        var inOrder = IndexStructure.of(insert(kind, positions, order));
        Collections.shuffle(order, random);

        assertEquals(inOrder, IndexStructure.of(insert(kind, positions, order)));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aSplitKeepsASpanningEntityInTheCellItCovers(Kind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());
        var spanning = new LongEntityID(1000);
        // Its position is in the first cell; its bounds cover the next one too
        index.insert(spanning, p(64, 64, 64), LEVEL, "wide",
                     new EntityBounds(p(2, 2, 2), p(300, 126, 126)));
        var inNextCell = shifted(128);
        for (int i = 0; i < CAPACITY; i++) {
            index.insert(inNextCell.get(i), LEVEL, "near");
        }
        index.insert(inNextCell.get(CAPACITY), LEVEL, "far"); // over capacity with the spanning entity: splits

        assertTrue(index.getEntityLocations(spanning).stream().anyMatch(k -> index.hasChildren(cast(k))),
                   "the spanning entity is still held by the node that split");
        assertEquals(1, entitiesAt(index, LEVEL, true), "the split node holds the spanning entity and nothing else");
        for (int i = 0; i <= CAPACITY; i++) {
            assertTrue(index.lookup(inNextCell.get(i), LEVEL).contains(spanning),
                       "lookup under the split node finds the spanning entity");
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void anEntityInsertedAfterTheBalancerSplitsANodeLandsInAChild(Kind kind) {
        var index = kind.create();
        for (int i = 0; i < CAPACITY - 1; i++) {
            index.insert(NEAR[i], LEVEL, "near");
        }
        index.insert(FAR[0], LEVEL, "far"); // at capacity: the insert path does not split, the balancer does
        var key = index.nodes().toList().getFirst().sfcIndex();
        var balancer = balancer(kind, index);
        // Splits above half of capacity and never merges, so the split stands
        balancer.setBalancingStrategy(new DefaultBalancingStrategy<>(0.0, 0.5, 0.2, 1000, CAPACITY));
        assertTrue(balancer.rebalanceSubtree(cast(key)) > 0, "precondition: the balancer split the node");

        var added = index.insert(FAR[1], LEVEL, "after the split");

        assertDeeperThan(index, added, LEVEL);
        assertTrue(index.lookup(FAR[1], LEVEL).contains(added));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aMergeDoesNotRemoveASplitNodeAndAFullMergeMakesALeaf(Kind kind) {
        var index = kind.create();
        for (int i = 0; i < CAPACITY; i++) {
            index.insert(NEAR[i], LEVEL, "near");
        }
        index.insert(FAR[0], LEVEL, "far");
        var parent = index.getSpatialIndex().keySet().stream().filter(k -> k.getLevel() == LEVEL).findFirst()
                          .orElseThrow();
        TreeBalancer<?, LongEntityID> balancer = balancer(kind, index);

        // Both children are leaves: the merge takes them, and the parent is a leaf again
        var children = new HashSet<Object>(index.nodes().map(n -> (Object) n.sfcIndex()).toList());
        assertTrue(balancer.mergeNodes(cast(children), cast(parent)));
        assertFalse(index.hasChildren(cast(parent)), "no child is left, so the node is a leaf");

        // Split it again, then split one of its children: that child cannot be merged away
        index.insert(FAR[1], LEVEL, "far");
        for (var position : NEAR) {
            index.insert(position, LEVEL, "near");
        }
        var split = index.getSpatialIndex().keySet().stream()
                         .filter(k -> k.getLevel() == LEVEL + 1 && index.hasChildren(cast(k))).findFirst()
                         .orElseThrow();
        var before = IndexStructure.of(index);
        assertFalse(balancer.mergeNodes(cast(Set.of(split)), cast(parent)), "a split node is not merged");
        assertEquals(before, IndexStructure.of(index));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aSplitPassesEntitiesDownThroughAChildThatIsAlreadySplit(Kind kind) {
        var index = kind.create();
        var below = new ArrayList<LongEntityID>();
        // Split the child at the origin corner before its parent has split
        for (int i = 0; i <= CAPACITY; i++) {
            below.add(index.insert(NEAR[i], (byte) (LEVEL + 1), "below"));
        }
        for (int i = CAPACITY + 1; i < 2 * CAPACITY + 1; i++) {
            below.add(index.insert(NEAR[i], LEVEL, "near"));
        }
        below.add(index.insert(FAR[0], LEVEL, "far")); // the parent splits

        for (var node : index.nodes().toList()) {
            assertFalse(index.hasChildren(cast(node.sfcIndex())),
                        "split node " + node.sfcIndex() + " holds " + node.entityIds());
        }
        assertEquals(below.size(), index.nodes().mapToInt(n -> n.entityIds().size()).sum(), "nothing is lost");
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aForcedRefinementKeepsASpanningEntity(Kind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());
        var spanning = new LongEntityID(1000);
        index.insert(spanning, p(80, 40, 60), LEVEL, "wide", new EntityBounds(p(2, 2, 2), p(126, 126, 126)));
        var key = index.getEntityLocations(spanning).stream()
                       .filter(k -> k.equals(index.calculateSpatialIndex(p(80, 40, 60), LEVEL))).findFirst()
                       .orElseThrow();

        assertTrue(index.subdivide(cast(key)), "a finer cell was made");

        assertTrue(index.getEntityLocations(spanning).contains(cast(key)), "the node still holds it");
        assertTrue(index.lookup(p(80, 40, 60), LEVEL).contains(spanning));
        assertTrue(index.getEntityLocations(spanning).stream().anyMatch(k -> k.getLevel() == LEVEL + 1),
                   "and so does the finer cell at its position");
    }

    /** Merged into the parent it is held coarser than it was inserted; the parent's next split spans it again. */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void aMergedSpanningEntityIsSpannedAgainWhenTheNodeSplitsAgain(Kind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());
        for (int i = 0; i < CAPACITY; i++) {
            index.insert(NEAR[i], LEVEL, "near");
        }
        index.insert(FAR[0], LEVEL, "far");
        var parent = index.getSpatialIndex().keySet().stream().filter(k -> k.getLevel() == LEVEL).findFirst()
                          .orElseThrow();
        // Spans cells one level down, the two leaves among them
        var spanning = new LongEntityID(1000);
        index.insert(spanning, p(80, 40, 60), (byte) (LEVEL + 1), "wide",
                     new EntityBounds(p(2, 2, 2), p(126, 126, 126)));
        var children = new HashSet<Object>(index.getSpatialIndex().keySet().stream()
                                                .filter(k -> parent.equals(k.parent()))
                                                .map(k -> (Object) k).toList());
        var spanned = index.getEntityLocations(spanning);

        assertTrue(balancer(kind, index).mergeNodes(cast(children), cast(parent)));
        assertFalse(index.hasChildren(cast(parent)), "a node whose children were all merged into it is a leaf");
        for (int i = 0; i < CAPACITY; i++) {
            index.insert(NEAR[CAPACITY + i], LEVEL, "again");
        }

        assertTrue(index.hasChildren(cast(parent)), "precondition: the merged node split again");
        assertEquals(spanned, index.getEntityLocations(spanning),
                     "spanned again at the level it was inserted at, over the cells it had before the merge");
    }

    /** The level recorded for a spanned entity is the one it was last filed at by a caller that chose one. */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void anUpdateAtAChosenLevelRecordsThatLevel(Kind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());
        var spanning = new LongEntityID(1000);
        index.insert(spanning, p(80, 40, 60), (byte) (LEVEL + 1), "wide",
                     new EntityBounds(p(2, 2, 2), p(126, 126, 126)));
        assertEquals(LEVEL + 1, index.getEntityManager().getSpanLevel(spanning), "as inserted");

        index.updateEntity(spanning, p(80, 40, 60), LEVEL);

        assertEquals(LEVEL, index.getEntityManager().getSpanLevel(spanning), "as updated");
        assertTrue(index.getEntityLocations(spanning).stream().allMatch(key -> key.getLevel() == LEVEL));
    }

    /** A merge into a parent that already holds a merged entity lists it once, so removing it removes it. */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void aMergeIntoAParentThatAlreadyHoldsAnEntityListsItOnce(Kind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());
        var wide = new LongEntityID(1000);
        var at = p(600, 600, 600);
        var level = (byte) 12; // cells 512 wide
        index.insert(wide, at, level, "wide", new EntityBounds(p(300, 300, 300), p(900, 900, 900)));
        var home = index.calculateSpatialIndex(at, level);
        assertTrue(index.subdivide(cast(home)), "precondition: the node was split");
        var children = new HashSet<Object>(index.getSpatialIndex().keySet().stream()
                                                .filter(k -> home.equals(k.parent()))
                                                .map(k -> (Object) k).toList());

        assertTrue(balancer(kind, index).mergeNodes(cast(children), cast(home)));

        var held = List.copyOf(index.getSpatialIndex().get(cast(home)).getEntityIds());
        assertEquals(1, Collections.frequency(held, wide), "listed once: " + held);
        index.removeEntity(wide);
        assertFalse(index.lookup(at, level).contains(wide), "a removed entity is not found");
    }

    /** A split node holds nothing by design; a trim that takes it loses every lookup that passes through it. */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void aTrimKeepsSplitNodes(Kind kind) {
        var index = kind.create();
        var level = (byte) 12;
        var random = new Random(3);
        var positions = new ArrayList<Point3f>();
        var ids = new ArrayList<LongEntityID>();
        for (int i = 0; i < 40; i++) {
            positions.add(p(520 + random.nextFloat() * 480, 520 + random.nextFloat() * 480,
                            520 + random.nextFloat() * 480));
            ids.add(index.insert(positions.get(i), level, "e"));
        }

        index.trimEmptyNodes();

        for (int i = 0; i < ids.size(); i++) {
            assertTrue(index.lookup(positions.get(i), level).contains(ids.get(i)), "after the trim: " + i);
        }
        var later = p(700, 700, 700);
        var added = index.insert(later, level, "after the trim");
        assertTrue(index.lookup(later, level).contains(added));
        for (int i = 0; i < ids.size(); i++) {
            assertTrue(index.lookup(positions.get(i), level).contains(ids.get(i)), "after an insert: " + i);
        }
    }

    /** A split node holds nothing by design: neither the index nor a balancer counts it as a node to clean up. */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void aSplitNodeIsNotCountedAsEmpty(Kind kind) {
        var index = kind.create();
        for (int i = 0; i < CAPACITY; i++) {
            index.insert(NEAR[i], LEVEL, "near");
        }
        index.insert(FAR[0], LEVEL, "far");
        assertTrue(index.getSpatialIndex().values().stream().anyMatch(n -> n.hasChildren() && n.isEmpty()),
                   "precondition: an empty split node");

        assertEquals(0, index.getBalancingStats().emptyNodes(), "index");
        assertEquals(0, balancer(kind, index).getBalancingStats().emptyNodes(), "balancer");
    }

    /** A balancer whose strategy would split or merge anything still leaves a split node alone. */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void aBalancerDoesNotActOnASplitNode(Kind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());
        var spanning = new LongEntityID(1000);
        index.insert(spanning, p(64, 64, 64), LEVEL, "wide", new EntityBounds(p(2, 2, 2), p(300, 126, 126)));
        var inNextCell = shifted(128);
        for (var position : inNextCell) {
            index.insert(position, LEVEL, "near");
        }
        var split = index.calculateSpatialIndex(inNextCell.get(0), LEVEL);
        assertTrue(index.hasChildren(cast(split)), "precondition: split, holding the spanning entity");
        var balancer = balancer(kind, index);
        balancer.setBalancingStrategy(cast(new DefaultBalancingStrategy<LongEntityID>() {
            @Override
            public boolean shouldSplit(int entityCount, byte nodeLevel, int maxEntitiesPerNode) {
                return true;
            }

            @Override
            public boolean shouldMerge(int entityCount, byte nodeLevel, int[] siblingEntityCounts) {
                return true;
            }
        }));
        var before = IndexStructure.of(index);

        assertEquals(TreeBalancer.BalancingAction.NONE, balancer.checkNodeBalance(cast(split)));
        assertTrue(balancer.splitNode(cast(split), LEVEL).isEmpty(), "no split of a split node");
        assertEquals(before, IndexStructure.of(index));
    }

    /**
     * The stack-based builder marks the cells above what it stores as split and passes their entities down. A spanning
     * entity stays: its cell is covered, not only the child at its position.
     */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void theStackBuilderLeavesASpanningEntityInTheCellItCovers(Kind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());
        var spanning = new LongEntityID(1000);
        index.insert(spanning, p(64, 64, 64), LEVEL, "wide", new EntityBounds(p(2, 2, 2), p(300, 126, 126)));
        var cell = index.calculateSpatialIndex(p(64, 64, 64), LEVEL);
        assertTrue(index.getEntityLocations(spanning).contains(cast(cell)), "precondition: held at its cell");
        index.configureBulkOperations(new BulkOperationConfig().withStackBasedBuilder(true)
                                                               .withStackBuilderThreshold(1));

        index.insertBatch(List.of(NEAR), Collections.nCopies(NEAR.length, "bulk"), LEVEL);

        assertTrue(index.hasChildren(cast(cell)), "precondition: the builder marked the cell as split");
        assertTrue(index.getSpatialIndex().get(cast(cell)).containsEntity(cast(spanning)), "it stays in the cell");
    }

    private static List<Point3f> shifted(float x) {
        var result = new ArrayList<Point3f>();
        for (int i = 0; i < CAPACITY; i++) {
            result.add(p(NEAR[i].x + x, NEAR[i].y, NEAR[i].z));
        }
        result.add(p(FAR[0].x + x, FAR[0].y, FAR[0].z));
        return result;
    }

    private static AbstractSpatialIndex<?, LongEntityID, String> insert(Kind kind, List<Point3f> positions,
                                                                        List<Integer> order) {
        var index = kind.create();
        for (int i : order) {
            index.insert(new LongEntityID(i), positions.get(i), (byte) 12, "e");
        }
        return index;
    }

    private static void assertDeeperThan(AbstractSpatialIndex<?, LongEntityID, String> index, LongEntityID id,
                                         byte level) {
        var locations = index.getEntityLocations(id);
        assertFalse(locations.isEmpty());
        for (var key : locations) {
            assertTrue(key.getLevel() > level, "held at level " + key.getLevel() + ", expected below " + level);
        }
    }

    private static int entitiesAt(AbstractSpatialIndex<?, LongEntityID, String> index, byte level) {
        return index.nodes().filter(n -> n.sfcIndex().getLevel() == level).mapToInt(n -> n.entityIds().size()).sum();
    }

    /** The entities held by the split node of {@code level}. */
    private static int entitiesAt(AbstractSpatialIndex<?, LongEntityID, String> index, byte level, boolean splitOnly) {
        return index.nodes()
                    .filter(n -> n.sfcIndex().getLevel() == level && (!splitOnly || index.hasChildren(
                    cast(n.sfcIndex()))))
                    .mapToInt(n -> n.entityIds().size())
                    .sum();
    }

    @SuppressWarnings("unchecked")
    private static TreeBalancer<?, LongEntityID> balancer(Kind kind,
                                                          AbstractSpatialIndex<?, LongEntityID, String> index) {
        return switch (kind) {
            case OCTREE -> {
                var octree = (Octree<LongEntityID, String>) index;
                yield new OctreeBalancer<>(octree, octree.getEntityManager(), DEPTH, CAPACITY);
            }
            case TETREE -> {
                var tetree = (Tetree<LongEntityID, String>) index;
                yield new TetreeBalancer<>(tetree, tetree.getEntityManager(), DEPTH, CAPACITY);
            }
        };
    }

    /** The index, its keys and its balancer are typed by kind, which these tests do not name. */
    @SuppressWarnings("unchecked")
    private static <T> T cast(Object value) {
        return (T) value;
    }
}
