// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityData;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A node lists an entity once, and the entity records the nodes that list it, however it was inserted and whatever split
 * since, so that removing it leaves no node listing it (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class NodeListingTest {

    private static final byte LEVEL = IndexKind.LEVEL;

    private final SequentialLongIDGenerator ids = new SequentialLongIDGenerator();

    private Octree<LongEntityID, String> octree() {
        return new Octree<>(ids, 3, (byte) 21, EntitySpanningPolicy.withSpanning());
    }

    private static <K extends SpatialKey<K>> void removeAndCheck(AbstractSpatialIndex<K, LongEntityID, String> index,
                                                                 LongEntityID id) {
        IndexKind.assertFiled(index);
        index.removeEntity(id);
        index.getSpatialIndex()
             .forEach((key, node) -> assertFalse(node.getEntityIds().contains(id), id + " still listed in " + key));
        IndexKind.assertFiled(index);
    }

    /** A spanning entity whose nodes split under points inserted around it. */
    @Test
    void aSpanningEntityWhoseNodesSplitIsRemovedFromAll() {
        var index = octree();
        var spanning = new LongEntityID(1000);
        var centre = new Point3f(10_000, 10_000, 10_000);
        index.insert(spanning, centre, LEVEL, "s", new EntityBounds(centre, 2500f));
        var random = new Random(3);
        for (var i = 0; i < 40; i++) {
            index.insert(new Point3f(8000 + random.nextInt(4000), 8000 + random.nextInt(4000),
                                     8000 + random.nextInt(4000)), LEVEL, "p");
        }
        removeAndCheck(index, spanning);
    }

    /** A held id inserted again where it is, into a node the insert then splits. */
    @Test
    void aHeldIdInsertedAgainIntoANodeThatSplitsIsRemovedFromAll() {
        var index = octree();
        var first = index.insert(new Point3f(10, 10, 10), LEVEL, "a");
        var second = index.insert(new Point3f(1500, 10, 10), LEVEL, "b");
        var third = index.insert(new Point3f(10, 1500, 10), LEVEL, "c");
        index.insert(third, new Point3f(10, 1500, 10), LEVEL, "c");
        removeAndCheck(index, third);
        removeAndCheck(index, second);
        removeAndCheck(index, first);
    }

    @Test
    void aHeldIdInsertedAgainIntoATetreeNodeThatSplitsIsRemovedFromAll() {
        var index = new Tetree<LongEntityID, String>(ids, 3, (byte) 21, EntitySpanningPolicy.withSpanning());
        var points = List.of(new Point3f(1819, 1507, 1647), new Point3f(1235, 326, 881), new Point3f(1674, 48, 1334));
        var held = points.stream().map(p -> index.insert(p, LEVEL, "e")).toList();
        index.insert(held.get(2), points.get(2), LEVEL, "e");
        removeAndCheck(index, held.get(2));
    }

    static Stream<Arguments> kindsAndSeeds() {
        return Stream.of(IndexKind.values())
                     .flatMap(kind -> LongStream.rangeClosed(1, 3).mapToObj(seed -> Arguments.of(kind, seed)));
    }

    /** A random run of inserts, inserts under held ids (bounded and not), moves and removals. */
    @ParameterizedTest
    @MethodSource("kindsAndSeeds")
    void everyNodeListsWhatItsEntitiesRecord(IndexKind kind, long seed) {
        fuzz(kind.create(ids, () -> {
        }), seed);
    }

    private <K extends SpatialKey<K>> void fuzz(AbstractSpatialIndex<K, LongEntityID, String> index, long seed) {
        var random = new Random(seed);
        var live = new ArrayList<LongEntityID>();
        var pool = IndexKind.positions(seed, 60);
        for (var step = 0; step < 400; step++) {
            var op = random.nextInt(10);
            var position = pool.get(random.nextInt(pool.size()));
            var level = (byte) (8 + random.nextInt(3));
            if (op < 2 || live.isEmpty()) {
                live.add(index.insert(position, level, "s"));
            } else if (op < 6) {
                var id = live.get(random.nextInt(live.size()));
                var at = random.nextBoolean() ? index.getEntityPosition(id) : position;
                if (random.nextInt(3) == 0) {
                    var half = Math.min(3000, Math.min(at.x, Math.min(at.y, at.z)));
                    index.insert(id, at, level, "n", new EntityBounds(at, half));
                } else {
                    index.insert(id, at, level, "n");
                }
            } else if (op < 8) {
                index.updateEntity(live.get(random.nextInt(live.size())), position, level);
            } else {
                index.removeEntity(live.remove(random.nextInt(live.size())));
            }
            IndexKind.assertFiled(index);
        }
        IndexKind.assertRemovable(index);
    }

    /** An insertAll that a listener fails part way, given the same list again. */
    @ParameterizedTest
    @MethodSource("kindsAndSeeds")
    void anInsertAllGivenAgainAfterAFailureListsEachEntityOnce(IndexKind kind, long seed) {
        var index = kind.create(ids, () -> {
        });
        var positions = IndexKind.positions(seed, 40);
        var entities = new ArrayList<EntityData<LongEntityID, String>>();
        for (var i = 0; i < positions.size(); i++) {
            entities.add(new EntityData<>(new LongEntityID(10_000 + i), positions.get(i), LEVEL, "c"));
        }
        var armed = new AtomicBoolean(true);
        index.getEntityManager().addChangeListener(id -> {
            if (id.getValue() == 10_030 && armed.getAndSet(false)) {
                throw new IllegalStateException("once");
            }
        });
        assertThrows(IllegalStateException.class, () -> index.insertAll(entities));
        index.insertAll(entities);
        IndexKind.assertFiled(index);
        IndexKind.assertRemovable(index);
    }
}
