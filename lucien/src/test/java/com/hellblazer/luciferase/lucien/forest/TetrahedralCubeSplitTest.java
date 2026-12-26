// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;

import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.adapt;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The TETRAHEDRAL split of a box. Every axis-aligned box is split into its six Kuhn tetrahedra, in the order of the
 * types 0 to 5; on a Tetree grid cell those are the six grid tetrahedra of the cell.
 */
class TetrahedralCubeSplitTest {

    private AdaptiveForest<MortonKey, LongEntityID, String> forest;
    private SequentialLongIDGenerator                       idGenerator;
    private Octree<LongEntityID, String>                    index;
    private String                                          rootId;

    @AfterEach
    void shutdown() {
        if (forest != null) {
            forest.shutdown();
        }
    }

    @Test
    void aGridCellCubeIsTiledByItsSixTets() {
        // [1024, 2048]^3 is a cell of level 11
        var interior = new ArrayList<Point3f>();
        var offsets = new float[] { 100, 300, 500, 700, 900 };
        for (var u : offsets) {
            for (var v : offsets) {
                for (var w : offsets) {
                    if (u != v && v != w && u != w) {
                        interior.add(new Point3f(1024 + u, 1024 + v, 1024 + w));
                    }
                }
            }
        }
        // Points that two or six of the tets share: on a face between them, on the diagonal, and at cube corners
        var shared = List.of(new Point3f(1500, 1200, 1200), new Point3f(1700, 1700, 1700),
                             new Point3f(1024, 1024, 1024), new Point3f(2048, 2048, 2048),
                             new Point3f(2048, 1024, 1024));
        var all = new ArrayList<>(interior);
        all.addAll(shared);
        split(1024, 2048, all);

        var tets = childBounds(6);
        var grid = new ArrayList<Tet>();
        double volume = 0;
        for (int type = 0; type < 6; type++) {
            grid.add(new Tet(1024, 1024, 1024, (byte) 11, (byte) type));
            ForestTestUtil.assertIsTet(grid.get(type), tets.get(type), "type " + type);
            volume += tets.get(type).volume();
        }
        assertEquals(Math.pow(1024, 3), volume, Math.pow(1024, 3) * 1e-6, "the six volumes make up the cube's");

        for (var point : interior) {
            assertEquals(1, grid.stream().filter(t -> t.contains12DOP(point.x, point.y, point.z)).count(),
                         "grid tets containing " + point);
            assertEquals(1, tets.stream().filter(t -> t.containsPoint(point.x, point.y, point.z)).count(),
                         "children containing " + point);
        }
        assertEachHeldByOneChildThatContainsIt(all);
    }

    @Test
    void aCubeWhoseEdgeIsNoPowerOfTwoIsSplit() {
        assertSplitIntoItsSix(box(0, 0, 0, 2000, 2000, 2000));
    }

    @Test
    void aCubeOffItsGridIsSplit() {
        assertSplitIntoItsSix(box(1000, 0, 0, 2024, 1024, 1024));
    }

    @Test
    void theWholeDomainIsSplit() {
        float domain = 1 << 21;
        assertSplitIntoItsSix(box(0, 0, 0, domain, domain, domain));
    }

    @Test
    void aBoxThatIsNoCubeIsSplit() {
        assertSplitIntoItsSix(box(0, 0, 0, 1024, 512, 1024));
    }

    @Test
    void aCubeWithANegativeAnchorIsSplit() {
        assertSplitIntoItsSix(box(-10, 0, 0, 54, 64, 64));
    }

    @Test
    void aBoxThatReachesOutOfTheDomainIsSplit() {
        assertSplitIntoItsSix(box(0, 0, 0, 5 << 19, 64, 64));
    }

    @Test
    void aTreeWithoutBoundsIsSplitIntoOctants() {
        create(config());
        var unbounded = addTree(null);
        var cell = addTree(box(0, 0, 0, 1024, 1024, 1024));
        fill(unbounded);
        fill(cell);

        adapt(forest);

        assertEquals(8, forest.getTree(unbounded).getChildTreeIds().size(), "octants");
        assertEquals(6, forest.getTree(cell).getChildTreeIds().size(), "tetrahedra");
    }

    @Test
    void theBoundsSplitAreTheOnesTheTreeHasThen() {
        create(config());
        var treeId = addTree(box(0, 0, 0, 1024, 1024, 1024));
        var changed = box(0, 0, 0, 1000, 1000, 1000);
        forest.getTree(treeId).setTreeBounds(new CubicBounds(changed));
        fill(treeId);

        adapt(forest);

        var children = forest.getTree(treeId).getChildTreeIds();
        assertEquals(TetrahedralBounds.ofBox(changed),
                     children.stream().map(id -> forest.getTree(id).getTreeBounds()).toList());
    }

