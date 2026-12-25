// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A {@code DynamicForestManager} splits a tree into indexes of its supplier's. They have to be of the tree's kind and
 * construction settings, and are given its other settings; otherwise the tree is not split.
 */
class DynamicForestManagerSplitIndexTest {

    private static final int                  CAPACITY = 7;
    private static final byte                 DEPTH    = 15;
    private static final EntitySpanningPolicy SPANNING = EntitySpanningPolicy.withSpanning();

    private final SequentialLongIDGenerator                             idGenerator = new SequentialLongIDGenerator();
    private       Forest<MortonKey, LongEntityID, String>               forest;
    private       DynamicForestManager<MortonKey, LongEntityID, String> manager;
    private       ListAppender<ILoggingEvent>                           logged;
    private       ch.qos.logback.classic.Logger                         logger;
    private       String                                                treeId;

    @BeforeEach
    void setUp() {
        forest = new Forest<>(ForestConfig.defaultConfig());
        logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(DynamicForestManager.class);
        logged = new ListAppender<>();
        logged.start();
        logger.addAppender(logged);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logged);
        logged.stop();
        if (manager != null) {
            manager.shutdown();
        }
    }

    @Test
    void thePiecesOfASplitHaveTheSourcesSettings() {
        var source = new OwnOctree(idGenerator, CAPACITY);
        for (var setting : IndexSetting.values()) {
            setting.apply(source);
        }
        manage(source, () -> new OwnOctree(idGenerator, CAPACITY));

        assertTrue(manager.splitTree(forest.getTree(treeId)));

        assertEquals(8, forest.getTreeCount());
        for (var tree : forest.getAllTrees()) {
            assertEquals(OwnOctree.class, tree.getSpatialIndex().getClass());
            assertNull(source.differingSetting(tree.getSpatialIndex()), tree.getTreeId());
        }
    }

    @Test
    void aSubclassTreeIsNotSplitIntoTheSuppliersOwnClass() {
        var source = new OwnOctree(idGenerator, CAPACITY);
        manage(source, () -> new Octree<>(idGenerator, CAPACITY, DEPTH, SPANNING));

        assertRefused("is not a " + OwnOctree.class.getName());
    }

    @Test
    void aTreeIsNotSplitIntoIndexesBuiltOtherwise() {
        manage(new OwnOctree(idGenerator, CAPACITY), () -> new OwnOctree(idGenerator, CAPACITY + 1));

        assertRefused("node capacity");
    }

    @Test
    void aSupplierThatGivesOneIndexTwiceSplitsNothing() {
        var shared = new OwnOctree(idGenerator, CAPACITY);
        manage(new OwnOctree(idGenerator, CAPACITY), () -> shared);

        assertRefused("more than once");
    }

    @Test
    void aSupplierThatThrowsIsReportedOnce() {
        var attempts = new AtomicInteger();
        manage(new OwnOctree(idGenerator, CAPACITY), () -> {
            throw new IllegalStateException("attempt " + attempts.incrementAndGet());
        });

        assertRefused("making it threw java.lang.IllegalStateException");
        assertEquals(2, attempts.get(), "a caller's own split is tried each time");
    }

    @Test
    void anErrorFromTheSupplierIsReportedOnce() {
        manage(new OwnOctree(idGenerator, CAPACITY), () -> {
            throw new AssertionError("no index today");
        });

        assertRefused("making it threw java.lang.AssertionError");
    }

    @Test
    void aDifferingSettingThatThrowsIsReportedOnce() {
        manage(new TouchyOctree(idGenerator), () -> new TouchyOctree(idGenerator));

        assertRefused("making it threw java.lang.UnsupportedOperationException");
    }

    @Test
    void anOutOfMemoryErrorFromTheSupplierReachesTheCaller() {
        var oom = new OutOfMemoryError("thrown by the test");
        manage(new OwnOctree(idGenerator, CAPACITY), () -> {
            throw oom;
        });

        assertSame(oom, assertThrows(OutOfMemoryError.class, () -> manager.splitTree(forest.getTree(treeId))));
    }

    /** What the manager recorded of a tree goes with the tree, however it leaves the forest. */
    @Test
    void theRefusalOfATreeTheForestRemovesIsForgotten() {
        manage(new OwnOctree(idGenerator, CAPACITY), () -> new Octree<>(idGenerator, CAPACITY, DEPTH, SPANNING));
        assertFalse(manager.splitTree(forest.getTree(treeId)));
        assertEquals(1, manager.refusedSplitCount());

        assertTrue(forest.removeTree(treeId));

        assertEquals(0, manager.refusedSplitCount());
    }

    @Test
    void theRefusalOfATreeThatIsMergedAwayIsForgotten() {
        manage(new OwnOctree(idGenerator, CAPACITY), () -> new Octree<>(idGenerator, CAPACITY, DEPTH, SPANNING));
        var target = forest.addTree(new OwnOctree(idGenerator, CAPACITY));
        assertFalse(manager.splitTree(forest.getTree(treeId)));
        assertEquals(1, manager.refusedSplitCount());

        assertTrue(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, treeId), target)));

        assertEquals(0, manager.refusedSplitCount());
    }

    /** As the automatic management does: a pass for a tree already refused, and unchanged, does nothing. */
    @Test
    void aPassBuildsNothingForARefusedTreeUntilItChanges() {
        var asked = new AtomicInteger();
        var source = new OwnOctree(idGenerator, CAPACITY);
        manage(source, () -> {
            asked.incrementAndGet();
            return new Octree<>(idGenerator, CAPACITY, DEPTH, SPANNING);
        });
        manager.setSplitStrategy(new DynamicForestManager.EntityCountSplitStrategy<>(5));
        forest.getTree(treeId).refreshStatistics();

        assertEquals(0, manager.checkAndSplitTrees());
        assertEquals(0, manager.checkAndSplitTrees());
        assertEquals(0, manager.checkAndSplitTrees());

        assertEquals(1, asked.get());
        source.insert(idGenerator.generateID(), new Point3f(5, 5, 5), (byte) 10, "entity");
        assertEquals(0, manager.checkAndSplitTrees());
        assertEquals(2, asked.get(), "the tree has changed");
        assertEquals(1, warnings().size(), warnings().toString());
        assertTrue(logged.list.stream().noneMatch(event -> event.getFormattedMessage().startsWith("Splitting tree")),
                   "no tree was split");
    }

    private void manage(AbstractSpatialIndex<MortonKey, LongEntityID, String> source,
                        Supplier<AbstractSpatialIndex<MortonKey, LongEntityID, String>> supplier) {
        manager = new DynamicForestManager<>(forest, new ForestEntityManager<>(forest, idGenerator), supplier);
        var box = new EntityBounds(new Point3f(0, 0, 0), new Point3f(1024, 1024, 1024));
        treeId = forest.addTree(source, TreeMetadata.builder()
                                                    .name("root")
                                                    .treeType(TreeMetadata.TreeType.OCTREE)
                                                    .property("initialBounds", new CubicBounds(box))
                                                    .build());
        forest.getTree(treeId).expandGlobalBounds(box);
        for (int i = 0; i < 10; i++) {
            source.insert(idGenerator.generateID(), new Point3f(50 + 90 * i, 60 + 80 * i, 70 + 70 * i), (byte) 10,
                          "entity");
        }
    }

    /** Asked twice: refused both times, changing nothing, and warned of once. */
    private void assertRefused(String reason) {
        assertFalse(manager.splitTree(forest.getTree(treeId)));
        assertFalse(manager.splitTree(forest.getTree(treeId)));

        assertEquals(1, forest.getTreeCount());
        assertEquals(10, forest.getTree(treeId).getSpatialIndex().entityCount());
        var warnings = warnings();
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains(reason), warnings.get(0));
    }

    private List<String> warnings() {
        return logged.list.stream()
                          .filter(event -> event.getLevel().isGreaterOrEqual(Level.WARN))
                          .map(ILoggingEvent::getFormattedMessage)
                          .toList();
    }

    /** Cannot compare itself with anything. */
    private static final class TouchyOctree extends Octree<LongEntityID, String> {
        TouchyOctree(SequentialLongIDGenerator ids) {
            super(ids, CAPACITY, DEPTH, SPANNING);
        }

        @Override
        public String differingSetting(AbstractSpatialIndex<?, LongEntityID, String> other) {
            throw new UnsupportedOperationException("cannot compare");
        }
    }

    private static final class OwnOctree extends Octree<LongEntityID, String> {
        OwnOctree(SequentialLongIDGenerator ids, int capacity) {
            super(ids, capacity, DEPTH, SPANNING);
        }
    }
}
