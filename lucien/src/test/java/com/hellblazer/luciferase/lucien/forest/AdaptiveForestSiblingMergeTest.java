// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.tetree.BeySubdivision;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static com.hellblazer.luciferase.lucien.forest.AdaptiveForest.AdaptationConfig.SubdivisionStrategy;
import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.adapt;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The children of a split merge only as a complete set, back into the tree they were split from. The set merges when
 * every child is a leaf and what they hold is under the merge threshold and at most half the split threshold, at a
 * density that would not split the parent again.
 */
@Timeout(60)
class AdaptiveForestSiblingMergeTest {

    private static final float EDGE = 1024;

    /** Split above 10 (a check splits above 15), merge below 8: a set of five or fewer merges. */
    private static final int MAX = 10;
    private static final int MIN = 8;

    private final SequentialLongIDGenerator idGenerator = new SequentialLongIDGenerator();
    private final List<ForestEvent>         events      = new ArrayList<>();
    private       AdaptiveForest<?, LongEntityID, String> forest;

    @AfterEach
    void shutdown() {
        if (forest != null) {
            forest.shutdown();
        }
    }

    @Test
    void theSixTetsOfACubeMergeBackIntoTheCube() {
        AdaptiveForest<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String> forest = create(
        SubdivisionStrategy.TETRAHEDRAL);
        var rootId = cube(forest, new Tetree<>(idGenerator));

        splitEmptyMergeFillSplit(forest, rootId, 6, cubeTetPoints());
    }

