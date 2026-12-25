// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import ch.qos.logback.classic.Level;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.occlusion.DSOCConfiguration;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.prism.PrismKey;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Predicate;

import static com.hellblazer.luciferase.lucien.forest.AdaptiveForest.AdaptationConfig.SubdivisionStrategy;
import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.adapt;
import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.awaitAdaptation;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A forest given a {@link ForestIndexFactory} builds the trees of a split and of a merge with it, so that a tree whose
 * index is a class of the caller's own splits and merges into trees of that class, set as their source was.
 */
class AdaptiveForestIndexFactoryTest {

    private static final int                  CAPACITY = 7;
    private static final byte                 DEPTH    = 15;
    private static final EntitySpanningPolicy SPANNING = EntitySpanningPolicy.withSpanning();
    /** Not the bare class name, which the names of this test's classes contain. */
    private static final String NAMES_THE_HOOK = "give the AdaptiveForest a ForestIndexFactory";

    private final SequentialLongIDGenerator                     idGenerator = new SequentialLongIDGenerator();
    private final List<AdaptiveForest<?, LongEntityID, String>> forests     = new ArrayList<>();

    /** Whether the periodic analysis of the forests made from here on splits trees. */
    private boolean autoSubdivision;

    @AfterEach
    void shutdown() {
        forests.forEach(AdaptiveForest::shutdown);
    }

    @ParameterizedTest
    @EnumSource(value = SubdivisionStrategy.class, mode = EnumSource.Mode.EXCLUDE, names = "TETRAHEDRAL")
    void everyChildOfASubclassTreeIsTheSubclass(SubdivisionStrategy strategy) {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(strategy, 5, 0, marked());
        var source = configured(markedOctree("alpha"));
        var rootId = add(forest, source, 0, 1024);
        var inserted = fill(forest, rootId, 24, 1, 1000);

        adapt(forest);

        var children = forest.getTree(rootId).getChildTreeIds();
        assertFalse(children.isEmpty(), "split");
        for (var child : children) {
            assertMarked(MarkedOctree.class, "alpha", source, forest.getTree(child).getSpatialIndex());
        }
        assertHeld(inserted, forest, children);
        assertEquals(0, source.entityCount());
    }

