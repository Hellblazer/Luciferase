// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.lucien.pyramid.PyramidKey;
import com.hellblazer.luciferase.lucien.prism.PrismKey;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.entity.EntityIDGenerator;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;

import javax.vecmath.Point3f;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The five spatial indexes, for tests of what all of them do, with what those tests check of one.
 *
 * @author hal.hildebrand
 */
enum IndexKind {
    OCTREE, SFC, TETREE, PYRAMID, PRISM;

    static final byte LEVEL = 10;

    /**
     * An index that stores a large bounded entity in every node it overlaps, and splits a node of more than three
     * entities (a prism keeps its own threshold).
     */
    AbstractSpatialIndex<?, LongEntityID, String> create(EntityIDGenerator<LongEntityID> ids, Runnable ghostUpdate) {
        return create(ids, ghostUpdate, () -> {
        });
    }

    /**
     * {@link #create(EntityIDGenerator, Runnable)}, running {@code onSplitCheck} whenever the index asks whether a node
     * is split, as every insert does once it has written the entity: a place for a test to fail a write from inside.
     */
    AbstractSpatialIndex<?, LongEntityID, String> create(EntityIDGenerator<LongEntityID> ids, Runnable ghostUpdate,
                                                         Runnable onSplitCheck) {
        return switch (this) {
            case OCTREE -> new Octree<LongEntityID, String>(ids, 3, (byte) 21, EntitySpanningPolicy.withSpanning()) {
                @Override
                protected void triggerGhostUpdateAfterBulkInsert() {
                    ghostUpdate.run();
                }

                @Override
                protected void triggerGhostUpdateAfterAdaptation() {
                    ghostUpdate.run();
                    super.triggerGhostUpdateAfterAdaptation();
                }

                @Override
                public boolean hasChildren(MortonKey key) {
                    onSplitCheck.run();
                    return super.hasChildren(key);
                }
            };
            case SFC -> new SFCArrayIndex<LongEntityID, String>(ids, 3, (byte) 21, EntitySpanningPolicy.withSpanning()) {
                @Override
                protected void triggerGhostUpdateAfterBulkInsert() {
                    ghostUpdate.run();
                }

                @Override
                protected void triggerGhostUpdateAfterAdaptation() {
                    ghostUpdate.run();
                    super.triggerGhostUpdateAfterAdaptation();
                }

                @Override
                public boolean hasChildren(MortonKey key) {
                    onSplitCheck.run();
                    return super.hasChildren(key);
                }
            };
            case TETREE -> new Tetree<LongEntityID, String>(ids, 3, (byte) 21, EntitySpanningPolicy.withSpanning()) {
                @Override
                protected void triggerGhostUpdateAfterBulkInsert() {
                    ghostUpdate.run();
                }

                @Override
                protected void triggerGhostUpdateAfterAdaptation() {
                    ghostUpdate.run();
                    super.triggerGhostUpdateAfterAdaptation();
                }

                @Override
                public boolean hasChildren(TetreeKey<? extends TetreeKey<?>> key) {
                    onSplitCheck.run();
                    return super.hasChildren(key);
                }
            };
            case PYRAMID -> new PyramidIndex<LongEntityID, String>(ids, 3, LEVEL, EntitySpanningPolicy.withSpanning()) {
                @Override
                protected void triggerGhostUpdateAfterBulkInsert() {
                    ghostUpdate.run();
                }

                @Override
                protected void triggerGhostUpdateAfterAdaptation() {
                    ghostUpdate.run();
                    super.triggerGhostUpdateAfterAdaptation();
                }

                @Override
                public boolean hasChildren(PyramidKey key) {
                    onSplitCheck.run();
                    return super.hasChildren(key);
                }
            };
            case PRISM -> new Prism<LongEntityID, String>(ids, 1_000_000f, 21) {
                @Override
                protected void triggerGhostUpdateAfterBulkInsert() {
                    ghostUpdate.run();
                }

                @Override
                protected void triggerGhostUpdateAfterAdaptation() {
                    ghostUpdate.run();
                    super.triggerGhostUpdateAfterAdaptation();
                }

                @Override
                public boolean hasChildren(PrismKey key) {
                    onSplitCheck.run();
                    return super.hasChildren(key);
                }
            };
        };
    }

    /**
     * Seeded positions inside every kind's domain (a prism's is triangular in x and y): every other one in a small
     * region, so that its nodes split, the rest spread out.
     */
    static List<Point3f> positions(long seed, int count) {
        var random = new Random(seed);
        return IntStream.range(0, count).mapToObj(i -> {
            var origin = i % 2 == 0 ? 0 : 200_000;
            var width = i % 2 == 0 ? 450_000 : 3_000;
            return new Point3f(origin + random.nextInt(width), origin + random.nextInt(width),
                               origin + random.nextInt(width));
        }).toList();
    }

    /**
     * Every entity of the index is in the nodes it records as its locations, at least one, each node lists it once, and
     * no node holds any other. The nodes' own lists are read: {@code nodes()} gives sets, which hide a second listing.
     */
    static <Key extends com.hellblazer.luciferase.lucien.SpatialKey<Key>> void assertFiled(
    AbstractSpatialIndex<Key, LongEntityID, String> index) {
        var manager = index.getEntityManager();
        Map<LongEntityID, Set<Key>> held = new HashMap<>();
        index.getSpatialIndex()
             .forEach((key, node) -> node.getEntityIds()
                                         .forEach(id -> assertTrue(held.computeIfAbsent(id, k -> new HashSet<>())
                                                                       .add(key), id + " listed twice in " + key)));
        assertEquals(new HashSet<>(manager.getAllEntityIds()), held.keySet(), "the entities the nodes hold");
        held.forEach((id, keys) -> assertEquals(manager.getEntityLocations(id), keys, "the nodes of " + id));
    }

    /** Removing every entity leaves no node holding any: no node listed one of them more than once, or unrecorded. */
    static void assertRemovable(AbstractSpatialIndex<?, LongEntityID, String> index) {
        List.copyOf(index.getEntityManager().getAllEntityIds()).forEach(index::removeEntity);
        assertEquals(0, index.getSpatialIndex().values().stream().mapToInt(node -> node.getEntityIds().size()).sum(),
                     "no node holds a removed entity");
    }
}
