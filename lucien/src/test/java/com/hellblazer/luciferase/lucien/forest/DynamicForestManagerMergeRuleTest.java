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
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * On an {@link AdaptiveForest} the merge strategy of a {@link DynamicForestManager} picks the candidates, and the
 * forest's own rules decide what may be merged. A group a caller passes to {@code mergeTrees} is allowed or refused as
 * a whole; a pass of {@code checkAndMergeTrees} merges a group the rules allow, and a part of one they refuse. Each test that takes
 * {@code automatic} runs a merge both ways. On a plain {@link Forest} no rule applies.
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
    @Test
    void aGroupIsHeldToHalfTheMaximumAsAWhole() {
        var first = cube("first", 0, 0, 0, 4);
        var middle = cube("middle", 512, 0, 0, 4);
        var last = cube("last", 1024, 0, 0, 4);

        assertRefused(false, "half the split threshold", middle, first, last);
    }

    @Test
    void aGroupWithOneTreeApartIsRefusedWhole() {
        var target = cube("target", 0, 0, 0, 2);
        var near = cube("near", 512, 0, 0, 2);
        var apart = cube("apart", 2048, 0, 0, 2);

        assertRefused(false, "neither overlap nor touch", target, near, apart);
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

    // ===== What a pass makes of a group =====

    @Test
    void aPassMergesAsMuchOfAGroupAsTheMaximumAllows() {
        var first = cube("first", 0, 0, 0, 4);
        var middle = cube("middle", 512, 0, 0, 4);
        var last = cube("last", 1024, 0, 0, 4);
        var left = contents().get(last);

        assertTrue(merge(true, middle, first, last));

        assertNull(forest.getTree(first));
        assertEquals(8, forest.getTree(middle).getSpatialIndex().entityCount());
        assertEquals(left, contents().get(last), "the tree left out is not touched");
        assertEquals(1, warnings().size(), warnings().toString());
        assertTrue(warnings().get(0).contains("half the split threshold"), warnings().get(0));
    }

    @Test
    void aPassLeavesOutATreeThatIsApart() {
        var target = cube("target", 0, 0, 0, 2);
        var near = cube("near", 512, 0, 0, 2);
        var apart = cube("apart", 2048, 0, 0, 2);
        var left = contents().get(apart);

        assertTrue(merge(true, target, apart, near));

        assertNull(forest.getTree(near));
        assertEquals(left, contents().get(apart));
        assertEquals(1, warnings().size(), warnings().toString());
    }

    /**
     * The far end of a row is reached only once the middle has joined, whatever order the strategy lists them in. The
     * tree apart keeps the group from being allowed whole.
     */
    @Test
    void aPassTakesATreeThatAnotherMakesReachable() {
        var first = cube("first", 0, 0, 0, 3);
        var middle = cube("middle", 512, 0, 0, 3);
        var last = cube("last", 1024, 0, 0, 3);
        var apart = cube("apart", 4096, 0, 0, 1);

        assertTrue(merge(true, first, last, middle, apart));

        assertNull(forest.getTree(middle));
        assertNull(forest.getTree(last));
        assertNotNull(forest.getTree(apart));
        assertEquals(9, forest.getTree(first).getSpatialIndex().entityCount());
    }

    /** Three underused quarters of a square beside a busy one: the box around all three covers the busy one. */
    @Test
    void aPassIsNotStarvedByAGroupThatCannotBeMergedWhole() {
        manager.shutdown();
        ((AdaptiveForest<?, ?, ?>) forest).shutdown();
        var config = AdaptiveForest.AdaptationConfig.builder().enableAutoSubdivision(false)
                                                    .enableAutoMerging(false).build();
        use(new AdaptiveForest<>(ForestConfig.defaultConfig(), config, idGenerator, "starved"));
        cube("corner", 0, 0, 0, 10);
        cube("right", 512, 0, 0, 10);
        cube("up", 0, 512, 0, 10);
        var busy = hold(add(new Octree<>(idGenerator), "busy", cubic(512, 512, 0)), 512, 512, 0, 0);
        for (var i = 0; i < 200; i++) {
            insert(busy, idGenerator.generateID(), new Point3f(520 + 2 * i, 600, 10));
        }
        var before = contents().get(busy);

        assertEquals(1, manager.checkAndMergeTrees());

        assertEquals(3, forest.getTreeCount());
        assertEquals(before, contents().get(busy));
        assertEquals(230, contents().values().stream().mapToInt(Map::size).sum());
    }

    @Test
    void aTreeLeftOutOfAGroupIsOfferedAgainInTheSamePass() {
        var target = cube("target", 0, 0, 0, 2);
        var near = cube("near", 512, 0, 0, 2);
        var apart = cube("apart", 2048, 0, 0, 2);
        var spare = cube("spare", 2560, 0, 0, 2);
        var offers = new ArrayList<List<String>>();
        manager.setMergeStrategy(trees -> {
            offers.add(trees.stream().map(TreeNode::getTreeId).sorted().toList());
            var group = offers.size() == 1 ? List.of(target, near, apart) : List.of(apart, spare);
            return List.of(new DynamicForestManager.MergeGroup(group, group.get(0)));
        });

        assertEquals(2, manager.checkAndMergeTrees());

        assertEquals(2, offers.size());
        assertEquals(List.of(apart, spare).stream().sorted().toList(), offers.get(1), "not the target that refused it");
        assertEquals(4, forest.getTree(apart).getSpatialIndex().entityCount());
    }

    @Test
    void theDefaultStrategyProposesNothingOverHalfTheMaximum() {
        cube("first", 0, 0, 0, 6);
        cube("second", 512, 0, 0, 6);

        assertEquals(0, manager.checkAndMergeTrees());

        assertEquals(2, forest.getTreeCount());
        assertEquals(List.of(), warnings(), "not proposed, so not refused");
    }

    /** The box of any two of them holds space of the third, so only the three together are allowed. */
    @Test
    void aPassMergesAGroupThatIsAllowedOnlyWhole() {
        var big = block("big", 0, 0, 0, 768, 4);
        var near = block("near", 0, 0, 768, 256, 1);
        var far = block("far", 0, 512, 768, 256, 1);

        assertMerged(true, 6, big, near, far);
    }

    /** The middle tree takes neither side into itself while the busy tree is in the notch, but it has another partner. */
    @Test
    void aTargetThatTakesNothingIsOfferedAnotherPartner() {
        var diagonal = cube("diagonal", 0, 0, 0, 2);
        var middle = cube("middle", 512, 512, 0, 2);
        var beside = cube("beside", 1024, 512, 0, 2);
        var busy = cube("busy", 512, 0, 0, 8);
        var offers = new ArrayList<Set<String>>();
        manager.setMergeStrategy(trees -> {
            var ids = trees.stream().map(TreeNode::getTreeId).collect(Collectors.toSet());
            offers.add(ids);
            if (!ids.contains(middle)) {
                return List.of();
            }
            var partner = ids.contains(diagonal) ? diagonal : beside;
            return ids.contains(partner) ? List.of(
            new DynamicForestManager.MergeGroup(List.of(middle, partner), middle)) : List.of();
        });
        var left = contents().get(diagonal);

        assertEquals(1, manager.checkAndMergeTrees());

        assertNull(forest.getTree(beside));
        assertEquals(4, forest.getTree(middle).getSpatialIndex().entityCount());
        assertEquals(left, contents().get(diagonal));
        assertEquals(List.of(Set.of(diagonal, middle, beside, busy), Set.of(diagonal, beside, busy),
                             Set.of(middle, beside, busy)), offers);
        assertEquals(1, warnings().size(), warnings().toString());
    }

    @Test
    void theSourcesOfATargetThatTakesNothingAreOfferedWithoutIt() {
        var tet = tetrahedron("tet", 4096);
        var first = cube("first", 0, 0, 0, 2);
        var second = cube("second", 512, 0, 0, 2);
        manager.setMergeStrategy(trees -> {
            var ids = trees.stream().map(TreeNode::getTreeId).collect(Collectors.toSet());
            var group = ids.contains(tet) ? List.of(tet, first, second) : List.of(first, second);
            return ids.containsAll(group) ? List.of(new DynamicForestManager.MergeGroup(group, group.get(0)))
                                          : List.of();
        });

        assertEquals(1, manager.checkAndMergeTrees());

        assertNull(forest.getTree(second));
        assertEquals(4, forest.getTree(first).getSpatialIndex().entityCount());
    }

    /** Every offer is refused: three rounds withhold a target each, one more withholds the refused source, and no more. */
    @Test
    void aPassThatIsAlwaysRefusedEnds() {
        var trees = List.of(cube("a", 0, 0, 0, 1), cube("b", 2048, 0, 0, 1), cube("c", 4096, 0, 0, 1),
                            cube("d", 6144, 0, 0, 1));
        var offers = new int[1];
        manager.setMergeStrategy(offered -> {
            offers[0]++;
            var ids = offered.stream().map(TreeNode::getTreeId).sorted().toList();
            return ids.size() < 2 ? List.of()
                                  : List.of(new DynamicForestManager.MergeGroup(List.of(ids.getFirst(), ids.getLast()),
                                                                        ids.getFirst()));
        });

        assertEquals(0, manager.checkAndMergeTrees());

        assertEquals(trees.size(), offers[0]);
        assertEquals(4, forest.getTreeCount());
    }

    @Test
    void aLaterOfferReadsTheCountsAsTheRoundBeforeLeftThem() {
        var target = cube("target", 0, 0, 0, 4);
        var source = cube("source", 512, 0, 0, 4);
        var alone = cube("alone", 4096, 0, 0, 1);
        var apart = cube("apart", 8192, 0, 0, 1);
        var counts = new ArrayList<Integer>();
        manager.setMergeStrategy(trees -> {
            trees.stream()
                 .filter(tree -> tree.getTreeId().equals(target))
                 .forEach(tree -> counts.add(tree.getEntityCount()));
            return counts.size() > 1 ? List.of() : List.of(
            new DynamicForestManager.MergeGroup(List.of(target, source), target),
            new DynamicForestManager.MergeGroup(List.of(alone, apart), alone));
        });

        manager.checkAndMergeTrees();

        assertEquals(List.of(4, 8), counts.subList(0, 2));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aSourceNamedTwiceIsMergedOnce(boolean plain) {
        if (plain) {
            manager.shutdown();
            ((AdaptiveForest<?, ?, ?>) forest).shutdown();
            use(new Forest<>(ForestConfig.defaultConfig()));
        }
        var target = cube("target", 0, 0, 0, 1);
        var source = cube("source", 512, 0, 0, 2);

        assertTrue(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, source, source), target)));

        assertNull(forest.getTree(source));
        assertEquals(3, forest.getTree(target).getSpatialIndex().entityCount());
    }

    // ===== Removing a tree =====

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aTreeIsNotRemovedIntoATargetWithOtherSettings(boolean named) {
        var source = cube("source", 0, 0, 0, 2);
        var other = otherSettings(512, 2);

        assertNotRemoved(named, "differ in node capacity", source, other);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aTreeIsNotRemovedIntoATetrahedralTarget(boolean named) {
        var source = cube("source", 0, 0, 0, 2);
        var tet = tetrahedron("tet", 512);

        assertNotRemoved(named, "tetrahedral bounds", source, tet);
    }

    /** As a split target: naming it is refused with nothing to move, and with none named none is needed. */
    @Test
    void anEmptyTreeIsNotRemovedNamingATargetThatFails() {
        var source = cube("source", 0, 0, 0, 0);
        var tet = tetrahedron("tet", 512);

        assertFalse(manager.removeTree(source, tet));

        assertNotNull(forest.getTree(source));
        assertTrue(manager.removeTree(source, null));
    }

    @Test
    void theChoiceOfATargetPassesOverTreesThatFail() {
        var source = cube("source", 0, 0, 0, 2);
        var other = otherSettings(512, 0);
        var tet = tetrahedron("tet", 1024);
        var good = cube("good", 2048, 0, 0, 3);
        var before = contents();
        // The choice goes by the counts: the two that fail hold the fewest
        forest.refreshAllStatistics();

        assertTrue(manager.removeTree(source, null));

        assertNull(forest.getTree(source));
        assertEquals(5, forest.getTree(good).getSpatialIndex().entityCount());
        assertEquals(before.get(other), contents().get(other));
        assertEquals(before.get(tet), contents().get(tet));
        assertEquals(List.of(), warnings());
    }

    @Test
    void aTreeNoOtherCanTakeIsKeptWithOneWarning() {
        var source = cube("source", 0, 0, 0, 2);
        otherSettings(512, 1);
        otherSettings(1536, 1);
        tetrahedron("tet", 1024);
        var before = contents();

        assertFalse(manager.removeTree(source, null));

        assertEquals(before, contents());
        assertEquals(1, warnings().size(), warnings().toString());
        // Each reason there is, once
        var warning = warnings().get(0);
        assertEquals(2, warning.split("differ in node capacity", -1).length, warning);
        assertTrue(warning.contains("tetrahedral bounds"), warning);
    }

    /** A merge builds an index and cannot build this kind; a removal builds none. */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aTreeIsRemovedIntoOneOfTheSameIndexSubclass(boolean named) {
        var source = hold(add(new CustomOctree(idGenerator), "source", cubic(0, 0, 0)), 0, 0, 0, 2);
        var target = hold(add(new CustomOctree(idGenerator), "target", cubic(512, 0, 0)), 512, 0, 0, 2);
        assertRefused(false, "a merged tree cannot be built", target, source);
        var arrived = new HashMap<>(contents().get(target));
        arrived.putAll(contents().get(source));

        assertTrue(manager.removeTree(source, named ? target : null), () -> warnings().toString());

        assertNull(forest.getTree(source));
        assertEquals(arrived, contents().get(target));
    }

    /** Apart, and more than half the maximum between them: a removal has to put the entities somewhere. */
    @Test
    void aRemovalIsNotHeldToTheOtherMergeRules() {
        var source = cube("source", 0, 0, 0, 8);
        var apart = cube("apart", 4096, 0, 0, 8);

        assertTrue(manager.removeTree(source, apart), () -> warnings().toString());

        assertEquals(16, forest.getTree(apart).getSpatialIndex().entityCount());
    }

    @Test
    void aTetrahedralTreeIsRemovedIntoABox() {
        var tet = tetrahedron("tet", 512);
        var box = cube("box", 0, 0, 0, 1);

        assertTrue(manager.removeTree(tet, box), () -> warnings().toString());

        assertEquals(2, forest.getTree(box).getSpatialIndex().entityCount());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aPlainForestRemovesIntoAnyTarget(boolean named) {
        manager.shutdown();
        ((AdaptiveForest<?, ?, ?>) forest).shutdown();
        use(new Forest<>(ForestConfig.defaultConfig()));
        var source = cube("source", 0, 0, 0, 2);
        var other = otherSettings(512, 2);
        assertTrue(manager.removeTree(source, named ? other : null));
        var tet = tetrahedron("tet", 1024);

        assertTrue(manager.removeTree(other, named ? tet : null));

        assertEquals(5, forest.getTree(tet).getSpatialIndex().entityCount());
    }

    // ===== A forest that changes under a merge =====

    /** The source splits between the copy of its second entity and the removal of it. */
    @Test
    void aSourceSplitDuringItsMergeLeavesNoEntityHeldTwice() {
        var hooked = hooked();
        var entities = new ForestEntityManager<>(forest, idGenerator);
        var target = cube("target", 0, 0, 0, 0);
        var source = cube("source", 512, 0, 0, 0);
        var held = new ArrayList<LongEntityID>();
        held.add(managed(entities, target, new Point3f(10, 10, 10)));
        for (var i = 0; i < 3; i++) {
            held.add(managed(entities, source, new Point3f(600 + 100 * i, 100, 100)));
        }
        var copies = new int[1];
        hooked.onCopy = treeId -> {
            if (treeId.equals(target) && ++copies[0] == 2) {
                for (var i = 0; i < 24; i++) {
                    held.add(managed(entities, source, new Point3f(520 + 20 * i, 300 + 5 * i, 300)));
                }
                hooked.performDensityAnalysis();
                ForestTestUtil.awaitAdaptation(hooked);
            }
        };

        var merged = manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, source), target));

        assertFalse(merged);
        assertTrue(forest.getTree(source).isSubdivided(), "the fixture splits the source");
        assertEquals(2, forest.getTree(target).getSpatialIndex().entityCount(), "what moved before the split stays");
        for (var id : held) {
            var holders = forest.getAllTrees()
                                .stream()
                                .filter(tree -> tree.getSpatialIndex().containsEntity(id))
                                .toList();
            assertEquals(1, holders.size(), "trees holding " + id);
            assertEquals("direct", holders.get(0).getSpatialIndex().getEntity(id));
            assertEquals(holders.get(0).getTreeId(), entities.getEntityLocation(id).getTreeId(), "entity " + id);
        }
    }

    @Test
    void aTargetRemovedDuringTheMergeKeepsTheSourcesEntities() {
        var hooked = hooked();
        var target = cube("target", 0, 0, 0, 1);
        var source = cube("source", 512, 0, 0, 3);
        var before = contents().get(source);
        hooked.onCopy = treeId -> {
            hooked.onCopy = null;
            forest.removeTree(target);
        };

        assertFalse(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, source), target)));

        assertEquals(before, contents().get(source));
    }

    @Test
    void aSourceRemovedAfterTheCheckMakesTheMergeReturnFalse() {
        var hooked = hooked();
        var target = cube("target", 0, 0, 0, 1);
        var source = cube("source", 512, 0, 0, 1);
        hooked.afterCheck = () -> forest.removeTree(source);

        assertFalse(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, source), target)));

        assertEquals(1, forest.getTree(target).getSpatialIndex().entityCount());
    }

    /** A tree that goes while the rules read it can make the check itself throw. */
    @Test
    void aCheckThatThrowsRefusesTheMerge() {
        var hooked = hooked();
        var target = cube("target", 0, 0, 0, 1);
        var source = cube("source", 512, 0, 0, 1);
        hooked.afterCheck = () -> {
            throw new NullPointerException("a tree that is gone");
        };
        var before = contents();

        assertFalse(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, source), target)));
        assertFalse(merge(true, target, source));

        assertEquals(before, contents());
    }

    // ===== The log =====

    @Test
    void theAutomaticPassLogsARefusalOnce() {
        var target = cube("target", 0, 0, 0, 6);
        var full = cube("full", 512, 0, 0, 5);
        offerEveryPass(List.of(target, full));

        for (var pass = 0; pass < 3; pass++) {
            assertEquals(0, manager.checkAndMergeTrees());
        }
        assertEquals(1, warnings().size(), warnings().toString());

        // A call by the caller says why each time it is made
        assertFalse(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, full), target)));
        assertEquals(2, warnings().size(), warnings().toString());
    }

    @Test
    void aRefusalIsLoggedAgainAfterAPassThatDidNotMeetIt() {
        var target = cube("target", 0, 0, 0, 6);
        var full = cube("full", 512, 0, 0, 5);
        offerEveryPass(List.of(target, full));
        manager.checkAndMergeTrees();
        manager.setMergeStrategy(trees -> List.of());
        manager.checkAndMergeTrees();
        offerEveryPass(List.of(target, full));

        manager.checkAndMergeTrees();

        assertEquals(2, warnings().size(), warnings().toString());
    }

    @Test
    void aRefusalIsLoggedAgainWhenItsReasonChanges() {
        var target = cube("target", 0, 0, 0, 6);
        var full = cube("full", 512, 0, 0, 5);
        offerEveryPass(List.of(target, full));
        manager.checkAndMergeTrees();
        var shared = idGenerator.generateID();
        insert(target, shared, new Point3f(10, 10, 10));
        insert(full, shared, new Point3f(600, 10, 10));

        manager.checkAndMergeTrees();
        manager.checkAndMergeTrees();

        assertEquals(2, warnings().size(), warnings().toString());
        assertTrue(warnings().get(1).contains("both hold entity"), warnings().get(1));
    }

    /** The count a tree holds is no part of the reason: more entities do not make it a new one. */
    @Test
    void aGrowingGroupIsNotLoggedAgain() {
        var target = cube("target", 0, 0, 0, 6);
        var full = cube("full", 512, 0, 0, 5);
        offerEveryPass(List.of(target, full));
        manager.checkAndMergeTrees();
        insert(full, idGenerator.generateID(), new Point3f(900, 10, 10));

        manager.checkAndMergeTrees();

        assertEquals(1, warnings().size(), warnings().toString());
    }

    @Test
    void aGroupNamingATreeThatIsNotThereIsLoggedOnce() {
        var target = cube("target", 0, 0, 0, 1);
        offerEveryPass(List.of(target, "gone"));

        for (var pass = 0; pass < 3; pass++) {
            manager.checkAndMergeTrees();
        }

        assertEquals(1, warnings().size(), warnings().toString());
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

    private static final class CustomOctree extends Octree<LongEntityID, String> {
        private CustomOctree(SequentialLongIDGenerator idGenerator) {
            super(idGenerator);
        }
    }

    /** An adaptive forest a test can reach into while a merge is under way. */
    private static final class Hooked extends AdaptiveForest<MortonKey, LongEntityID, String> {
        private Consumer<String> onCopy;
        private Runnable         afterCheck;

        private Hooked(AdaptationConfig config, SequentialLongIDGenerator idGenerator) {
            super(ForestConfig.defaultConfig(), config, idGenerator, "hooked");
        }

        @Override
        void entityCopied(String treeId, LongEntityID entityId, Point3f position) {
            super.entityCopied(treeId, entityId, position);
            if (onCopy != null) {
                onCopy.accept(treeId);
            }
        }

        @Override
        String mergeRefusal(Collection<String> treeIds) {
            var refusal = super.mergeRefusal(treeIds);
            if (afterCheck != null) {
                afterCheck.run();
            }
            return refusal;
        }
    }

    private Hooked hooked() {
        manager.shutdown();
        ((AdaptiveForest<?, ?, ?>) forest).shutdown();
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(
                                                    AdaptiveForest.AdaptationConfig.SubdivisionStrategy.OCTANT)
                                                    .maxEntitiesPerTree(MAX_PER_TREE)
                                                    .enableAutoMerging(false)
                                                    .build();
        var hooked = new Hooked(config, idGenerator);
        use(hooked);
        return hooked;
    }

    /** An entity the manager holds and density tracking counts. */
    private LongEntityID managed(ForestEntityManager<MortonKey, LongEntityID, String> entities, String treeId,
                                 Point3f at) {
        var id = idGenerator.generateID();
        assertEquals(treeId, entities.insertInto(treeId, id, "direct", at, null));
        ((AdaptiveForest<MortonKey, LongEntityID, String>) forest).trackEntityInsertion(treeId, id, at);
        return id;
    }

    private void offerEveryPass(List<String> group) {
        manager.setMergeStrategy(trees -> List.of(new DynamicForestManager.MergeGroup(group, group.get(0))));
    }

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

    /** A tree whose index splits its nodes at another size than the rest. */
    private String otherSettings(float x, int count) {
        return hold(add(new Octree<>(idGenerator, 7, (byte) 21), "other", cubic(x, 0, 0)), x, 0, 0, count);
    }

    /** Removal is refused, by name or by the manager's own choice among the trees there are. */
    private void assertNotRemoved(boolean named, String reason, String source, String target) {
        var before = contents();

        assertFalse(manager.removeTree(source, named ? target : null), "refused");

        assertEquals(before, contents(), "a refused removal changes nothing");
        assertEquals(1, warnings().size(), warnings().toString());
        assertTrue(warnings().get(0).contains(reason), warnings().get(0));
    }

    /** As {@link #cube}, of any edge. */
    private String block(String name, float x, float y, float z, float edge, int count) {
        var bounds = new CubicBounds(new EntityBounds(new Point3f(x, y, z), new Point3f(x + edge, y + edge, z + edge)));
        var id = add(new Octree<>(idGenerator), name, bounds);
        for (var i = 0; i < count; i++) {
            insert(id, idGenerator.generateID(), new Point3f(x + 20 + 40 * i, y + 30 + 30 * i, z + 40 + 20 * i));
        }
        return id;
    }

    /** A tree of the cube of edge 512 anchored at the point, holding {@code count} entities. */
    private String cube(String name, float x, float y, float z, int count) {
        return hold(add(new Octree<>(idGenerator), name, cubic(x, y, z)), x, y, z, count);
    }

    private String tetrahedron(String name, int x) {
        var bounds = ForestTestUtil.boundsOf(new Tet(x, 0, 0, (byte) 12, (byte) 0));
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