    /** An insertion and the periodic analysis split a crowded tree, with bounds or without. */
    @Test
    void aBackgroundCheckSplitsATreeWithOrWithoutBounds() {
        create(config().densityCheckInterval(1).enableAutoSubdivision(true));
        var unbounded = addTree(null);
        var cell = addTree(box(0, 0, 0, 1024, 1024, 1024));

        // Both indexes are filled before the forest hears of any of it: the split a crowded tree's insertions ask for runs
        // on another thread, and from then on that tree's index refuses the writes still to be made to it
        var tracked = new ArrayList<Runnable>();
        for (var treeId : List.of(unbounded, cell)) {
            var tree = forest.getTree(treeId).getSpatialIndex();
            for (int i = 0; i < 10; i++) {
                var point = new Point3f(10 + i, 10 + i, 10 + i);
                var id = idGenerator.generateID();
                tree.insert(id, point, (byte) 10, "at " + point);
                tracked.add(() -> forest.trackEntityInsertion(treeId, id, point));
            }
        }
        tracked.forEach(Runnable::run);
        ForestTestUtil.awaitAdaptation(forest);
        // the insertions' check did this: the analysis below would split them too
        assertTrue(forest.getTree(unbounded).isSubdivided(), "no insertion split the tree without bounds");
        assertTrue(forest.getTree(cell).isSubdivided(), "no insertion split the tree with bounds");
        forest.performDensityAnalysis();
        ForestTestUtil.awaitAdaptation(forest);

        assertTrue(forest.getTree(unbounded).isSubdivided());
        assertTrue(forest.getTree(cell).isSubdivided());
    }

    /** Two points inside each of the box's six tetrahedra, then a split: each goes to the child that has it. */
    private void assertSplitIntoItsSix(EntityBounds bounds) {
        var points = new ArrayList<Point3f>();
        var fractions = new float[][] { { 0.7f, 0.3f, 0.5f }, { 0.7f, 0.5f, 0.3f }, { 0.5f, 0.7f, 0.3f },
                                        { 0.3f, 0.7f, 0.5f }, { 0.3f, 0.5f, 0.7f }, { 0.5f, 0.3f, 0.7f } };
        for (var f : fractions) {
            for (var shift : new float[] { 0, 0.01f }) {
                points.add(new Point3f(bounds.getMinX() + (f[0] + shift) * (bounds.getMaxX() - bounds.getMinX()),
                                       bounds.getMinY() + (f[1] + shift) * (bounds.getMaxY() - bounds.getMinY()),
                                       bounds.getMinZ() + (f[2] + shift) * (bounds.getMaxZ() - bounds.getMinZ())));
            }
        }
        create(config());
        rootId = addTree(bounds);
        points.forEach(point -> insert(rootId, point));

        adapt(forest);

        var tets = childBounds(6);
        assertEquals(TetrahedralBounds.ofBox(bounds), tets);
        var children = forest.getTree(rootId).getChildTreeIds();
        for (var child : children) {
            assertEquals(2, forest.getTree(child).getSpatialIndex().entityCount(), "two points in each");
        }
        assertEachHeldByOneChildThatContainsIt(points);
    }

    @Test
    void entitiesSpreadOverATetSpreadOverItsBeyChildren() {
        // Eighteen points inside the type 0 tet (x > z > y) of the cube [0, 1024]^3
        var values = new float[] { 60, 260, 460, 660, 860, 960 };
        var points = new ArrayList<Point3f>();
        for (int a = 0; a < values.length; a++) {
            for (int b = a + 1; b < values.length; b++) {
                for (int c = b + 1; c < values.length; c++) {
                    if (points.size() < 18) {
                        points.add(new Point3f(values[c], values[a], values[b]));
                    }
                }
            }
        }
        split(0, 1024, points);
        var tetId = forest.getTree(rootId).getChildTreeIds().get(0);
        assertEquals(18, forest.getTree(tetId).getSpatialIndex().entityCount(), "all eighteen are in the type 0 tet");

        adapt(forest);

        var children = forest.getTree(tetId).getChildTreeIds();
        assertEquals(8, children.size(), "Bey children");
        int held = 0;
        int occupied = 0;
        for (var childId : children) {
            var count = forest.getTree(childId).getSpatialIndex().entityCount();
            held += count;
            occupied += count > 0 ? 1 : 0;
        }
        assertEquals(18, held, "every entity went down");
        assertTrue(occupied > 1, "occupied Bey children: " + occupied);
        assertEachHeldByAChildThatContainsIt(children, points);
    }