    /** The cube may be another kind of index than its tetrahedra: the merge restores it. */
    @Test
    void theSixTetsOfAnOctreeCubeMergeBackIntoTheOctree() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.TETRAHEDRAL);
        var rootId = cube(forest, new Octree<>(idGenerator));

        splitEmptyMergeFillSplit(forest, rootId, 6, cubeTetPoints());
        assertInstanceOf(Octree.class, forest.getTree(rootId).getSpatialIndex());
    }

    @Test
    void theEightOctantsMergeBackIntoTheirCube() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT);
        var rootId = cube(forest, new Octree<>(idGenerator));

        splitEmptyMergeFillSplit(forest, rootId, 8, octantPoints(0, 0, 0, EDGE));
    }

    @ParameterizedTest
    @EnumSource(value = SubdivisionStrategy.class, names = { "BINARY_X", "BINARY_Y", "BINARY_Z", "K_MEANS" })
    void theChildrenOfEveryStrategyMergeBackIntoTheirParent(SubdivisionStrategy strategy) {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(strategy);
        var rootId = cube(forest, new Octree<>(idGenerator));
        fill(forest, rootId, octantPoints(0, 0, 0, EDGE));
        adapt(forest);
        var children = List.copyOf(forest.getTree(rootId).getChildTreeIds());
        assertTrue(children.size() > 1, "split");
        var kept = empty(forest, 5);

        forest.performDensityAnalysis();

        assertRestored(forest, rootId, children, kept);
    }

    /** A tet splits into its eight Bey children, one of which splits again; the sets merge from the bottom up. */
    @Test
    void theBeyChildrenOfATetMergeBackTwoLevelsDeep() {
        AdaptiveForest<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String> forest = create(
        SubdivisionStrategy.TETRAHEDRAL);
        var tet = new Tet(0, 0, 0, (byte) 11, (byte) 0);
        var rootId = add(forest, new Tetree<>(idGenerator), ForestTestUtil.boundsOf(tet));
        var volume = (double) ForestTestUtil.boundsOf(tet).volume();

        for (int round = 0; round < 2; round++) {
            fill(forest, rootId, beyPoints(tet));
            adapt(forest);
            var children = List.copyOf(forest.getTree(rootId).getChildTreeIds());
            assertEquals(8, children.size());
            assertLeavesCover(forest, volume);

            var childId = children.get(0);
            var beyTets = BeySubdivision.subdivide(tet);
            var child = beyTets[ForestTestUtil.indexOfTet(beyTets, forest.getTree(childId).getTreeBounds())];
            remove(forest, childId, forest.getTree(childId).getSpatialIndex().getEntitiesWithPositions().keySet());
            fill(forest, childId, beyPoints(child));
            adapt(forest);
            var grandchildren = List.copyOf(forest.getTree(childId).getChildTreeIds());
            assertEquals(8, grandchildren.size());
            assertEquals(17, forest.getTreeCount());
            assertLeavesCover(forest, volume);

            var kept = empty(forest, 5);
            events.clear();
            forest.performDensityAnalysis();

            assertEquals(1, forest.getTreeCount(), "both sets merged, the deeper one first");
            assertLeavesCover(forest, volume);
            assertHeldOnceByALeaf(forest, kept);
            var merges = events.stream().map(e -> (ForestEvent.TreesMerged) e).toList();
            assertEquals(List.of(childId, rootId), merges.stream().map(ForestEvent.TreesMerged::mergedId).toList());
            assertEquals(grandchildren, merges.get(0).sourceIds());
            assertEquals(children, merges.get(1).sourceIds());
            remove(forest, rootId, kept);
        }
    }

    /** A child that has split holds nothing itself, so its own set has to merge before its parent's can. */
    @Test
    void aChildThatHasSplitBlocksTheMergeOfItsSet() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT);
        var rootId = cube(forest, new Octree<>(idGenerator));
        fill(forest, rootId, octantPoints(0, 0, 0, EDGE));
        adapt(forest);
        var children = List.copyOf(forest.getTree(rootId).getChildTreeIds());
        var childId = children.get(0);
        empty(forest, 0);
        fill(forest, childId, octantPoints(0, 0, 0, EDGE / 2));
        adapt(forest);
        assertEquals(8, forest.getTree(childId).getChildTreeIds().size());

        forest.performDensityAnalysis();

        assertEquals(17, forest.getTreeCount(), "the grandchildren are too full to merge, so neither set does");
        assertEquals(0, forest.getMergeCount());
        assertEquals(children, forest.getTree(rootId).getChildTreeIds());
    }

    @Test
    void emptyChildrenDoNotMergeWhileTheirSetIsTooFull() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT);
        var rootId = cube(forest, new Octree<>(idGenerator));
        fill(forest, rootId, octantPoints(0, 0, 0, EDGE));
        adapt(forest);
        var children = List.copyOf(forest.getTree(rootId).getChildTreeIds());
        // Six children emptied and two left with three each: six is over half of the split threshold
        for (var childId : children.subList(2, 8)) {
            remove(forest, childId, forest.getTree(childId).getSpatialIndex().getEntitiesWithPositions().keySet());
        }
        for (var childId : children.subList(0, 2)) {
            var at = forest.getTree(childId).getSpatialIndex().getEntitiesWithPositions().values().iterator().next();
            insert(forest, childId, new Point3f(at.x + 3, at.y + 3, at.z + 3));
        }

        forest.performDensityAnalysis();

        assertEquals(0, forest.getMergeCount());
        assertEquals(children, forest.getTree(rootId).getChildTreeIds());
        assertEquals(9, forest.getTreeCount());
    }

    @Test
    void aSetThatHasLostAChildIsNotMerged() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT);
        var rootId = cube(forest, new Octree<>(idGenerator));
        fill(forest, rootId, octantPoints(0, 0, 0, EDGE));
        adapt(forest);
        var children = List.copyOf(forest.getTree(rootId).getChildTreeIds());
        empty(forest, 0);
        forest.removeTree(children.get(3));

        forest.performDensityAnalysis();

        assertEquals(0, forest.getMergeCount());
        assertEquals(8, forest.getTreeCount());
        assertEquals(7, forest.getTree(rootId).getChildTreeIds().size());
    }

    /** A caller has put one ID into two of the children, which one parent could hold only once. */
    @Test
    void aSetThatHoldsAnEntityIdTwiceIsNotMerged() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT);
        var rootId = cube(forest, new Octree<>(idGenerator));
        fill(forest, rootId, octantPoints(0, 0, 0, EDGE));
        adapt(forest);
        var children = List.copyOf(forest.getTree(rootId).getChildTreeIds());
        empty(forest, 0);
        var shared = idGenerator.generateID();
        for (var childId : children.subList(0, 2)) {
            forest.getTree(childId).getSpatialIndex().insert(shared, new Point3f(1, 1, 1), (byte) 10, childId);
        }

        try (var errors = new LoggedErrors()) {
            forest.performDensityAnalysis();
            forest.performDensityAnalysis();

            assertEquals(1, errors.messages().size(), "reported once: " + errors.messages());
        }

        assertEquals(0, forest.getMergeCount());
        assertEquals(children, forest.getTree(rootId).getChildTreeIds());
        for (var childId : children.subList(0, 2)) {
            assertEquals(childId, forest.getTree(childId).getSpatialIndex().getEntity(shared));
        }
    }

    /**
     * With the merge threshold above the split threshold, a set under the merge threshold alone would merge into a
     * parent over the split threshold, which would split, merge and split again.
     */
    @Test
    void aSetWhoseParentWouldSplitAgainIsNotMerged() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, MAX, 100, true,
                                                                        100.0f);
        var rootId = cube(forest, new Octree<>(idGenerator));
        fill(forest, rootId, octantPoints(0, 0, 0, EDGE));
        adapt(forest);
        assertEquals(1, forest.getSubdivisionCount());

        for (int pass = 0; pass < 4; pass++) {
            forest.performDensityAnalysis();
        }

        assertEquals(1, forest.getSubdivisionCount());
        assertEquals(0, forest.getMergeCount());

        empty(forest, 5);
        for (int pass = 0; pass < 4; pass++) {
            forest.performDensityAnalysis();
        }

        assertEquals(1, forest.getMergeCount(), "merged once it is at half the split threshold");
        assertEquals(1, forest.getSubdivisionCount(), "and not split again");
        assertEquals(1, forest.getTreeCount());
    }

    /** As one tree has to be, the restored parent has to be under a tenth of the density that splits. */
    @ParameterizedTest
    @ValueSource(ints = { 5, 1 })
    void aSetMergesOnlyIntoAParentOfLowDensity(int held) {
        // The cube holds 2^30. One entity in it is 9e-10 per unit volume, under a tenth of 2e-8; five are 4.7e-9, over a
        // tenth of 1e-8
        var sparse = held == 1;
        var threshold = sparse ? 2e-8f : 1e-8f;
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, MAX, MIN, false,
                                                                        threshold);
        var rootId = cube(forest, new Octree<>(idGenerator));
        fill(forest, rootId, octantPoints(0, 0, 0, EDGE));
        adapt(forest);
        empty(forest, held);

        forest.performDensityAnalysis();

        assertEquals(sparse ? 1 : 0, forest.getMergeCount());
    }

    @Test
    void aMergeAnnouncesTheParentAndTheWholeSetAndNothingElse() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT);
        var bridge = new ForestToTumblerBridge();
        forest.addEventListener(bridge);
        var rootId = cube(forest, new Octree<>(idGenerator));
        fill(forest, rootId, octantPoints(0, 0, 0, EDGE));
        adapt(forest);
        var children = List.copyOf(forest.getTree(rootId).getChildTreeIds());
        empty(forest, 5);
        events.clear();
        var seenAsLeaf = new ArrayList<Boolean>();
        forest.addEventListener(event -> seenAsLeaf.add(
        forest.getTree(rootId).isLeaf() && !forest.getTree(rootId).isSubdivided()));

        forest.performDensityAnalysis();

        assertEquals(List.of(true), seenAsLeaf, "the parent is a leaf by the time the merge is announced");
        assertEquals(1, events.size(), events.toString());
        var merge = assertInstanceOf(ForestEvent.TreesMerged.class, events.get(0));
        assertEquals(rootId, merge.mergedId());
        assertEquals(children, merge.sourceIds());
        assertEquals(Set.of(rootId), bridge.getAllAssignments().keySet());
    }

    /** The parent was in the forest all along, so a merge back into it does not move it to another server. */
    @Test
    void aMergeLeavesTheParentOnItsServer() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT);
        var bridge = new ForestToTumblerBridge();
        forest.addEventListener(bridge);
        var rootId = cube(forest, new Octree<>(idGenerator));
        var server = bridge.getServerAssignment(rootId);
        assertNotNull(server);
        fill(forest, rootId, octantPoints(0, 0, 0, EDGE));
        adapt(forest);
        empty(forest, 5);

        forest.performDensityAnalysis();

        assertEquals(1, forest.getMergeCount());
        assertEquals(server, bridge.getServerAssignment(rootId));
    }

    @Test
    void theEntityManagerFollowsAMerge() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT);
        var manager = new ForestEntityManager<>(forest, idGenerator);
        var rootId = cube(forest, new Octree<>(idGenerator));
        var ids = new ArrayList<LongEntityID>();
        for (var point : octantPoints(0, 0, 0, EDGE)) {
            var id = idGenerator.generateID();
            assertEquals(rootId, manager.insert(id, "managed", point, null));
            forest.trackEntityInsertion(rootId, id, point);
            ids.add(id);
        }
        adapt(forest);
        for (var id : ids.subList(5, ids.size())) {
            var treeId = manager.getEntityLocation(id).getTreeId();
            assertTrue(manager.remove(id));
            forest.trackEntityRemoval(treeId, id);
        }

        forest.performDensityAnalysis();

        for (var id : ids.subList(0, 5)) {
            assertEquals(rootId, manager.getEntityLocation(id).getTreeId());
        }
        assertEquals(5, manager.getEntityCount());
        assertTrue(manager.remove(ids.get(0)));
        assertEquals(4, forest.getTree(rootId).getSpatialIndex().entityCount());
    }

    /** A listener to the parent's index fails part way through the copying, with an exception or an Error. */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aMergeThatFailsPartWayLeavesEveryChildIntact(boolean error) {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT);
        var rootId = cube(forest, new Octree<>(idGenerator));
        fill(forest, rootId, octantPoints(0, 0, 0, EDGE));
        adapt(forest);
        var children = List.copyOf(forest.getTree(rootId).getChildTreeIds());
        var kept = empty(forest, 5);
        var held = children.stream().map(id -> entities(forest, id)).toList();
        var tracked = children.stream().map(forest::trackedEntityCount).toList();
        var armed = new AtomicBoolean(true);
        var told = new AtomicInteger();
        forest.getTree(rootId).getSpatialIndex().getEntityManager().addChangeListener(id -> {
            // The third entity to arrive fails, and every change after it
            if (armed.get() && told.incrementAndGet() > 4) {
                if (error) {
                    throw new AssertionError("listener failed");
                }
                throw new IllegalStateException("listener failed");
            }
        });
        events.clear();

        try (var errors = new LoggedErrors()) {
            forest.performDensityAnalysis();

            assertFalse(errors.messages().isEmpty(), "the failure is logged");
        }

        assertTrue(told.get() > 4, "the failure came part way");
        assertEquals(0, forest.getMergeCount());
        assertEquals(9, forest.getTreeCount());
        assertTrue(forest.getTree(rootId).isSubdivided());
        assertEquals(children, forest.getTree(rootId).getChildTreeIds());
        assertEquals(held, children.stream().map(id -> entities(forest, id)).toList());
        assertEquals(tracked, children.stream().map(forest::trackedEntityCount).toList());
        assertEquals(0, forest.getTree(rootId).getSpatialIndex().entityCount());
        assertEquals(0, forest.trackedEntityCount(rootId));
        assertTrue(forest.getTree(rootId).getSpatialIndex().nodes().findAny().isEmpty(), "no id left in a node");
        assertTrue(events.isEmpty(), events.toString());

        armed.set(false);
        forest.performDensityAnalysis();

        assertRestored(forest, rootId, children, kept);
    }

    /** Once every entity has been copied the merge stands, whatever a source or a listener does. */
    @Test
    void anErrorAfterTheCopyingLeavesEachEntityHeldOnceByTheParent() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT);
        var rootId = cube(forest, new Octree<>(idGenerator));
        fill(forest, rootId, octantPoints(0, 0, 0, EDGE));
        adapt(forest);
        var children = List.copyOf(forest.getTree(rootId).getChildTreeIds());
        var kept = empty(forest, 5);
        for (var childId : children) {
            forest.getTree(childId).getSpatialIndex().getEntityManager().addChangeListener(id -> {
                throw new AssertionError("source failed");
            });
        }
        forest.addEventListener(event -> {
            throw new AssertionError("listener failed");
        });

        try (var errors = new LoggedErrors()) {
            forest.performDensityAnalysis();

            assertFalse(errors.messages().isEmpty(), "the failures are logged");
        }

        assertRestored(forest, rootId, children, kept);
    }

    private <Key extends com.hellblazer.luciferase.lucien.SpatialKey<Key>> void splitEmptyMergeFillSplit(
    AdaptiveForest<Key, LongEntityID, String> forest, String rootId, int parts, List<Point3f> points) {
        var parent = forest.getTree(rootId);
        var bounds = parent.getTreeBounds();
        var index = parent.getSpatialIndex();
        var volume = (double) bounds.volume();
        for (int round = 0; round < 2; round++) {
            fill(forest, rootId, points);
            assertLeavesCover(forest, volume);
            adapt(forest);
            var children = List.copyOf(forest.getTree(rootId).getChildTreeIds());
            assertEquals(parts, children.size(), "split");
            assertLeavesCover(forest, volume);

            var kept = empty(forest, 5);
            assertHeldOnceByALeaf(forest, kept);
            forest.performDensityAnalysis();

            assertRestored(forest, rootId, children, kept);
            assertSame(index, forest.getTree(rootId).getSpatialIndex(), "the parent's own index");
            assertEquals(bounds, forest.getTree(rootId).getTreeBounds());
            assertLeavesCover(forest, volume);
            remove(forest, rootId, kept);
        }
    }

    private void assertRestored(AdaptiveForest<?, LongEntityID, String> forest, String rootId, List<String> children,
                                List<LongEntityID> kept) {
        assertEquals(1, forest.getTreeCount());
        var root = forest.getTree(rootId);
        assertFalse(root.isSubdivided(), "a leaf again");
        assertTrue(root.isLeaf());
        children.forEach(id -> assertNull(forest.getTree(id)));
        assertEquals(new HashSet<>(kept), root.getSpatialIndex().getEntitiesWithPositions().keySet());
        assertEquals(kept.size(), forest.trackedEntityCount(rootId));
        assertHeldOnceByALeaf(forest, kept);
    }

    private static List<Object> entities(AdaptiveForest<?, LongEntityID, String> forest, String treeId) {
        var index = forest.getTree(treeId).getSpatialIndex();
        return List.of(index.getEntitiesWithPositions());
    }

    private static void assertLeavesCover(AdaptiveForest<?, LongEntityID, String> forest, double volume) {
        var covered = forest.getLeaves().stream().mapToDouble(tree -> tree.getTreeBounds().volume()).sum();
        assertEquals(volume, covered, volume * 1e-5, "what the leaves cover");
    }

    private static void assertHeldOnceByALeaf(AdaptiveForest<?, LongEntityID, String> forest, List<LongEntityID> ids) {
        var held = new ArrayList<LongEntityID>();
        for (var tree : forest.getAllTrees()) {
            var here = tree.getSpatialIndex().getEntitiesWithPositions().keySet();
            if (tree.isLeaf()) {
                held.addAll(here);
            } else {
                assertTrue(here.isEmpty(), "a split tree holds nothing");
            }
        }
        assertEquals(ids.size(), held.size(), "each held once: " + held);
        assertEquals(new HashSet<>(ids), new HashSet<>(held));
    }

    /** Remove all but {@code keep} of the entities the forest holds; what is left is returned. */
    private List<LongEntityID> empty(AdaptiveForest<?, LongEntityID, String> forest, int keep) {
        var kept = new ArrayList<LongEntityID>();
        for (var tree : forest.getAllTrees()) {
            var here = tree.getSpatialIndex().getEntitiesWithPositions().keySet().stream().sorted().toList();
            var taken = Math.min(keep - kept.size(), here.size());
            kept.addAll(here.subList(0, taken));
            remove(forest, tree.getTreeId(), here.subList(taken, here.size()));
        }
        return kept;
    }

    private static void remove(AdaptiveForest<?, LongEntityID, String> forest, String treeId,
                               java.util.Collection<LongEntityID> ids) {
        for (var id : List.copyOf(ids)) {
            assertTrue(forest.getTree(treeId).getSpatialIndex().removeEntity(id));
            forest.trackEntityRemoval(treeId, id);
        }
    }

    private void fill(AdaptiveForest<?, LongEntityID, String> forest, String treeId, List<Point3f> points) {
        points.forEach(point -> insert(forest, treeId, point));
    }

    private void insert(AdaptiveForest<?, LongEntityID, String> forest, String treeId, Point3f point) {
        var id = idGenerator.generateID();
        forest.getTree(treeId).getSpatialIndex().insert(id, point, (byte) 10, "at " + point);
        forest.trackEntityInsertion(treeId, id, point);
    }

    /** Two points in each octant of the cube of this edge at this anchor: sixteen, enough for a check to split. */
    private static List<Point3f> octantPoints(float x, float y, float z, float edge) {
        return IntStream.range(0, 16)
                        .mapToObj(i -> new Point3f(x + (i & 1) * edge / 2 + edge / 8 + (i >> 3),
                                                   y + ((i >> 1) & 1) * edge / 2 + edge / 8,
                                                   z + ((i >> 2) & 1) * edge / 2 + edge / 8))
                        .toList();
    }

    /** Three points near the centroid of each tet of the cube. */
    private static List<Point3f> cubeTetPoints() {
        return IntStream.range(0, 18)
                        .mapToObj(i -> inside(new Tet(0, 0, 0, (byte) 11, (byte) (i % 6)), i / 6))
                        .toList();
    }

    /** Two points near the centroid of each Bey child of the tet. */
    private static List<Point3f> beyPoints(Tet tet) {
        var children = BeySubdivision.subdivide(tet);
        return IntStream.range(0, 16).mapToObj(i -> inside(children[i % 8], i / 8)).toList();
    }

    private static Point3f inside(Tet tet, int i) {
        var centroid = ForestTestUtil.boundsOf(tet).centroid();
        return new Point3f(centroid.x + i, centroid.y + i, centroid.z + i);
    }

    private <Key extends com.hellblazer.luciferase.lucien.SpatialKey<Key>> AdaptiveForest<Key, LongEntityID, String> create(
    SubdivisionStrategy strategy) {
        return create(strategy, MAX, MIN, false, 100.0f);
    }

    private <Key extends com.hellblazer.luciferase.lucien.SpatialKey<Key>> AdaptiveForest<Key, LongEntityID, String> create(
    SubdivisionStrategy strategy, int max, int min, boolean autoSubdivision, float density) {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(strategy)
                                                    .maxEntitiesPerTree(max)
                                                    .minEntitiesPerTree(min)
                                                    .densityThreshold(density)
                                                    .enableAutoSubdivision(autoSubdivision)
                                                    .enableAutoMerging(true)
                                                    .build();
        var created = new AdaptiveForest<Key, LongEntityID, String>(ForestConfig.defaultConfig(), config, idGenerator,
                                                                    "siblings");
        created.addEventListener(events::add);
        forest = created;
        return created;
    }

    private <Key extends com.hellblazer.luciferase.lucien.SpatialKey<Key>> String cube(
    AdaptiveForest<Key, LongEntityID, String> forest, AbstractSpatialIndex<Key, LongEntityID, String> index) {
        return add(forest, index, new CubicBounds(
        new EntityBounds(new Point3f(0, 0, 0), new Point3f(EDGE, EDGE, EDGE))));
    }

    private <Key extends com.hellblazer.luciferase.lucien.SpatialKey<Key>> String add(
    AdaptiveForest<Key, LongEntityID, String> forest, AbstractSpatialIndex<Key, LongEntityID, String> index,
    TreeBounds bounds) {
        return forest.addTree(index, TreeMetadata.builder()
                                                 .name("root")
                                                 .treeType(TreeMetadata.TreeType.OCTREE)
                                                 .property("initialBounds", bounds)
                                                 .build());
    }
}
