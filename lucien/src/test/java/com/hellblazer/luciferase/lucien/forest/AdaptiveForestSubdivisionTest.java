// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tetrahedral subdivision of an {@link AdaptiveForest}: every tracked entity stays findable, and one check splits each
 * over-full tree once. Adaptation runs on the calling thread, so the order in which the forest meets its trees is the
 * same on every run.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class AdaptiveForestSubdivisionTest {

    /** A position outside the boxes of the trees that track it, so no child tetrahedron holds it. */
    private static final Point3f OUTSIDE = new Point3f(1_500_000, 100, 100);

    private final List<AdaptiveForest<MortonKey, LongEntityID, String>> forests = new ArrayList<>();

    @AfterEach
    void shutDown() {
        forests.forEach(AdaptiveForest::shutdown);
    }

    @Test
    void everyEntityOfASplitTreeStaysFindable() {
        var boxes = new ArrayList<EntityBounds>();
        boxes.add(cube(0, 1_500_000));
        boxes.add(cube(1_048_000, 1000));
        boxes.add(cube(0, 1000));
        boxes.add(cube(0, 1024));
        boxes.add(cube(1 << 20, 1 << 20));
        boxes.add(cube(0, 1 << 21)); // the root cube, whose tetrahedra are the six level 0 ones
        boxes.add(new EntityBounds(new Point3f(0, 0, 0), new Point3f(1024, 1024, 512)));
        var random = new Random(42);
        for (int i = 0; i < 20; i++) {
            var min = new Point3f(random.nextInt(1_000_000), random.nextInt(1_000_000), random.nextInt(1_000_000));
            var side = 200 + random.nextInt(500_000);
            boxes.add(new EntityBounds(min, new Point3f(min.x + side, min.y + side, min.z + side)));
        }

        var lost = new ArrayList<String>();
        for (var box : boxes) {
            var forest = forest(5);
            var root = tree(forest, box);
            var entities = fill(forest, root, box, 40, random);
            forest.checkAndAdapt();
            assertEquals(6, root.getChildTreeIds().size(), "the tree over " + box + " must split");
            lost.addAll(notFindable(forest, entities));
        }
        assertEquals(0, lost.size(), () -> lost.size() + " entities lost, first " + lost.getFirst());
    }

    @Test
    void aSecondSplitKeepsEveryEntityFindable() {
        var random = new Random(7);
        var lost = new ArrayList<String>();
        for (var box : List.of(cube(0, 1024), cube(4096, 4096), cube(0, 1000), cube(0, 1500))) {
            var forest = forest(5);
            var root = tree(forest, box);
            var entities = fill(forest, root, box, 400, random);
            forest.checkAndAdapt();
            forest.checkAndAdapt();
            var split = root.getChildTreeIds().stream().map(forest::getTree).filter(TreeNode::isSubdivided).toList();
            assertTrue(!split.isEmpty(), "a child of the tree over " + box + " must split");
            for (var child : split) {
                assertEquals(0, child.getSpatialIndex().entityCount(),
                             "a split child hands its entities to its own children, over " + box);
            }
            lost.addAll(notFindable(forest, entities));
        }
        assertEquals(0, lost.size(), () -> lost.size() + " entities lost, first " + lost.getFirst());
    }

    /** A box of any shape, position and sign is split into its own six tetrahedra, never into octants. */
    @Test
    void everyBoxSplitsIntoItsOwnSixTetrahedra() {
        for (var box : List.of(cube(0, 100), cube(0, 1000), cube(1024, 1024),
                               new EntityBounds(new Point3f(0.5f, 7, 3), new Point3f(900.5f, 19, 4003)),
                               new EntityBounds(new Point3f(-50, -50, -50), new Point3f(50, 50, 50)))) {
            var forest = forest(5);
            var root = tree(forest, box);
            fill(forest, root, new EntityBounds(new Point3f(1, 1, 1), new Point3f(40, 40, 40)), 40, new Random(3));

            forest.checkAndAdapt();

            var tets = root.getChildTreeIds()
                           .stream()
                           .map(id -> assertInstanceOf(TetrahedralBounds.class, forest.getTree(id).getTreeBounds()))
                           .toList();
            assertEquals(TetrahedralBounds.ofBox(box), tets, "over " + box);
        }
    }

    @Test
    void anEntityTrackedOutsideTheCellItSplitsStaysFindable() {
        var box = cube(0, 1024);
        var forest = forest(5);
        var root = tree(forest, box);
        var entities = fill(forest, root, box, 20, new Random(5));
        var id = ids.generateID();
        root.getSpatialIndex().insert(id, OUTSIDE, (byte) 0, "outside");
        forest.trackEntityInsertion(root.getTreeId(), id, OUTSIDE);
        entities.put(id, OUTSIDE);

        forest.checkAndAdapt();

        assertEquals(List.of(), notFindable(forest, entities));
    }

    /**
     * Three distinct positions leave at least five of the eight clusters empty, so the children are fewer than the
     * clusters are numbered. Each entity must still go to the child of its own cluster.
     */
    @Test
    void aKMeansSplitWithEmptyClustersKeepsEveryEntityFindable() {
        var lost = new ArrayList<String>();
        for (int run = 0; run < 10; run++) {
            var forest = forest(5, AdaptiveForest.AdaptationConfig.SubdivisionStrategy.K_MEANS);
            var box = cube(0, 1000);
            var root = tree(forest, box);
            var entities = new LinkedHashMap<LongEntityID, Point3f>();
            var at = new Point3f[] { new Point3f(100, 100, 100), new Point3f(500, 800, 200), new Point3f(900, 300, 700) };
            for (int i = 0; i < 30; i++) {
                var id = ids.generateID();
                var p = new Point3f(at[(i + run) % 3]);
                root.getSpatialIndex().insert(id, p, (byte) 10, "e");
                forest.trackEntityInsertion(root.getTreeId(), id, p);
                entities.put(id, p);
            }

            forest.checkAndAdapt();

            assertEquals(3, root.getChildTreeIds().size());
            assertEquals(0, root.getSpatialIndex().entityCount(), "the split tree hands on every entity");
            lost.addAll(notFindable(forest, entities));
        }
        assertEquals(List.of(), lost);
    }

    /**
     * Twenty trees are over the threshold, and each sends all its entities to one child, which is then over the
     * threshold too. One check splits the twenty and leaves the children for the next check.
     */
    @Test
    void oneCheckSplitsOnlyTheTreesThatWereOverTheThreshold() {
        var forest = forest(10);
        var roots = new ArrayList<TreeNode<MortonKey, LongEntityID, String>>();
        for (int r = 0; r < 20; r++) {
            var root = tree(forest, new EntityBounds(new Point3f(r * 1024, 0, 0), new Point3f((r + 1) * 1024, 1024, 1024)));
            for (int i = 0; i < 16; i++) {
                var p = new Point3f(r * 1024 + 500 + i, 100 + i, 300 + i);
                var id = root.getSpatialIndex().insert(p, (byte) 0, "e");
                forest.trackEntityInsertion(root.getTreeId(), id, p);
            }
            roots.add(root);
        }

        forest.checkAndAdapt();

        for (var root : roots) {
            assertEquals(6, root.getChildTreeIds().size());
            assertEquals(6, forest.getDescendants(root.getTreeId()).size(), "no child split in the same check");
        }
    }

    /** A split that fails must not keep the same check from splitting the other over-full trees. */
    @Test
    void aTreeThatCannotSplitDoesNotStopTheOthers() {
        // the factory takes these subclasses of Octree; their tetrahedra are Tetrees, so none of them is made again
        var stock = ForestIndexFactory.<LongEntityID, String>stock(new SequentialLongIDGenerator());
        var forest = forest(config(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.TETRAHEDRAL, 5),
                            new ForestIndexFactory<>() {
                                @Override
                                public AbstractSpatialIndex<?, LongEntityID, String> create(
                                AbstractSpatialIndex<?, LongEntityID, String> source, Kind kind) {
                                    return stock.create(source, kind);
                                }

                                @Override
                                public boolean supports(AbstractSpatialIndex<?, LongEntityID, String> source) {
                                    return source instanceof Octree || stock.supports(source);
                                }
                            });
        var broken = new ArrayList<String>();
        var sound = new ArrayList<TreeNode<MortonKey, LongEntityID, String>>();
        var random = new Random(13);
        for (int r = 0; r < 20; r++) {
            var box = new EntityBounds(new Point3f(r * 1024, 0, 0), new Point3f((r + 1) * 1024, 1024, 1024));
            var fails = r % 2 == 0;
            var index = new Octree<LongEntityID, String>(new SequentialLongIDGenerator()) {
                @Override
                public String getEntity(LongEntityID id) {
                    if (fails) {
                        throw new IllegalStateException("this index cannot hand its entities on");
                    }
                    return super.getEntity(id);
                }
            };
            var metadata = TreeMetadata.builder()
                                       .name("root")
                                       .treeType(TreeMetadata.TreeType.OCTREE)
                                       .property("initialBounds", new CubicBounds(box))
                                       .build();
            var tree = forest.getTree(forest.addTree(index, metadata));
            fill(forest, tree, box, 20, random);
            if (fails) {
                broken.add(tree.getTreeId());
            } else {
                sound.add(tree);
            }
        }

        forest.checkAndAdapt();

        for (var tree : sound) {
            assertEquals(6, tree.getChildTreeIds().size(), "a sound tree is split, whatever its neighbours do");
        }
        assertEquals(10, broken.size());
        for (var treeId : broken) {
            assertEquals(List.of(), forest.getTree(treeId).getChildTreeIds(), "a split that fails is undone");
        }
    }

    /** A reader must never see a subdivided tree with some of its children. */
    @Test
    void aTreeGainsAllItsChildrenInOneStep() throws ReflectiveOperationException {
        var forest = forest(5);
        var box = cube(0, 1024);
        var root = tree(forest, box);
        var sizes = new ArrayList<Integer>();
        var children = TreeNode.class.getDeclaredField("childTreeIds");
        children.setAccessible(true);
        children.set(root, new CopyOnWriteArrayList<String>() {
            @Override
            public boolean add(String id) {
                var added = super.add(id);
                sizes.add(size());
                return added;
            }

            @Override
            public boolean addAll(Collection<? extends String> ids) {
                var added = super.addAll(ids);
                sizes.add(size());
                return added;
            }
        });
        fill(forest, root, box, 20, new Random(11));

        forest.checkAndAdapt();

        assertEquals(List.of(6), sizes);
    }

    /**
     * A child's density region is its own box. Entities at one point stop splitting when the box that holds them is
     * too small, and a binary split of a child cuts the child, not the region a tree has before it has a box.
     */
    @Test
    void aChildTreeSplitsByItsOwnBox() {
        var forest = forest(config(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.OCTANT, 5).minTreeVolume(4096));
        var root = tree(forest, cube(0, 64));
        for (int i = 0; i < 40; i++) {
            var id = root.getSpatialIndex().insert(new Point3f(1, 1, 1), (byte) 10, "e");
            forest.trackEntityInsertion(root.getTreeId(), id, new Point3f(1, 1, 1));
        }
        for (int pass = 0; pass < 6; pass++) {
            forest.checkAndAdapt();
        }
        assertEquals(9, forest.getTreeCount(), "a child of side 32 is too small to split");

        var binary = forest(config(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.BINARY_X, 5));
        var box = cube(4096, 1024);
        var split = tree(binary, box);
        var entities = fill(binary, split, box, 100, new Random(17));

        binary.checkAndAdapt();
        binary.checkAndAdapt();

        for (var childId : split.getChildTreeIds()) {
            var child = binary.getTree(childId);
            assertTrue(child.isSubdivided(), "a child with half of 100 entities splits");
            assertEquals(0, child.getSpatialIndex().entityCount(), "and hands every one of them on");
        }
        assertEquals(List.of(), notFindable(binary, entities));
    }

    /**
     * A box whose midpoint along x is rounded, from just over 500 down to 500: a child need not lie in its parent, and
     * an entity on that plane, which its parent holds, may be in none of the children. No entity is lost to it, and each
     * query finds each.
     */
    @Test
    void aSplitOfABoxWithRoundedMidpointsLosesNoEntity() {
        var forest = forest(config(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.TETRAHEDRAL, 10));
        var box = new EntityBounds(new Point3f(1e-30f, 0, 0), new Point3f(1000, 1000, 1000));
        var root = tree(forest, box);
        var entities = fill(forest, root, box, 150, new Random(19));
        // on and beside the planes through the midpoints
        for (var x : new float[] { 250, 500, 750 }) {
            for (var y : new float[] { 250, 500, 750 }) {
                for (var z : new float[] { 250, 500, 750 }) {
                    var id = ids.generateID();
                    var p = new Point3f(x, y, z);
                    root.getSpatialIndex().insert(id, p, (byte) 0, "e");
                    forest.trackEntityInsertion(root.getTreeId(), id, p);
                    entities.put(id, p);
                }
            }
        }

        for (int pass = 0; pass < 3; pass++) {
            forest.checkAndAdapt();
        }

        var leaves = forest.getAllTrees().stream().filter(t -> !t.isSubdivided()).toList();
        var queries = new ForestSpatialQueries<>(forest);
        var outside = new int[1];
        entities.forEach((id, p) -> {
            var holders = leaves.stream().filter(t -> t.getSpatialIndex().containsEntity(id)).toList();
            assertEquals(1, holders.size(), "trees that hold the entity at " + p);
            var holder = holders.getFirst();
            if (!((TetrahedralBounds) holder.getTreeBounds()).containsPoint(p.x, p.y, p.z)) {
                outside[0]++;
            }
            assertTrue(holder.getSpatialIndex().lookup(p, (byte) 0).contains(id), "lookup at " + p);
            assertTrue(forest.findEntitiesInRegion(new Spatial.Cube(p.x, p.y, p.z, 0.001f)).contains(id),
                       "region at " + p);
            assertTrue(forest.findKNearestNeighbors(p, 1).contains(id), "nearest at " + p);
            assertTrue(queries.findEntitiesWithinDistance(p, 0.001f).contains(id), "distance at " + p);
        });
        assertEquals(177, entities.size());
        assertTrue(leaves.stream().anyMatch(t -> t.getHierarchyLevel() > 1), "fixture: split twice");
        assertTrue(outside[0] > 0, "fixture: rounding leaves an entity outside the bounds of the tree that holds it");
    }

    /** A tree that has handed its entities on counts none, and later checks do not split it again. */
    @Test
    void aSplitTreeCountsNoEntityItHandedOn() throws ReflectiveOperationException {
        var forest = forest(config(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.OCTANT, 50));
        var root = tree(forest, cube(0, 1024));
        var entities = fill(forest, root, cube(0, 1024), 200, new Random(19));

        for (int pass = 0; pass < 3; pass++) {
            forest.checkAndAdapt();
        }

        assertEquals(0, countedIn(forest, root.getTreeId()), "the split tree counts nothing");
        assertEquals(1, forest.getAdaptationStatistics().get("subdivisionCount"), "one split");
        assertEquals(List.of(), notFindable(forest, entities));
    }

    /**
     * A split tree is empty and sparse, and is still not merged, with a sparse tree beside it: it is the parent of the
     * trees that hold its box. The analysis passes it over and the merge plan refuses it; this is red only with both
     * gone, and each has its own test below.
     */
    @Test
    void aSplitTreeIsNotMergedAway() throws ReflectiveOperationException {
        var split = splitWithANeighbour(new Octree<>(new SequentialLongIDGenerator()));

        analyse(split.forest());

        assertStillSplit(split);
    }

    /** The analysis does not propose a split tree: nothing is reported as refused for it. */
    @Test
    void theAnalysisDoesNotProposeASplitTreeForAMerge() throws ReflectiveOperationException {
        // a neighbour of other settings, so that a proposed merge would be refused out loud
        var split = splitWithANeighbour(new Octree<>(new SequentialLongIDGenerator(), 5, (byte) 21));

        try (var errors = new LoggedErrors()) {
            analyse(split.forest());

            assertEquals(List.of(), errors.messages());
        }
        assertStillSplit(split);
    }

    /** Proposed for a merge all the same, a split tree is refused. */
    @Test
    void aSplitTreeProposedForAMergeIsRefused() throws ReflectiveOperationException {
        var split = splitWithANeighbour(new Octree<>(new SequentialLongIDGenerator()));
        var consider = AdaptiveForest.class.getDeclaredMethod("considerMerging", List.class);
        consider.setAccessible(true);

        consider.invoke(split.forest(), List.of(split.root().getTreeId(), split.neighbour().getTreeId()));

        assertStillSplit(split);
    }

    private record SplitWithANeighbour(AdaptiveForest<MortonKey, LongEntityID, String> forest,
                                       TreeNode<MortonKey, LongEntityID, String> root,
                                       TreeNode<MortonKey, LongEntityID, String> neighbour,
                                       Map<LongEntityID, Point3f> entities) {
    }

    /**
     * A tree split into eight that hold too much between them to merge back, and beside it an unsplit tree of
     * {@code index} with two entities.
     */
    private SplitWithANeighbour splitWithANeighbour(Octree<LongEntityID, String> index)
    throws ReflectiveOperationException {
        var forest = forest(config(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.OCTANT, 50)
                            .minEntitiesPerTree(100)
                            .enableAutoMerging(true));
        var root = tree(forest, cube(0, 1024));
        var entities = fill(forest, root, cube(0, 500), 100, new Random(19));
        forest.checkAndAdapt();
        // 40: more than half the split threshold, so that the eight do not merge back
        ForestTestUtil.keepOnly(forest, entities, place -> place % 5 < 2);
        var neighbour = forest.getTree(forest.addTree(index, TreeMetadata.builder()
                                                                         .name("neighbour")
                                                                         .treeType(TreeMetadata.TreeType.OCTREE)
                                                                         .property("initialBounds",
                                                                                   new CubicBounds(cube(1024, 1024)))
                                                                         .build()));
        entities.putAll(fill(forest, neighbour, cube(1024, 1024), 2, new Random(23)));
        assertTrue(root.isSubdivided(), "fixture: split");
        return new SplitWithANeighbour(forest, root, neighbour, entities);
    }

    private static void analyse(AdaptiveForest<?, ?, ?> forest) throws ReflectiveOperationException {
        var analysis = AdaptiveForest.class.getDeclaredMethod("performDensityAnalysis");
        analysis.setAccessible(true);
        analysis.invoke(forest);
    }

    private static void assertStillSplit(SplitWithANeighbour split) {
        var forest = split.forest();
        assertEquals(0, forest.getAdaptationStatistics().get("mergeCount"), "nothing merged");
        assertSame(split.root(), forest.getTree(split.root().getTreeId()), "the split tree stays");
        assertTrue(split.root().isSubdivided(), "and stays split");
        assertSame(split.neighbour(), forest.getTree(split.neighbour().getTreeId()), "so does its neighbour");
        assertEquals(List.of(), notFindable(forest, split.entities()));
    }

    private static int countedIn(AdaptiveForest<?, ?, ?> forest, String treeId) throws ReflectiveOperationException {
        var regions = AdaptiveForest.class.getDeclaredField("densityRegions");
        regions.setAccessible(true);
        var region = ((Map<?, ?>) regions.get(forest)).get(treeId);
        var count = region.getClass().getDeclaredField("entityCount");
        count.setAccessible(true);
        return ((AtomicInteger) count.get(region)).get();
    }

    private AdaptiveForest<MortonKey, LongEntityID, String> forest(int maxEntitiesPerTree) {
        return forest(maxEntitiesPerTree, AdaptiveForest.AdaptationConfig.SubdivisionStrategy.TETRAHEDRAL);
    }

    private AdaptiveForest<MortonKey, LongEntityID, String> forest(
    int maxEntitiesPerTree, AdaptiveForest.AdaptationConfig.SubdivisionStrategy strategy) {
        return forest(config(strategy, maxEntitiesPerTree));
    }

    private static AdaptiveForest.AdaptationConfig.Builder config(
    AdaptiveForest.AdaptationConfig.SubdivisionStrategy strategy, int maxEntitiesPerTree) {
        return AdaptiveForest.AdaptationConfig.builder()
                                              .subdivisionStrategy(strategy)
                                              .maxEntitiesPerTree(maxEntitiesPerTree)
                                              .minTreeVolume(1.0f)
                                              .enableAutoSubdivision(false)
                                              .enableAutoMerging(false);
    }

    private AdaptiveForest<MortonKey, LongEntityID, String> forest(AdaptiveForest.AdaptationConfig.Builder config) {
        var forest = new AdaptiveForest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig(), config.build(),
                                                                         new SequentialLongIDGenerator(),
                                                                         "subdivision-" + forests.size());
        forests.add(forest);
        adaptOnTheCallingThread(forest);
        return forest;
    }

    private AdaptiveForest<MortonKey, LongEntityID, String> forest(AdaptiveForest.AdaptationConfig.Builder config,
                                                                   ForestIndexFactory<LongEntityID, String> factory) {
        var forest = new AdaptiveForest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig(), config.build(),
                                                                         new SequentialLongIDGenerator(),
                                                                         "subdivision-" + forests.size(), 0L, factory);
        forests.add(forest);
        adaptOnTheCallingThread(forest);
        return forest;
    }

    private static void adaptOnTheCallingThread(AdaptiveForest<?, ?, ?> forest) {
        try {
            var field = AdaptiveForest.class.getDeclaredField("adaptationExecutor");
            field.setAccessible(true);
            ((ScheduledExecutorService) field.get(forest)).shutdownNow();
            field.set(forest, new ScheduledThreadPoolExecutor(1) {
                @Override
                public void execute(Runnable command) {
                    command.run();
                }
            });
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static TreeNode<MortonKey, LongEntityID, String> tree(
    AdaptiveForest<MortonKey, LongEntityID, String> forest, EntityBounds box) {
        var metadata = TreeMetadata.builder()
                                   .name("root")
                                   .treeType(TreeMetadata.TreeType.OCTREE)
                                   .property("initialBounds", new CubicBounds(box))
                                   .build();
        return forest.getTree(forest.addTree(new Octree<>(new SequentialLongIDGenerator()), metadata));
    }

    private final SequentialLongIDGenerator ids = new SequentialLongIDGenerator();

    private Map<LongEntityID, Point3f> fill(AdaptiveForest<MortonKey, LongEntityID, String> forest,
                                            TreeNode<MortonKey, LongEntityID, String> root, EntityBounds box, int count,
                                            Random random) {
        var entities = new LinkedHashMap<LongEntityID, Point3f>();
        for (int i = 0; i < count; i++) {
            var min = box.getMin();
            var max = box.getMax();
            var p = new Point3f(min.x + random.nextFloat() * (max.x - min.x),
                                min.y + random.nextFloat() * (max.y - min.y),
                                min.z + random.nextFloat() * (max.z - min.z));
            var id = ids.generateID();
            root.getSpatialIndex().insert(id, p, (byte) 0, "e");
            forest.trackEntityInsertion(root.getTreeId(), id, p);
            entities.put(id, p);
        }
        return entities;
    }

    /**
     * The entities that no tree answering a query at their position holds. A tetrahedral tree that holds one must also
     * contain it, unless the position is outside the box the forest was built over.
     */
    private static List<String> notFindable(AdaptiveForest<MortonKey, LongEntityID, String> forest,
                                            Map<LongEntityID, Point3f> entities) {
        var lost = new ArrayList<String>();
        entities.forEach((id, p) -> {
            var holders = forest.routeQuery(new EntityBounds(p, p))
                                .filter(t -> t.getSpatialIndex().containsEntity(id))
                                .toList();
            if (holders.size() != 1) {
                lost.add(p + " is held by " + holders.size() + " trees at its position");
            } else if (holders.getFirst().getTreeBounds() instanceof TetrahedralBounds bounds && !p.equals(OUTSIDE)
            && !inside(bounds, p)) {
                lost.add(p + " is outside " + bounds + " which holds it");
            }
        });
        return lost;
    }

    /** Barycentric containment from the four vertices, independent of the bounds' own containment test. */
    private static boolean inside(TetrahedralBounds tet, Point3f p) {
        var at = tet.vertices();
        var corners = new double[4][];
        for (int k = 0; k < 4; k++) {
            corners[k] = new double[] { at[k].x, at[k].y, at[k].z };
        }
        var whole = determinant(corners);
        for (int i = 0; i < 4; i++) {
            var opposite = corners.clone();
            opposite[i] = new double[] { p.x, p.y, p.z };
            if (determinant(opposite) * whole < -1e-6 * whole * whole) {
                return false;
            }
        }
        return true;
    }

    private static double determinant(double[][] p) {
        double ax = p[1][0] - p[0][0], ay = p[1][1] - p[0][1], az = p[1][2] - p[0][2];
        double bx = p[2][0] - p[0][0], by = p[2][1] - p[0][1], bz = p[2][2] - p[0][2];
        double cx = p[3][0] - p[0][0], cy = p[3][1] - p[0][1], cz = p[3][2] - p[0][2];
        return ax * (by * cz - bz * cy) - ay * (bx * cz - bz * cx) + az * (bx * cy - by * cx);
    }

    private static EntityBounds cube(float origin, float side) {
        return new EntityBounds(new Point3f(origin, origin, origin),
                                new Point3f(origin + side, origin + side, origin + side));
    }
}