    /** A tet of level 21 has no children, however many entities it holds. */
    @Test
    void aTetAtTheFinestLevelIsNotSplit() {
        var points = new ArrayList<Point3f>();
        for (int i = 0; i < 10; i++) {
            points.add(new Point3f(4.7f, 4.3f, 4.5f));
        }
        split(4, 5, points);
        var tetId = forest.getTree(rootId).getChildTreeIds().get(0);
        ForestTestUtil.assertIsTet(new Tet(4, 4, 4, (byte) 21, (byte) 0), forest.getTree(tetId).getTreeBounds(),
                                   "a tetrahedron of the finest level");
        assertEquals(10, forest.getTree(tetId).getSpatialIndex().entityCount());

        adapt(forest);

        assertEquals(7, forest.getTreeCount(), "the root and six tets");
        assertEquals(1, forest.getSubdivisionCount());
        assertFalse(forest.getTree(tetId).isSubdivided(), "not marked as split");
    }

    private static AdaptiveForest.AdaptationConfig.Builder config() {
        return AdaptiveForest.AdaptationConfig.builder()
                                              .subdivisionStrategy(
                                              AdaptiveForest.AdaptationConfig.SubdivisionStrategy.TETRAHEDRAL)
                                              .maxEntitiesPerTree(5)
                                              .minTreeVolume(0)
                                              .enableAutoSubdivision(false)
                                              .enableAutoMerging(false);
    }

    private void create(AdaptiveForest.AdaptationConfig.Builder config) {
        idGenerator = new SequentialLongIDGenerator();
        forest = new AdaptiveForest<>(ForestConfig.defaultConfig(), config.build(), idGenerator, "cube-split");
    }

    private String addTree(EntityBounds bounds) {
        index = new Octree<>(idGenerator);
        var metadata = TreeMetadata.builder().name("cube").treeType(TreeMetadata.TreeType.OCTREE);
        if (bounds != null) {
            metadata.property("initialBounds", new CubicBounds(bounds));
        }
        return forest.addTree(index, metadata.build());
    }

    private void insert(String treeId, Point3f point) {
        forest.trackEntityInsertion(treeId, store(treeId, point), point);
    }

    /** Put an entity into the tree's index, without the forest counting it. */
    private LongEntityID store(String treeId, Point3f point) {
        var id = idGenerator.generateID();
        forest.getTree(treeId).getSpatialIndex().insert(id, point, (byte) 10, "at " + point);
        return id;
    }

    /**
     * Ten entities, every one in the tree's index before the forest counts any. A count can start a check, and a check
     * can split the tree, whose index then takes no more writes. Each count waits for the check it started, so where one
     * starts a split, the split comes before the next count.
     */
    private void fill(String treeId) {
        var points = new ArrayList<Point3f>();
        var ids = new ArrayList<LongEntityID>();
        for (int i = 0; i < 10; i++) {
            points.add(new Point3f(10 + i, 10 + i, 10 + i));
            ids.add(store(treeId, points.get(i)));
        }
        for (int i = 0; i < 10; i++) {
            forest.trackEntityInsertion(treeId, ids.get(i), points.get(i));
            ForestTestUtil.awaitAdaptation(forest);
        }
    }

    private static EntityBounds box(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        return new EntityBounds(new Point3f(minX, minY, minZ), new Point3f(maxX, maxY, maxZ));
    }

    /** Add the cube [min, max]^3, fill it with the points and split it. */
    private void split(float min, float max, List<Point3f> points) {
        create(config());
        rootId = addTree(box(min, min, min, max, max, max));
        points.forEach(point -> insert(rootId, point));
        adapt(forest);
    }

    private List<TetrahedralBounds> childBounds(int expected) {
        var children = forest.getTree(rootId).getChildTreeIds();
        assertEquals(expected, children.size(), "children of the box");
        return children.stream().map(id -> (TetrahedralBounds) forest.getTree(id).getTreeBounds()).toList();
    }

    private void assertEachHeldByOneChildThatContainsIt(List<Point3f> points) {
        assertEachHeldByAChildThatContainsIt(forest.getTree(rootId).getChildTreeIds(), points);
    }

    /** Each entity is in the index of one child, the root gave all of them up, and that child's tet contains it. */
    private void assertEachHeldByAChildThatContainsIt(List<String> children, List<Point3f> points) {
        for (int i = 0; i < points.size(); i++) {
            var id = new LongEntityID(i);
            var point = points.get(i);
            var holders = children.stream()
                                  .map(forest::getTree)
                                  .filter(child -> child.getSpatialIndex().containsEntity(id))
                                  .toList();
            assertEquals(1, holders.size(), "children holding " + point);
            assertTrue(holders.get(0).getTreeBounds().containsPoint(point.x, point.y, point.z),
                       "the child holding " + point + " contains it");
            assertFalse(index.containsEntity(id), "the root no longer holds " + point);
        }
    }
}
