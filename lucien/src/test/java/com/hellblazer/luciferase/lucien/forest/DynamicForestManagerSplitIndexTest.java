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
        List<String> warnings = logged.list.stream()
                                           .filter(event -> event.getLevel().isGreaterOrEqual(Level.WARN))
                                           .map(ILoggingEvent::getFormattedMessage)
                                           .toList();
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains(reason), warnings.get(0));
    }

    private static final class OwnOctree extends Octree<LongEntityID, String> {
        OwnOctree(SequentialLongIDGenerator ids, int capacity) {
            super(ids, capacity, DEPTH, SPANNING);
        }
    }
}
