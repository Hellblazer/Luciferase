// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * On an {@link AdaptiveForest} the merge strategy of a {@link DynamicForestManager} picks the candidates, and the
 * forest's own rules decide whether each group may be merged: a group is merged whole or not at all. Each test that
 * takes {@code automatic} runs a merge both ways, by {@code mergeTrees} and by {@code checkAndMergeTrees}. On a plain
 * {@link Forest} no rule applies.
 */
@Timeout(60)
class DynamicForestManagerMergeRuleTest {

    /** Half of this is the most a merge may leave in one tree: 10. */
    private static final int MAX_PER_TREE = 20;

    private final SequentialLongIDGenerator                             idGenerator = new SequentialLongIDGenerator();
    private final ListAppender<ILoggingEvent>                           appender    = new ListAppender<>();
    private final Logger                                                logger      =
    (Logger) LoggerFactory.getLogger(DynamicForestManager.class);
    private       Forest<MortonKey, LongEntityID, String>               forest;
    private       DynamicForestManager<MortonKey, LongEntityID, String> manager;

    @BeforeEach
    void adaptive() {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .maxEntitiesPerTree(MAX_PER_TREE)
                                                    .enableAutoSubdivision(false)
                                                    .enableAutoMerging(false)
                                                    .build();
        use(new AdaptiveForest<>(ForestConfig.defaultConfig(), config, idGenerator, "merge-rules"));
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void shutdown() {
        logger.detachAppender(appender);
        appender.stop();
        manager.shutdown();
        if (forest instanceof AdaptiveForest<?, ?, ?> adaptive) {
            adaptive.shutdown();
        }
    }

    // ===== One rule at a time =====

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void treesThatDoNotTouchAreNotMerged(boolean automatic) {
        var target = cube("target", 0, 0, 0, 2);
        var apart = cube("apart", 2048, 0, 0, 2);

        assertRefused(automatic, "neither overlap nor touch", target, apart);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void treesWhoseSettingsDifferAreNotMerged(boolean automatic) {
        var target = cube("target", 0, 0, 0, 2);
        var other = hold(add(new Octree<>(idGenerator, 7, (byte) 21), "other", cubic(512, 0, 0)), 512, 0, 0, 2);

        assertRefused(automatic, "differ in node capacity", target, other);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aTetrahedralTreeIsNotMergedIntoABox(boolean automatic) {
        var target = cube("target", 0, 0, 0, 2);
        var tet = tetrahedron("tet", 512);

        assertRefused(automatic, "tetrahedral bounds", target, tet);
    }

    /** The forest's own pairwise merge takes no tetrahedron, so neither does one named as the target. */
    @Test
    void aBoxIsNotMergedIntoATetrahedralTree() {
        var box = cube("box", 0, 0, 0, 2);
        var tet = tetrahedron("tet", 512);

        assertRefused(false, "tetrahedral bounds", tet, box);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void treesHoldingMoreThanHalfTheMaximumAreNotMerged(boolean automatic) {
        var target = cube("target", 0, 0, 0, 6);
        var full = cube("full", 512, 0, 0, 5);

        assertRefused(automatic, "half the split threshold", target, full);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void treesHoldingHalfTheMaximumAreMerged(boolean automatic) {
        var target = cube("target", 0, 0, 0, 5);
        var source = cube("source", 512, 0, 0, 5);

        assertMerged(automatic, 10, target, source);
    }

    /** The two boxes touch along an edge, so the box around them covers the cube beside both. */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aMergeWhoseBoxHoldsAThirdTreesSpaceIsRefused(boolean automatic) {
        var target = cube("target", 0, 0, 0, 2);
        var diagonal = cube("diagonal", 512, 512, 0, 2);
        cube("beside", 512, 0, 0, 2);

        assertRefused(automatic, "holds space of tree", target, diagonal);
    }

    @Test
    void treesThatHoldTheSameIdAreNotMerged() {
        var target = cube("target", 0, 0, 0, 2);
        var source = cube("source", 512, 0, 0, 2);
        var shared = idGenerator.generateID();
        insert(target, shared, new Point3f(10, 10, 10));
        insert(source, shared, new Point3f(600, 10, 10));

        assertRefused(false, "both hold entity", target, source);
    }

    /** An empty source would otherwise be removed with nothing to receive it. */
    @Test
    void aMergeIntoATreeTheForestDoesNotHaveIsRefused() {
        var empty = cube("empty", 0, 0, 0, 0);
        var before = contents();

        assertFalse(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(empty), "gone")));

        assertEquals(before, contents());
    }

    // ===== Groups of three =====

    /** The ends of a row do not touch each other; the row is one region. */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aRowOfThreeIsMerged(boolean automatic) {
        var first = cube("first", 0, 0, 0, 3);
        var middle = cube("middle", 512, 0, 0, 3);
        var last = cube("last", 1024, 0, 0, 3);

        assertMerged(automatic, 9, first, last, middle);
    }

    /** Each source with the target holds 8; the three hold 12. */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aGroupIsHeldToHalfTheMaximumAsAWhole(boolean automatic) {
        var first = cube("first", 0, 0, 0, 4);
        var middle = cube("middle", 512, 0, 0, 4);
        var last = cube("last", 1024, 0, 0, 4);

        assertRefused(automatic, "half the split threshold", middle, first, last);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aGroupWithOneTreeApartIsRefusedWhole(boolean automatic) {
        var target = cube("target", 0, 0, 0, 2);
        var near = cube("near", 512, 0, 0, 2);
        var apart = cube("apart", 2048, 0, 0, 2);

        assertRefused(automatic, "neither overlap nor touch", target, near, apart);
    }

    @Test
    void aGroupWhoseLastTreeDiffersInSettingsIsRefusedWhole() {
        var target = cube("target", 0, 0, 0, 2);
        var same = cube("same", 512, 0, 0, 2);
        var other = hold(add(new Octree<>(idGenerator, 7, (byte) 21), "other", cubic(1024, 0, 0)), 1024, 0, 0, 2);

        assertRefused(false, "differ in node capacity", target, same, other);
    }

    @Test
    void aGroupTwoOfWhoseSourcesHoldTheSameIdIsRefusedWhole() {
        var target = cube("target", 0, 0, 0, 2);
        var one = cube("one", 512, 0, 0, 2);
        var two = cube("two", 1024, 0, 0, 2);
        var shared = idGenerator.generateID();
        insert(one, shared, new Point3f(600, 10, 10));
        insert(two, shared, new Point3f(1100, 10, 10));

        assertRefused(false, "holds entity", target, one, two);
    }

    /** No two of the three have a box that covers the notch; the box around all of them does. */
    @Test
    void theBoxOfAWholeGroupMustHoldNoOtherTreesSpace() {
        var corner = cube("corner", 0, 0, 0, 2);
        var right = cube("right", 512, 0, 0, 2);
        var up = cube("up", 0, 512, 0, 2);
        cube("notch", 512, 512, 0, 2);

        assertRefused(false, "holds space of tree", corner, right, up);
    }

    // ===== The log =====

    /** The default strategy offers the same pair on every pass. */
    @Test
    void theAutomaticPassLogsARefusalOnce() {
        var target = cube("target", 0, 0, 0, 6);
        var full = cube("full", 512, 0, 0, 5);

        for (var pass = 0; pass < 3; pass++) {
            assertEquals(0, manager.checkAndMergeTrees());
        }
        assertEquals(1, warnings().size(), warnings().toString());

        // A call by the caller says why each time it is made
        assertFalse(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, full), target)));
        assertEquals(2, warnings().size(), warnings().toString());
    }

    // ===== A plain forest =====

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aPlainForestMergesWhatAnAdaptiveOneRefuses(boolean automatic) {
        manager.shutdown();
        ((AdaptiveForest<?, ?, ?>) forest).shutdown();
        use(new Forest<>(ForestConfig.defaultConfig()));
        var target = cube("target", 0, 0, 0, 8);
        var apart = cube("apart", 2048, 0, 0, 8);
        var other = hold(add(new Octree<>(idGenerator, 7, (byte) 21), "other", cubic(4096, 0, 0)), 4096, 0, 0, 8);

        assertMerged(automatic, 24, target, apart, other);
    }

    // ===== Fixtures =====

    private void use(Forest<MortonKey, LongEntityID, String> used) {
        forest = used;
        manager = new DynamicForestManager<>(forest, new ForestEntityManager<>(forest, idGenerator),
                                             () -> new Octree<>(idGenerator));
    }

    /** Merge the sources into the target, by a direct call or by a pass whose strategy picks exactly this group. */
    private boolean merge(boolean automatic, String target, String... sources) {
        var ids = new ArrayList<String>();
        ids.add(target);
        ids.addAll(List.of(sources));
        var group = new DynamicForestManager.MergeGroup(ids, target);
        if (!automatic) {
            return manager.mergeTrees(group);
        }
        manager.setMergeStrategy(trees -> List.of(group));
        return manager.checkAndMergeTrees() == 1;
    }

    private void assertRefused(boolean automatic, String reason, String target, String... sources) {
        var before = contents();

        assertFalse(merge(automatic, target, sources), "refused");

        assertEquals(before, contents(), "a refused merge changes nothing");
        assertEquals(1, warnings().size(), warnings().toString());
        assertTrue(warnings().get(0).contains(reason), warnings().get(0));
    }

    private void assertMerged(boolean automatic, int held, String target, String... sources) {
        assertTrue(merge(automatic, target, sources), () -> "merged: " + warnings());

        for (var source : sources) {
            assertNull(forest.getTree(source), "source " + source);
        }
        assertEquals(held, forest.getTree(target).getSpatialIndex().entityCount());
        assertEquals(List.of(), warnings());
    }

    private Map<String, Map<LongEntityID, Point3f>> contents() {
        var contents = new HashMap<String, Map<LongEntityID, Point3f>>();
        forest.getAllTrees()
              .forEach(tree -> contents.put(tree.getTreeId(),
                                            new HashMap<>(tree.getSpatialIndex().getEntitiesWithPositions())));
        return contents;
    }

    private List<String> warnings() {
        return List.copyOf(appender.list)
                   .stream()
                   .filter(event -> event.getLevel() == Level.WARN)
                   .map(ILoggingEvent::getFormattedMessage)
                   .toList();
    }

    /** A tree of the cube of edge 512 anchored at the point, holding {@code count} entities. */
    private String cube(String name, float x, float y, float z, int count) {
        return hold(add(new Octree<>(idGenerator), name, cubic(x, y, z)), x, y, z, count);
    }

    private String tetrahedron(String name, int x) {
        var bounds = new TetrahedralBounds(new Tet(x, 0, 0, (byte) 12, (byte) 0));
        var id = add(new Octree<>(idGenerator), name, bounds);
        // Inside the type 0 tetrahedron of the cell: x >= z >= y
        insert(id, idGenerator.generateID(), new Point3f(x + 300, 100, 200));
        return id;
    }

    private static CubicBounds cubic(float x, float y, float z) {
        return new CubicBounds(new EntityBounds(new Point3f(x, y, z), new Point3f(x + 512, y + 512, z + 512)));
    }

    private String add(Octree<LongEntityID, String> index, String name, TreeBounds bounds) {
        return forest.addTree(index, TreeMetadata.builder()
                                                 .name(name)
                                                 .treeType(TreeMetadata.TreeType.OCTREE)
                                                 .property("initialBounds", bounds)
                                                 .build());
    }

    private String hold(String treeId, float x, float y, float z, int count) {
        // A plain forest does not read the bounds property
        forest.getTree(treeId).expandGlobalBounds(cubic(x, y, z).bounds());
        for (var i = 0; i < count; i++) {
            insert(treeId, idGenerator.generateID(), new Point3f(x + 20 + 40 * i, y + 30 + 30 * i, z + 40 + 20 * i));
        }
        return treeId;
    }

    private void insert(String treeId, LongEntityID id, Point3f at) {
        forest.getTree(treeId).getSpatialIndex().insert(id, at, (byte) 10, "direct");
    }
}
