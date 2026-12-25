// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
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
        SHARED("already in the forest"),
        OTHER_CLASS("is not a"),
        OTHER_CAPACITY("node capacity"),
        OTHER_DEPTH("maximum depth"),
        OTHER_SPANNING("spanning policy"),
        OTHER_SETTING("mark");

        private final String reason;

        Fault(String reason) {
            this.reason = reason;
        }
    }

    @ParameterizedTest
    @EnumSource(Fault.class)
    void aSplitWithAFaultyIndexIsUndoneAndLosesNothing(Fault fault) {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 5, 0,
                                                                        faulty(fault));
        var source = markedOctree("alpha");
        var rootId = add(forest, source, 0, 1024);
        var inserted = fill(forest, rootId, 24, 1, 1000);

        try (var errors = new LoggedErrors()) {
            adapt(forest);

            var logged = errors.messagesWithCauses();
            assertEquals(1, logged.size(), logged.toString());
            assertTrue(logged.get(0).contains(fault.reason), logged.get(0));
        }
        assertEquals(1, forest.getTreeCount());
        assertFalse(forest.getTree(rootId).isSubdivided());
        assertHeld(inserted, forest, List.of(rootId));
    }

    @ParameterizedTest
    @EnumSource(value = Fault.class, mode = EnumSource.Mode.EXCLUDE, names = "SHARED")
    void aMergeWithAFaultyIndexLeavesBothTreesAndSaysWhyOnce(Fault fault) {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.OCTANT, 10_000, 100,
                                                                        faulty(fault));
        var leftId = add(forest, markedOctree("alpha"), 0, 512);
        var rightId = add(forest, markedOctree("alpha"), 512, 1024);
        var left = fill(forest, leftId, 4, 1, 500);
        var right = fill(forest, rightId, 4, 513, 500);

        try (var errors = new LoggedErrors()) {
            forest.performDensityAnalysis();
            forest.performDensityAnalysis();

            var logged = errors.messagesWithCauses();
            assertEquals(1, logged.size(), logged.toString());
            assertTrue(logged.get(0).contains(fault.reason), logged.get(0));
        }
        assertEquals(2, forest.getTreeCount());
        assertHeld(left, forest, List.of(leftId));
        assertHeld(right, forest, List.of(rightId));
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

    private ForestIndexFactory<LongEntityID, String> faulty(Fault fault) {
        var shared = markedOctree("alpha");
        return (source, kind) -> switch (fault) {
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
        };
    }

    /** {@code maxEntities} and {@code minEntities} of zero turn merging off; a null factory gives the default. */
    private <Key extends SpatialKey<Key>> AdaptiveForest<Key, LongEntityID, String> create(
    SubdivisionStrategy strategy, int maxEntities, int minEntities, ForestIndexFactory<LongEntityID, String> factory) {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(strategy)
                                                    .maxEntitiesPerTree(maxEntities)
                                                    .minEntitiesPerTree(minEntities)
                                                    .densityCheckInterval(1_000_000)
                                                    .enableAutoSubdivision(false)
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