    /** A cube's tetrahedra are in Tetrees, which the factory makes too, and so are their Bey children. */
    @Test
    void aSubclassCubeSplitsIntoTheFactorysTetreesAndTheyIntoTheirOwnKind() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.TETRAHEDRAL, 5, 0, marked());
        var source = configured(markedOctree("alpha"));
        var rootId = add(forest, source, 0, 1024);
        var inserted = fill(forest, rootId, 24, 1, 1000);

        adapt(forest);

        var children = forest.getTree(rootId).getChildTreeIds();
        assertEquals(6, children.size());
        for (var child : children) {
            assertMarked(MarkedTetree.class, "alpha", source, forest.getTree(child).getSpatialIndex());
        }
        assertHeld(inserted, forest, children);

        var tetrahedron = children.get(0);
        var centre = ((TetrahedralBounds) forest.getTree(tetrahedron).getTreeBounds()).centroid();
        for (int i = 0; i < 10; i++) {
            inserted.add(insert(forest, tetrahedron, new Point3f(centre.x + i, centre.y, centre.z)));
        }
        adapt(forest);

        var grandchildren = forest.getTree(tetrahedron).getChildTreeIds();
        assertEquals(8, grandchildren.size(), "Bey children");
        for (var grandchild : grandchildren) {
            assertMarked(MarkedTetree.class, "alpha", source, forest.getTree(grandchild).getSpatialIndex());
        }
        assertHeld(inserted, forest, forest.getLeaves().stream().map(TreeNode::getTreeId).toList());
    }

    @Test
    void aSubclassOfTetreeSplitsIntoItsOwnKind() {
        AdaptiveForest<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String> forest = create(
        SubdivisionStrategy.TETRAHEDRAL, 5, 0, marked());
        var source = new MarkedTetree(idGenerator, CAPACITY, DEPTH, SPANNING, "beta");
        var rootId = add(forest, source, 0, 1024);
        var inserted = fill(forest, rootId, 24, 1, 1000);

        adapt(forest);

        var children = forest.getTree(rootId).getChildTreeIds();
        assertEquals(6, children.size());
        for (var child : children) {
            assertMarked(MarkedTetree.class, "beta", source, forest.getTree(child).getSpatialIndex());
        }
        assertHeld(inserted, forest, children);
    }

    @Test
    void twoSubclassTreesMergeIntoTheSubclass() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 10_000, 100,
                                                                        marked());
        var left = configured(markedOctree("alpha"));
        var right = configured(markedOctree("alpha"));
        var leftId = add(forest, left, 0, 512);
        var rightId = add(forest, right, 512, 1024);
        var inserted = fill(forest, leftId, 12, 1, 500);
        inserted.addAll(fill(forest, rightId, 12, 513, 500));

        forest.performDensityAnalysis();

        assertEquals(1, forest.getTreeCount(), "merged");
        var merged = forest.getAllTrees().get(0);
        assertNotSame(left, merged.getSpatialIndex());
        assertNotSame(right, merged.getSpatialIndex());
        assertMarked(MarkedOctree.class, "alpha", left, merged.getSpatialIndex());
        assertHeld(inserted, forest, List.of(merged.getTreeId()));
    }

    /** The set merge builds nothing: the parent comes back, as the index it was. */
    @Test
    void theChildrenOfASubclassMergeBackIntoIt() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 10, 100, marked());
        var source = markedOctree("alpha");
        var rootId = add(forest, source, 0, 1024);
        var inserted = fill(forest, rootId, 24, 1, 1000);
        adapt(forest);
        var children = forest.getTree(rootId).getChildTreeIds();
        assertFalse(children.isEmpty(), "split");

        // Leave four, under half the split threshold
        for (var child : children) {
            var index = forest.getTree(child).getSpatialIndex();
            for (var id : List.copyOf(index.getEntitiesWithPositions().keySet())) {
                if (inserted.size() > 4) {
                    index.removeEntity(id);
                    forest.trackEntityRemoval(child, id);
                    inserted.remove(id);
                }
            }
        }
        forest.performDensityAnalysis();

        assertEquals(1, forest.getTreeCount(), "merged back");
        assertSame(source, forest.getTree(rootId).getSpatialIndex());
        assertHeld(inserted, forest, List.of(rootId));
    }

    @Test
    void aSubclassWithoutAFactoryIsNotSplitAndTheReasonNamesTheHook() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 5, 0, null);
        var rootId = add(forest, markedOctree("alpha"), 0, 1024);
        var inserted = fill(forest, rootId, 24, 1, 1000);

        var refusal = assertThrows(IllegalStateException.class, forest::checkAndAdapt);
        awaitAdaptation(forest);

        assertTrue(refusal.getMessage().contains(NAMES_THE_HOOK), refusal.getMessage());
        assertEquals(1, forest.getTreeCount());
        assertHeld(inserted, forest, List.of(rootId));
    }

    @Test
    void subclassTreesWithoutAFactoryAreNotMergedAndTheReasonNamesTheHook() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 10_000, 100, null);
        var leftId = add(forest, markedOctree("alpha"), 0, 512);
        var rightId = add(forest, markedOctree("alpha"), 512, 1024);
        fill(forest, leftId, 4, 1, 500);
        fill(forest, rightId, 4, 513, 500);

        try (var errors = new LoggedErrors()) {
            forest.performDensityAnalysis();
            forest.performDensityAnalysis();

            assertEquals(2, forest.getTreeCount());
            assertEquals(1, errors.messages().size(), errors.messages().toString());
            assertTrue(errors.messages().get(0).contains(NAMES_THE_HOOK), errors.messages().get(0));
        }
    }

    /** The factory lets a {@code DynamicForestManager} merge the subclass too: it asks the forest's rules. */
    @Test
    void theForestsMergeRulesAllowASubclassTheFactorySupports() {
        AdaptiveForest<MortonKey, LongEntityID, String> with = create(SubdivisionStrategy.OCTANT, 10_000, 0, marked());
        AdaptiveForest<MortonKey, LongEntityID, String> without = create(SubdivisionStrategy.OCTANT, 10_000, 0, null);

        var allowed = List.of(add(with, markedOctree("alpha"), 0, 512), add(with, markedOctree("alpha"), 512, 1024));
        var refused = List.of(add(without, markedOctree("alpha"), 0, 512),
                              add(without, markedOctree("alpha"), 512, 1024));

        assertNull(with.mergeRefusal(allowed));
        assertTrue(without.mergeRefusal(refused).contains(NAMES_THE_HOOK), without.mergeRefusal(refused));
    }

    /** A subclass reports a setting of its own through {@code differingSetting}, and the forest heeds it. */
    @Test
    void treesThatDifferInASettingOfTheSubclassAreNotMerged() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 10_000, 100,
                                                                        marked());
        var leftId = add(forest, markedOctree("alpha"), 0, 512);
        var rightId = add(forest, markedOctree("gamma"), 512, 1024);
        fill(forest, leftId, 4, 1, 500);
        fill(forest, rightId, 4, 513, 500);

        try (var errors = new LoggedErrors()) {
            forest.performDensityAnalysis();
            forest.performDensityAnalysis();

            assertEquals(2, forest.getTreeCount());
            assertEquals(1, errors.messages().size(), errors.messages().toString());
            assertTrue(errors.messages().get(0).contains("differ in mark"), errors.messages().get(0));
        }
    }

    @Test
    void aSubclassTheFactoryDoesNotSupportIsRefused() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 5, 0, marked());
        var rootId = add(forest, new Octree<>(idGenerator) {
        }, 0, 1024);
        fill(forest, rootId, 24, 1, 1000);

        var refusal = assertThrows(IllegalStateException.class, forest::checkAndAdapt);
        awaitAdaptation(forest);

        assertTrue(refusal.getMessage().contains(NAMES_THE_HOOK), refusal.getMessage());
        assertEquals(1, forest.getTreeCount());
    }

    /** An index a factory returns that would lose, share or change entities or settings, and why it is refused. */
    private enum Fault {
        NOTHING("returned null"),
        SOURCE("holds entities"),
        NOT_EMPTY("holds entities"),
        SHARED("more than once"),
        OTHER_CLASS("is not a"),
        OTHER_CAPACITY("node capacity"),
        OTHER_DEPTH("maximum depth"),
        OTHER_SPANNING("spanning policy"),
        OTHER_SETTING("mark"),
        DSOC("DSOC enabled and the source has not"),
        THROWS("no index today");

        private final String reason;

        Fault(String reason) {
            this.reason = reason;
        }
    }

    @ParameterizedTest
    @EnumSource(Fault.class)
    void aSplitWithAFaultyIndexChangesNothingAndSaysWhyOnce(Fault fault) {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 5, 0,
                                                                        faulty(fault));
        assertSplitRefusedOnce(forest, markedOctree("alpha"), fault.reason);
    }

    /** The same checks on a cube's tetrahedra, whose class and settings are not compared as a child's are. */
    @ParameterizedTest
    @EnumSource(value = Fault.class, mode = EnumSource.Mode.EXCLUDE, names = { "SOURCE", "OTHER_SETTING" })
    void aTetrahedralSplitWithAFaultyIndexChangesNothingAndSaysWhyOnce(Fault fault) {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.TETRAHEDRAL, 5, 0,
                                                                        faultyTetree(fault));
        assertSplitRefusedOnce(forest, markedOctree("alpha"), fault.reason);
    }

    @ParameterizedTest
    @EnumSource(value = Fault.class, mode = EnumSource.Mode.EXCLUDE, names = "SHARED")
    void aMergeWithAFaultyIndexLeavesBothTreesAndSaysWhyOnce(Fault fault) {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 10_000, 100,
                                                                        faulty(fault));
        assertMergeRefusedOnce(forest, markedOctree("alpha"), markedOctree("alpha"), fault.reason);
    }

    @Test
    void aPrismOfAnotherWorldSizeIsNotSplitInto() {
        AdaptiveForest<PrismKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 5, 0, widerPrism());
        assertSplitRefusedOnce(forest, new Prism<>(idGenerator, 4096f, 15), "world size");
    }

    @Test
    void aPrismOfAnotherWorldSizeIsNotMergedInto() {
        AdaptiveForest<PrismKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 10_000, 100,
                                                                        widerPrism());
        assertMergeRefusedOnce(forest, new Prism<>(idGenerator, 4096f, 15), new Prism<>(idGenerator, 4096f, 15),
                               "world size");
    }

    @Test
    void theIndexOfAnotherTreeIsNotTaken() {
        var other = markedOctree("alpha");
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 5, 0, factory(
        (source, kind) -> other, source -> true));
        var rootId = add(forest, markedOctree("alpha"), 0, 1024);
        add(forest, other, 2048, 3072);
        var inserted = fill(forest, rootId, 24, 1, 1000);

        try (var errors = new LoggedErrors()) {
            adapt(forest);

            assertEquals(1, errors.messages().size(), errors.messages().toString());
            assertTrue(errors.messages().get(0).contains("already in the forest"), errors.messages().get(0));
        }
        assertEquals(2, forest.getTreeCount());
        assertHeld(inserted, forest, List.of(rootId));
    }

    /** Every index of a split is made and checked before the first child is added. */
    @Test
    void aFactoryThatFailsOnTheThirdIndexLeavesTheForestUntouched() {
        var made = new AtomicInteger();
        var marked = marked();
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 5, 0, factory(
        (source, kind) -> made.incrementAndGet() == 3 ? null : marked.create(source, kind), source -> true));
        var rootId = add(forest, markedOctree("alpha"), 0, 1024);
        var inserted = fill(forest, rootId, 24, 1, 1000);
        var events = new ArrayList<ForestEvent>();
        forest.addEventListener(events::add);

        adapt(forest);

        assertEquals(3, made.get(), "no index is asked for after the one that failed");
        assertEquals(List.of(), events);
        assertEquals(1, forest.getTreeCount());
        assertFalse(forest.getTree(rootId).isSubdivided());
        assertHeld(inserted, forest, List.of(rootId));
    }

    /** Each check tries the split again, and each is waited for, so that each could report it. */
    @Test
    void aSplitThatKeepsFailingIsReportedOncePerTree() {
        var attempts = new AtomicInteger();
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 5, 0, factory(
        (source, kind) -> {
            throw new IllegalStateException("attempt " + attempts.incrementAndGet());
        }, source -> true));
        var rootId = add(forest, markedOctree("alpha"), 0, 1024);
        fill(forest, rootId, 24, 1, 1000);

        try (var errors = new LoggedErrors()) {
            for (int i = 0; i < 5; i++) {
                adapt(forest);
            }

            assertEquals(5, attempts.get(), "tried at each check");
            assertEquals(1, errors.messages().size(), errors.messages().toString());
            assertTrue(errors.messagesWithCauses().get(0).endsWith("attempt 1"), errors.messagesWithCauses().get(0));
        }
    }

    @Test
    void thePeriodicAnalysisSplitsWithTheFactory() {
        autoSubdivision = true;
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 5, 0, marked());
        var source = markedOctree("alpha");
        var rootId = add(forest, source, 0, 1024);
        var inserted = fill(forest, rootId, 24, 1, 1000);

        forest.performDensityAnalysis();

        var children = forest.getTree(rootId).getChildTreeIds();
        assertEquals(8, children.size());
        children.forEach(id -> assertMarked(MarkedOctree.class, "alpha", source, forest.getTree(id).getSpatialIndex()));
        assertHeld(inserted, forest, children);
    }

    @Test
    void aSplitThatThePeriodicAnalysisKeepsFailingIsReportedOnce() {
        autoSubdivision = true;
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 5, 0,
                                                                        faulty(Fault.NOTHING));
        var rootId = add(forest, markedOctree("alpha"), 0, 1024);
        fill(forest, rootId, 24, 1, 1000);

        try (var errors = new LoggedErrors()) {
            for (int i = 0; i < 5; i++) {
                forest.performDensityAnalysis();
            }

            assertEquals(1, errors.messages().size(), errors.messages().toString());
        }
    }

    /**
     * Entities the forest counts and the index does not hold keep the tree crowded through its split, so nothing but
     * the split itself drops what was reported of it.
     */
    @Test
    void aTreeThatWasSplitAndIsRefusedAgainIsReportedAgain() {
        var broken = new AtomicBoolean(true);
        var marked = marked();
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 5, 0, factory(
        (source, kind) -> broken.get() ? null : marked.create(source, kind), source -> true));
        var rootId = add(forest, markedOctree("alpha"), 0, 1024);
        fill(forest, rootId, 12, 1, 1000);
        for (int i = 0; i < 10; i++) {
            forest.trackEntityInsertion(rootId, idGenerator.generateID(), new Point3f(5, 5, 5));
        }

        try (var errors = new LoggedErrors()) {
            adapt(forest);
            broken.set(false);
            adapt(forest);
            var children = List.copyOf(forest.getTree(rootId).getChildTreeIds());
            assertEquals(8, children.size(), "fixture: split once the factory works");
            children.forEach(id -> assertTrue(forest.removeTree(id), id));
            assertFalse(forest.getTree(rootId).isSubdivided(), "fixture: a leaf again");
            broken.set(true);
            adapt(forest);

            assertEquals(2, errors.messages().size(), errors.messages().toString());
        }
    }

    /** A {@code VirtualMachineError} is not the factory's refusal: it is passed on. */
    @Test
    void anOutOfMemoryErrorFromSupportsReachesTheCaller() {
        var oom = new OutOfMemoryError("thrown by the test");
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 5, 0, factory(
        marked()::create, source -> {
            throw oom;
        }));
        var rootId = add(forest, markedOctree("alpha"), 0, 1024);
        var other = add(forest, markedOctree("alpha"), 1024, 2048);
        fill(forest, rootId, 24, 1, 1000);

        assertSame(oom, assertThrows(OutOfMemoryError.class, forest::checkAndAdapt));
        assertSame(oom, assertThrows(OutOfMemoryError.class, () -> forest.mergeRefusal(List.of(rootId, other))));
    }

    /** What catches it is the adaptation thread's own report of an error. Each pass tries again; it is logged once. */
    @Test
    void anOutOfMemoryErrorFromCreateIsNotTakenForARefusal() {
        autoSubdivision = true;
        var attempts = new AtomicInteger();
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 5, 0, factory(
        (source, kind) -> {
            attempts.incrementAndGet();
            throw new OutOfMemoryError("thrown by the test");
        }, source -> true));
        var rootId = add(forest, markedOctree("alpha"), 0, 1024);
        fill(forest, rootId, 24, 1, 1000);

        try (var errors = new LoggedErrors()) {
            forest.performDensityAnalysis();
            forest.performDensityAnalysis();

            assertEquals(2, attempts.get(), "the failed adaptation is tried again");
            assertEquals(1, errors.messages().size(), errors.messages().toString());
            errors.messagesWithCauses()
                  .forEach(message -> assertTrue(message.startsWith("Adaptation failed") && message.endsWith(
                  "thrown by the test"), message));
        }
        assertEquals(1, forest.getTreeCount());
        assertFalse(forest.getTree(rootId).isSubdivided());
    }

    @Test
    void anAdaptationThatKeepsFailingIsLoggedOnceForEachTree() {
        autoSubdivision = true;
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 5, 0, factory(
        (source, kind) -> {
            throw new OutOfMemoryError("thrown by the test");
        }, source -> true));
        var one = add(forest, markedOctree("alpha"), 0, 1024);
        var two = add(forest, markedOctree("alpha"), 2048, 3072);
        fill(forest, one, 24, 1, 1000);
        fill(forest, two, 24, 2049, 3000);

        try (var errors = new LoggedErrors()) {
            forest.performDensityAnalysis();
            forest.performDensityAnalysis();

            var messages = errors.messages();
            assertEquals(2, messages.size(), messages.toString());
            for (var tree : List.of(one, two)) {
                assertTrue(messages.stream().anyMatch(message -> message.endsWith(" for tree " + tree)),
                           messages.toString());
            }
        }
    }

    /** The manager's merges ask the forest the same, again and again. */
    @Test
    void aSupportsThatThrowsIsLoggedWithItsStackOnce() {
        var attempts = new AtomicInteger();
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 5, 0, factory(
        marked()::create, source -> {
            throw new IllegalStateException("attempt " + attempts.incrementAndGet());
        }));
        var left = add(forest, markedOctree("alpha"), 0, 512);
        var right = add(forest, markedOctree("alpha"), 512, 1024);

        try (var warnings = new LoggedErrors(Level.WARN)) {
            var first = forest.mergeRefusal(List.of(left, right));
            var second = forest.mergeRefusal(List.of(left, right));

            assertEquals(first, second, "the reason reads the same at every attempt");
            assertEquals(1, warnings.messages().size(), warnings.messages().toString());
            assertTrue(warnings.messagesWithCauses().get(0).endsWith("attempt 1"),
                       warnings.messagesWithCauses().get(0));
        }
    }

    /**
     * A subclass may compare its own class only. Its cube's tetrahedra are Tetrees, so the forest does not ask it to
     * compare one.
     */
    @Test
    void aSubclassThatComparesOnlyItsOwnClassStillSplitsIntoTetrahedra() {
        var stock = ForestIndexFactory.<LongEntityID, String>stock(idGenerator);
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.TETRAHEDRAL, 5, 0, factory(
        stock::create, source -> true));
        var source = new StrictOctree(idGenerator);
        var rootId = add(forest, source, 0, 1024);
        var inserted = fill(forest, rootId, 24, 1, 1000);

        adapt(forest);

        var children = forest.getTree(rootId).getChildTreeIds();
        assertEquals(6, children.size());
        assertHeld(inserted, forest, children);
    }

    @Test
    void aTetreeSubclassIsAskedForItsOwnKindToSplitIntoTetrahedra() {
        var kinds = new HashSet<ForestIndexFactory.Kind>();
        var marked = marked();
        AdaptiveForest<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String> forest = create(
        SubdivisionStrategy.TETRAHEDRAL, 5, 0, factory((source, kind) -> {
            kinds.add(kind);
            return marked.create(source, kind);
        }, marked::supports));
        var rootId = add(forest, new MarkedTetree(idGenerator, CAPACITY, DEPTH, SPANNING, "beta"), 0, 1024);
        fill(forest, rootId, 24, 1, 1000);

        adapt(forest);

        assertEquals(6, forest.getTree(rootId).getChildTreeIds().size());
        assertEquals(Set.of(ForestIndexFactory.Kind.SAME_AS_SOURCE), kinds);
    }

    /** A default would let a factory claim classes it cannot build, and none would be refused up front. */
    @Test
    void everyFactorySaysWhatItSupports() throws NoSuchMethodException {
        assertFalse(ForestIndexFactory.class.getMethod("supports", AbstractSpatialIndex.class).isDefault());
    }

    @Test
    void aFactoryThatHandsStockAClassItCannotBuildIsToldWhereToHandleIt() {
        var stock = ForestIndexFactory.<LongEntityID, String>stock(idGenerator);
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 5, 0, factory(
        stock::create, source -> true));
        assertSplitRefusedOnce(forest, markedOctree("alpha"), "create and supports");
    }

    @Test
    void aSupportsThatThrowsDoesNotReachTheCallerWhoInserts() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 5, 0, 1,
                                                                        unsure("alpha"));
        var rootId = add(forest, markedOctree("alpha"), 0, 1024);

        try (var errors = new LoggedErrors()) {
            var inserted = fill(forest, rootId, 30, 1, 1000);
            awaitAdaptation(forest);
            forest.performDensityAnalysis();

            assertEquals(1, errors.messages().size(), errors.messages().toString());
            assertTrue(errors.messagesWithCauses().get(0).endsWith("cannot say"), errors.messagesWithCauses().get(0));
            assertHeld(inserted, forest, List.of(rootId));
        }
    }

    @Test
    void aSupportsThatThrowsForOneTreeLeavesTheOthersToBeSplit() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 5, 0,
                                                                        unsure("bad"));
        var bad = add(forest, markedOctree("bad"), 0, 1024);
        var good = add(forest, markedOctree("alpha"), 2048, 3072);
        fill(forest, bad, 24, 1, 1000);
        fill(forest, good, 24, 2049, 1000);

        var refusal = assertThrows(IllegalStateException.class, forest::checkAndAdapt);
        awaitAdaptation(forest);

        assertTrue(refusal.getMessage().contains("failed when asked"), refusal.getMessage());
        assertEquals("cannot say", refusal.getCause().getMessage());
        assertFalse(forest.getTree(bad).isSubdivided());
        assertTrue(forest.getTree(good).isSubdivided(), "the other tree is split");
    }

    @Test
    void aSupportsThatThrowsRefusesItsPairAndTheOthersStillMerge() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 10_000, 100,
                                                                        unsure("bad"));
        var bad = List.of(add(forest, markedOctree("bad"), 0, 100), add(forest, markedOctree("bad"), 100, 200));
        add(forest, markedOctree("alpha"), 1000, 1100);
        add(forest, markedOctree("alpha"), 1100, 1200);

        try (var errors = new LoggedErrors()) {
            forest.performDensityAnalysis();
            forest.performDensityAnalysis();

            assertEquals(1, errors.messages().size(), errors.messages().toString());
            assertTrue(errors.messagesWithCauses().get(0).endsWith("cannot say"), errors.messagesWithCauses().get(0));
        }
        assertEquals(3, forest.getTreeCount(), "the other two merged");
        bad.forEach(id -> assertNotNull(forest.getTree(id), id));
    }

    @Test
    void anErrorFromCreateInAMergeIsLoggedOnce() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 10_000, 100, factory(
        (source, kind) -> {
            throw new AssertionError("no index today");
        }, source -> true));
        assertMergeRefusedOnce(forest, markedOctree("alpha"), markedOctree("alpha"), "no index today");
    }

    @Test
    void theStockFactoryBuildsOnlyTheStockClasses() {
        var stock = ForestIndexFactory.<LongEntityID, String>stock(idGenerator);
        var own = markedOctree("alpha");

        assertFalse(stock.supports(own));
        assertThrows(IllegalStateException.class,
                     () -> stock.create(own, ForestIndexFactory.Kind.SAME_AS_SOURCE));
        assertEquals(Tetree.class, stock.create(own, ForestIndexFactory.Kind.TETREE).getClass());
        assertTrue(stock.supports(new Octree<>(idGenerator)));
    }

    private MarkedOctree markedOctree(String mark) {
        return new MarkedOctree(idGenerator, CAPACITY, DEPTH, SPANNING, mark);
    }

    /** With every setting a forest carries from one index to another set away from its default. */
    private static MarkedOctree configured(MarkedOctree index) {
        for (var setting : IndexSetting.values()) {
            setting.apply(index);
        }
        return index;
    }

    /** Makes the marked classes of this test, and leaves the stock classes to the stock factory. */
    private ForestIndexFactory<LongEntityID, String> marked() {
        var stock = ForestIndexFactory.<LongEntityID, String>stock(idGenerator);
        return new ForestIndexFactory<>() {
            @Override
            public AbstractSpatialIndex<?, LongEntityID, String> create(
            AbstractSpatialIndex<?, LongEntityID, String> source, Kind kind) {
                if (!(source instanceof Marked own)) {
                    return stock.create(source, kind);
                }
                var capacity = source.getMaxEntitiesPerNode();
                var depth = source.getMaxDepth();
                var spanning = source.getSpanningPolicy();
                return kind == Kind.TETREE || source instanceof Tetree
                       ? new MarkedTetree(idGenerator, capacity, depth, spanning, own.mark())
                       : new MarkedOctree(idGenerator, capacity, depth, spanning, own.mark());
            }

            @Override
            public boolean supports(AbstractSpatialIndex<?, LongEntityID, String> source) {
                return source instanceof Marked || stock.supports(source);
            }
        };
    }

    private <Key extends SpatialKey<Key>> void assertSplitRefusedOnce(
    AdaptiveForest<Key, LongEntityID, String> forest, AbstractSpatialIndex<Key, LongEntityID, String> source,
    String reason) {
        var rootId = add(forest, source, 0, 1024);
        var inserted = fill(forest, rootId, 24, 1, 1000);
        var events = new ArrayList<ForestEvent>();
        forest.addEventListener(events::add);

        try (var errors = new LoggedErrors()) {
            adapt(forest);
            adapt(forest);
            forest.performDensityAnalysis();

            assertEquals(1, errors.messages().size(), errors.messages().toString());
            assertTrue(errors.messagesWithCauses().get(0).contains(reason), errors.messagesWithCauses().get(0));
        }
        assertEquals(List.of(), events);
        assertEquals(1, forest.getTreeCount());
        assertFalse(forest.getTree(rootId).isSubdivided());
        assertHeld(inserted, forest, List.of(rootId));
    }

    private <Key extends SpatialKey<Key>> void assertMergeRefusedOnce(
    AdaptiveForest<Key, LongEntityID, String> forest, AbstractSpatialIndex<Key, LongEntityID, String> first,
    AbstractSpatialIndex<Key, LongEntityID, String> second, String reason) {
        var leftId = add(forest, first, 0, 512);
        var rightId = add(forest, second, 512, 1024);
        var left = fill(forest, leftId, 4, 1, 500);
        var right = fill(forest, rightId, 4, 513, 500);

        try (var errors = new LoggedErrors()) {
            forest.performDensityAnalysis();
            forest.performDensityAnalysis();
            forest.performDensityAnalysis();

            assertEquals(1, errors.messages().size(), errors.messages().toString());
            assertTrue(errors.messagesWithCauses().get(0).contains(reason), errors.messagesWithCauses().get(0));
        }
        assertEquals(2, forest.getTreeCount());
        assertHeld(left, forest, List.of(leftId));
        assertHeld(right, forest, List.of(rightId));
    }

    /** A factory of these two functions. */
    private static ForestIndexFactory<LongEntityID, String> factory(
    BiFunction<AbstractSpatialIndex<?, LongEntityID, String>, ForestIndexFactory.Kind,
    AbstractSpatialIndex<?, LongEntityID, String>> create,
    Predicate<AbstractSpatialIndex<?, LongEntityID, String>> supports) {
        return new ForestIndexFactory<>() {
            @Override
            public AbstractSpatialIndex<?, LongEntityID, String> create(
            AbstractSpatialIndex<?, LongEntityID, String> source, Kind kind) {
                return create.apply(source, kind);
            }

            @Override
            public boolean supports(AbstractSpatialIndex<?, LongEntityID, String> source) {
                return supports.test(source);
            }
        };
    }

    /** The marked factory, except that it cannot say whether it supports a tree of this mark. */
    private ForestIndexFactory<LongEntityID, String> unsure(String mark) {
        var marked = marked();
        return factory(marked::create, source -> {
            if (source instanceof Marked own && own.mark().equals(mark)) {
                throw new IllegalStateException("cannot say");
            }
            return marked.supports(source);
        });
    }

    /** A Prism twice as wide as its source. */
    private ForestIndexFactory<LongEntityID, String> widerPrism() {
        return factory((source, kind) -> new Prism<>(idGenerator, 2 * ((Prism<?, ?>) source).getWorldSize(),
                                                     source.getMaxDepth()), source -> true);
    }

    /** As {@link #faulty}, for the Tetrees of a cube's tetrahedra. */
    private ForestIndexFactory<LongEntityID, String> faultyTetree(Fault fault) {
        var shared = tetree(CAPACITY, DEPTH, SPANNING);
        return factory((source, kind) -> switch (fault) {
            case NOTHING -> null;
            case NOT_EMPTY -> {
                var index = tetree(CAPACITY, DEPTH, SPANNING);
                index.insert(idGenerator.generateID(), new Point3f(1, 1, 1), (byte) 10, "stray");
                yield index;
            }
            case SHARED -> shared;
            case OTHER_CLASS -> new Octree<>(idGenerator, CAPACITY, DEPTH, SPANNING);
            case OTHER_CAPACITY -> tetree(CAPACITY + 1, DEPTH, SPANNING);
            case OTHER_DEPTH -> tetree(CAPACITY, (byte) (DEPTH + 1), SPANNING);
            case OTHER_SPANNING -> tetree(CAPACITY, DEPTH, new EntitySpanningPolicy());
            case DSOC -> {
                var index = tetree(CAPACITY, DEPTH, SPANNING);
                index.enableDSOC(DSOCConfiguration.defaultConfig().withEnabled(true), 256, 128);
                yield index;
            }
            case THROWS -> throw new IllegalStateException("no index today");
            case SOURCE, OTHER_SETTING -> throw new AssertionError("not a fault of a Tetree: " + fault);
        }, source -> true);
    }

    private <Key extends SpatialKey<Key>> Tetree<LongEntityID, String> tetree(int capacity, byte depth,
                                                                             EntitySpanningPolicy spanning) {
        return new Tetree<>(idGenerator, capacity, depth, spanning);
    }

    private ForestIndexFactory<LongEntityID, String> faulty(Fault fault) {
        var shared = markedOctree("alpha");
        return factory((source, kind) -> switch (fault) {
            case NOTHING -> null;
            case SOURCE -> source;
            case NOT_EMPTY -> {
                var index = markedOctree("alpha");
                index.insert(idGenerator.generateID(), new Point3f(1, 1, 1), (byte) 10, "stray");
                yield index;
            }
            case SHARED -> shared;
            case OTHER_CLASS -> new Octree<>(idGenerator, CAPACITY, DEPTH, SPANNING);
            case OTHER_CAPACITY -> new MarkedOctree(idGenerator, CAPACITY + 1, DEPTH, SPANNING, "alpha");
            case OTHER_DEPTH -> new MarkedOctree(idGenerator, CAPACITY, (byte) (DEPTH + 1), SPANNING, "alpha");
            case OTHER_SPANNING -> new MarkedOctree(idGenerator, CAPACITY, DEPTH, new EntitySpanningPolicy(), "alpha");
            case OTHER_SETTING -> markedOctree("gamma");
            case DSOC -> {
                var index = markedOctree("alpha");
                IndexSetting.DSOC.apply(index);
                yield index;
            }
            case THROWS -> throw new IllegalStateException("no index today");
        }, source -> true);
    }

    /** {@code maxEntities} and {@code minEntities} of zero turn merging off; a null factory gives the default. */
    private <Key extends SpatialKey<Key>> AdaptiveForest<Key, LongEntityID, String> create(
    SubdivisionStrategy strategy, int maxEntities, int minEntities, ForestIndexFactory<LongEntityID, String> factory) {
        return create(strategy, maxEntities, minEntities, 1_000_000, factory);
    }

    private <Key extends SpatialKey<Key>> AdaptiveForest<Key, LongEntityID, String> create(
    SubdivisionStrategy strategy, int maxEntities, int minEntities, int checkInterval,
    ForestIndexFactory<LongEntityID, String> factory) {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(strategy)
                                                    .maxEntitiesPerTree(maxEntities)
                                                    .minEntitiesPerTree(minEntities)
                                                    .densityCheckInterval(checkInterval)
                                                    .enableAutoSubdivision(autoSubdivision)
                                                    .enableAutoMerging(minEntities > 0)
                                                    .build();
        AdaptiveForest<Key, LongEntityID, String> forest = factory == null
        ? new AdaptiveForest<>(ForestConfig.defaultConfig(), config, idGenerator)
        : new AdaptiveForest<>(ForestConfig.defaultConfig(), config, idGenerator, factory);
        forests.add(forest);
        return forest;
    }

    private <Key extends SpatialKey<Key>> String add(AdaptiveForest<Key, LongEntityID, String> forest,
                                                     AbstractSpatialIndex<Key, LongEntityID, String> index, float min,
                                                     float max) {
        var box = new EntityBounds(new Point3f(min, min, min), new Point3f(max, max, max));
        return forest.addTree(index, TreeMetadata.builder()
                                                 .name("root")
                                                 .treeType(TreeMetadata.TreeType.OCTREE)
                                                 .property("initialBounds", new CubicBounds(box))
                                                 .build());
    }

    private <Key extends SpatialKey<Key>> Set<LongEntityID> fill(AdaptiveForest<Key, LongEntityID, String> forest,
                                                                 String treeId, int count, int from, int span) {
        var random = new Random(from);
        var inserted = new HashSet<LongEntityID>();
        for (int i = 0; i < count; i++) {
            inserted.add(insert(forest, treeId, new Point3f(from + random.nextInt(span), from + random.nextInt(span),
                                                            from + random.nextInt(span))));
        }
        return inserted;
    }

    private <Key extends SpatialKey<Key>> LongEntityID insert(AdaptiveForest<Key, LongEntityID, String> forest,
                                                              String treeId, Point3f at) {
        var id = idGenerator.generateID();
        forest.getTree(treeId).getSpatialIndex().insert(id, at, (byte) 10, "entity");
        forest.trackEntityInsertion(treeId, id, at);
        return id;
    }

    private static void assertMarked(Class<?> kind, String mark, AbstractSpatialIndex<?, LongEntityID, String> source,
                                     AbstractSpatialIndex<?, LongEntityID, String> made) {
        assertEquals(kind, made.getClass());
        assertEquals(mark, ((Marked) made).mark());
        assertEquals(CAPACITY, made.getMaxEntitiesPerNode());
        assertEquals(DEPTH, made.getMaxDepth());
        assertEquals(SPANNING, made.getSpanningPolicy());
        assertNull(source.differingSetting(made));
    }

    /** The trees hold exactly these entities between them, each once. */
    private static <Key extends SpatialKey<Key>> void assertHeld(Set<LongEntityID> expected,
                                                                 AdaptiveForest<Key, LongEntityID, String> forest,
                                                                 List<String> trees) {
        var held = new ArrayList<LongEntityID>();
        trees.forEach(tree -> held.addAll(forest.getTree(tree).getSpatialIndex().getEntitiesWithPositions().keySet()));
        assertEquals(expected.size(), held.size(), "held once each");
        assertEquals(expected, new HashSet<>(held));
    }

    /** What the classes of this test carry that the forest knows nothing of. */
    private interface Marked {
        String mark();
    }

    /** Compares itself with its own class only, as an override that casts {@code other} does. */
    private static final class StrictOctree extends Octree<LongEntityID, String> {
        StrictOctree(SequentialLongIDGenerator ids) {
            super(ids, CAPACITY, DEPTH, SPANNING);
        }

        @Override
        public String differingSetting(AbstractSpatialIndex<?, LongEntityID, String> other) {
            var own = (StrictOctree) other;
            return super.differingSetting(own);
        }
    }

    private static final class MarkedOctree extends Octree<LongEntityID, String> implements Marked {
        private final String mark;

        MarkedOctree(SequentialLongIDGenerator ids, int capacity, byte depth, EntitySpanningPolicy spanning,
                     String mark) {
            super(ids, capacity, depth, spanning);
            this.mark = mark;
        }

        @Override
        public String mark() {
            return mark;
        }

        @Override
        public String differingSetting(AbstractSpatialIndex<?, LongEntityID, String> other) {
            return other instanceof Marked own && !mark.equals(own.mark()) ? "mark" : super.differingSetting(other);
        }
    }

    private static final class MarkedTetree extends Tetree<LongEntityID, String> implements Marked {
        private final String mark;

        MarkedTetree(SequentialLongIDGenerator ids, int capacity, byte depth, EntitySpanningPolicy spanning,
                     String mark) {
            super(ids, capacity, depth, spanning);
            this.mark = mark;
        }

        @Override
        public String mark() {
            return mark;
        }

        @Override
        public String differingSetting(AbstractSpatialIndex<?, LongEntityID, String> other) {
            return other instanceof Marked own && !mark.equals(own.mark()) ? "mark" : super.differingSetting(other);
        }
    }
}
