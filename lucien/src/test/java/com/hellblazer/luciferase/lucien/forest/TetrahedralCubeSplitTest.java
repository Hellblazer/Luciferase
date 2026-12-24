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
 * The TETRAHEDRAL split of a cube. A cube that is a Tetree grid cell is split into the six tetrahedra of types 0 to 5
 * that share its anchor and its level, which tile exactly that cube. Any other cube is refused.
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

        var tets = childTets(6);
        double volume = 0;
        for (int type = 0; type < 6; type++) {
            var tet = tets.get(type);
            assertEquals(type, tet.type(), "type");
            assertEquals(11, tet.l(), "the tets are at the cube's own level");
            assertEquals(1024, tet.x(), "anchor x");
            assertEquals(1024, tet.y(), "anchor y");
            assertEquals(1024, tet.z(), "anchor z");
            volume += new TetrahedralBounds(tet).volume();
        }
        assertEquals(Math.pow(1024, 3), volume, Math.pow(1024, 3) * 1e-6, "the six volumes make up the cube's");

        for (var point : interior) {
            assertEquals(1, tets.stream().filter(t -> t.contains12DOP(point.x, point.y, point.z)).count(),
                         "tets containing " + point);
        }
        assertEachHeldByOneChildThatContainsIt(all);
    }

    @Test
    void aCubeWhoseEdgeIsNoPowerOfTwoIsRefused() {
        assertRefusedOnAdd(box(0, 0, 0, 2000, 2000, 2000), "not a power of two");
    }

    @Test
    void aCubeOffItsGridIsRefused() {
        assertRefusedOnAdd(box(1000, 0, 0, 2024, 1024, 1024), "not a multiple of their edge 1024");
    }

    @Test
    void theWholeDomainIsRefused() {
        float domain = 1 << 21;
        assertRefusedOnAdd(box(0, 0, 0, domain, domain, domain), "type 0 only");
    }

    @Test
    void aBoxThatIsNoCubeIsRefused() {
        assertRefusedOnAdd(box(0, 0, 0, 1024, 512, 1024), "are not a cube");
    }

    @Test
    void aCubeWithANegativeAnchorIsRefused() {
        assertRefusedOnAdd(box(-1024, 0, 0, 0, 1024, 1024), "negative anchor");
    }

    @Test
    void aCubeThatReachesOutOfTheDomainIsRefused() {
        float half = 1 << 20;
        assertRefusedOnAdd(box(2 * half, 0, 0, 3 * half, half, half), "outside the domain");
    }

    /** Without initialBounds there is nothing to check when the tree is added. */
    @Test
    void aTreeWithoutCubeBoundsIsRefusedWhenItIsToBeSplit() {
        create(config());
        var unbounded = addTree(null);
        var cell = addTree(box(0, 0, 0, 1024, 1024, 1024));
        fill(unbounded);
        fill(cell);

        var refusal = assertThrows(IllegalStateException.class, forest::checkAndAdapt);
        ForestTestUtil.awaitAdaptation(forest);

        assertTrue(refusal.getMessage().contains(unbounded), refusal.getMessage());
        assertTrue(refusal.getMessage().contains("no cube bounds"), refusal.getMessage());
        assertFalse(forest.getTree(unbounded).isSubdivided(), "not split, by tetrahedra or anything else");
        assertTrue(forest.getTree(unbounded).getChildTreeIds().isEmpty());
        assertEquals(6, forest.getTree(cell).getChildTreeIds().size(), "the other tree is split");
    }

    @Test
    void boundsChangedAfterTheTreeWasAddedAreCheckedWhenItIsToBeSplit() {
        create(config());
        var treeId = addTree(box(0, 0, 0, 1024, 1024, 1024));
        forest.getTree(treeId).setTreeBounds(new CubicBounds(box(0, 0, 0, 1000, 1000, 1000)));
        fill(treeId);

        var refusal = assertThrows(IllegalStateException.class, forest::checkAndAdapt);
        ForestTestUtil.awaitAdaptation(forest);

        assertTrue(refusal.getMessage().contains("not a power of two"), refusal.getMessage());
        assertEquals(1, forest.getTreeCount());
        assertEquals(0, forest.getSubdivisionCount());
    }

    /** An insertion and the periodic analysis report such a tree in the log, and go on with the rest. */
    @Test
    void aBackgroundCheckDoesNotThrowForATreeItCannotSplit() {
        create(config().densityCheckInterval(1).enableAutoSubdivision(true));
        var unbounded = addTree(null);
        var cell = addTree(box(0, 0, 0, 1024, 1024, 1024));

        fill(unbounded);
        fill(cell);
        ForestTestUtil.awaitAdaptation(forest);
        forest.performDensityAnalysis();

        assertFalse(forest.getTree(unbounded).isSubdivided());
        assertTrue(forest.getTree(cell).isSubdivided());
    }

    private void assertRefusedOnAdd(EntityBounds bounds, String reason) {
        create(config());

        var refusal = assertThrows(IllegalArgumentException.class, () -> addTree(bounds));

        assertTrue(refusal.getMessage().contains(reason), refusal.getMessage());
        assertTrue(refusal.getMessage().contains(bounds.getMin().toString()), refusal.getMessage());
        assertEquals(0, forest.getTreeCount(), "the tree was not added");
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
        assertEquals(21, ((TetrahedralBounds) forest.getTree(tetId).getTreeBounds()).tet().l());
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
        var id = idGenerator.generateID();
        forest.getTree(treeId).getSpatialIndex().insert(id, point, (byte) 10, "at " + point);
        forest.trackEntityInsertion(treeId, id, point);
    }

    private void fill(String treeId) {
        for (int i = 0; i < 10; i++) {
            insert(treeId, new Point3f(10 + i, 10 + i, 10 + i));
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

    private List<Tet> childTets(int expected) {
        var children = forest.getTree(rootId).getChildTreeIds();
        assertEquals(expected, children.size(), "children of the cube");
        return children.stream()
                       .map(id -> ((TetrahedralBounds) forest.getTree(id).getTreeBounds()).tet())
                       .toList();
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
