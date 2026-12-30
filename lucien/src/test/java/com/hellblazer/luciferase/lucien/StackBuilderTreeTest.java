// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The stack builder places entities by its own rules, but what it builds has to be a tree the index can read: a node
 * with entities below it says it is split, and holds none itself.
 */
class StackBuilderTreeTest {

    private static final byte LEVEL = 12;

    static Stream<Arguments> strategiesAndKinds() {
        return Stream.of(StackBasedTreeBuilder.BuildStrategy.values())
                     .flatMap(strategy -> Stream.of(Arguments.of(strategy, true), Arguments.of(strategy, false)));
    }

    @ParameterizedTest
    @MethodSource("strategiesAndKinds")
    void whatTheBuilderStoresIsFoundFromTheLevelAskedFor(StackBasedTreeBuilder.BuildStrategy strategy,
                                                          boolean octree) {
        AbstractSpatialIndex<?, LongEntityID, String> index = octree ? new Octree<>(new SequentialLongIDGenerator())
                                                                     : new Tetree<>(new SequentialLongIDGenerator());
        index.configureBulkOperations(new BulkOperationConfig().withStackBasedBuilder(true)
                                                               .withStackBuilderThreshold(1)
                                                               .withStackBuilderConfig(
                                                               StackBasedTreeBuilder.defaultConfig()
                                                                                    .withStrategy(strategy)));
        var random = new Random(5);
        // Some entities already there, so that the build also adds below and beside existing nodes
        var positions = new ArrayList<Point3f>();
        var ids = new ArrayList<LongEntityID>();
        for (int i = 0; i < 40; i++) {
            positions.add(point(random));
            ids.add(index.insert(positions.get(i), LEVEL, "before"));
        }

        var batch = new ArrayList<Point3f>();
        for (int i = 0; i < 2000; i++) {
            batch.add(point(random));
        }
        ids.addAll(index.insertBatch(batch, batch.stream().map(p -> "batch").toList(), LEVEL));
        positions.addAll(batch);

        var after = point(random);
        ids.add(index.insert(after, LEVEL, "after"));
        positions.add(after);

        assertEquals(positions.size(), ids.size());
        var lost = new ArrayList<LongEntityID>();
        for (int i = 0; i < ids.size(); i++) {
            if (!index.lookup(positions.get(i), LEVEL).contains(ids.get(i))) {
                lost.add(ids.get(i));
            }
        }
        assertEquals(List.of(), lost, "lookup does not find these");
        for (var node : index.nodes().toList()) {
            assertTrue(!index.hasChildren(cast(node.sfcIndex())), "a split node holds " + node.entityIds());
        }
    }

    private static Point3f point(Random random) {
        return new Point3f(random.nextFloat() * 1000, random.nextFloat() * 1000, random.nextFloat() * 1000);
    }

    @SuppressWarnings("unchecked")
    private static <T> T cast(Object value) {
        return (T) value;
    }
}
