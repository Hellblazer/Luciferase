// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityData;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A caller whose batch insert throws can hand the same batch in again: {@code insertBatchWithSpanning}, which names no
 * ids, has stored nothing, and {@code insertAll}, which keeps the ids the caller gave, completes what it stored
 * (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BatchInsertConvergenceTest {

    private static final byte LEVEL   = IndexKind.LEVEL;
    private static final int  ENTRIES = 24;

    /** How the deferral of subdivision is set around a batch. */
    enum Bulk { IMMEDIATE, DEFERRED, CALLERS }

    /** Every third box is wide enough to span several cells at {@link #LEVEL}, the others lie within one or two. */
    private static EntityBounds box(Point3f centre, int i) {
        var half = i % 3 == 0 ? 2_500f : 100f;
        return new EntityBounds(new Point3f(Math.max(0, centre.x - half), Math.max(0, centre.y - half),
                                            Math.max(0, centre.z - half)),
                                new Point3f(centre.x + half, centre.y + half, centre.z + half));
    }

    private static List<String> contents() {
        return IntStream.range(0, ENTRIES).mapToObj(i -> "content " + i).toList();
    }

    /** Half unbounded points and half boxes, under ids of the caller's. */
    private static List<EntityData<LongEntityID, String>> entries() {
        var positions = IndexKind.positions(0xa11, ENTRIES);
        return IntStream.range(0, ENTRIES)
                        .mapToObj(i -> new EntityData<>(new LongEntityID(500 + i), positions.get(i), LEVEL,
                                                        "content " + i,
                                                        i % 2 == 0 ? null : box(positions.get(i), i)))
                        .toList();
    }

    /** A prism does not override the spanning insert, so it stores a box in one node. */
    private static boolean spans(IndexKind kind) {
        return kind != IndexKind.PRISM;
    }

    private static AbstractSpatialIndex<?, LongEntityID, String> create(IndexKind kind) {
        var next = new AtomicLong();
        return kind.create(() -> new LongEntityID(next.incrementAndGet()), () -> {
        });
    }

    /**
     * Fail the {@code at}th change of the manager and every later one; answers the switch that stops the failing.
     */
    private static Runnable failFrom(AbstractSpatialIndex<?, LongEntityID, String> index, int at) {
        var armed = new boolean[] { true };
        var changes = new int[1];
        index.getEntityManager().addChangeListener(id -> {
            if (armed[0] && ++changes[0] >= at) {
                throw new IllegalStateException("forced");
            }
        });
        return () -> armed[0] = false;
    }

    /** Every early change, then every seventh: the failure falls in each part of a batch. */
    private static int after(int failAt) {
        return failAt + (failAt < 30 ? 1 : 7);
    }

    private static Stream<Arguments> kindsAndBulk() {
        return Stream.of(IndexKind.values())
                     .flatMap(kind -> Stream.of(Bulk.values()).map(bulk -> Arguments.of(kind, bulk)));
    }

    @ParameterizedTest
    @MethodSource("kindsAndBulk")
    void aSpanningBatchThatThrowsStoresNothing(IndexKind kind, Bulk bulk) {
        var boxes = IntStream.range(0, ENTRIES).mapToObj(i -> box(IndexKind.positions(0x5bb, ENTRIES).get(i), i))
                             .toList();
        var failures = 0;
        for (var failAt = 1; ; failAt = after(failAt)) {
            var index = create(kind);
            var manager = index.getEntityManager();
            var before = new LongEntityID(9_000);
            index.insert(before, new Point3f(10_000, 10_000, 10_000), LEVEL, "before");
            var config = new BulkOperationConfig().withDeferredSubdivision(bulk != Bulk.IMMEDIATE);
            index.configureBulkOperations(config);
            if (bulk == Bulk.CALLERS) {
                index.enableBulkLoading();
            }
            var disarm = failFrom(index, failAt);

            var threw = false;
            try {
                index.insertBatchWithSpanning(boxes, contents(), LEVEL);
            } catch (IllegalStateException e) {
                threw = true;
            }
            disarm.run();
            if (bulk == Bulk.CALLERS) {
                index.finalizeBulkLoading();
            }

            if (!threw) {
                assertEquals(spans(kind),
                             manager.getAllEntityIds().stream().anyMatch(id -> manager.getEntitySpanCount(id) > 1),
                             "a box spanned several nodes");
                break;
            }
            failures++;
            assertEquals(java.util.Set.of(before), java.util.Set.copyOf(manager.getAllEntityIds()), "at " + failAt);
            IndexKind.assertFiled(index);

            var ids = index.insertBatchWithSpanning(boxes, contents(), LEVEL);
            assertEquals(ENTRIES, ids.size());
            assertEquals(ENTRIES + 1, index.entityCount(), "at " + failAt);
            IndexKind.assertFiled(index);
            IndexKind.assertRemovable(index);
        }
        assertTrue(failures > ENTRIES, "the batch was failed all through, " + failures + " times");
    }

    @ParameterizedTest
    @MethodSource("kindsAndBulk")
    void insertAllConvergesWhenTheBatchIsHandedInAgain(IndexKind kind, Bulk bulk) {
        var entries = entries();
        var failures = 0;
        for (var failAt = 1; ; failAt = after(failAt)) {
            var index = create(kind);
            var manager = index.getEntityManager();
            // below the batch size, insertAll inserts one by one; at or above it, in bulk-loading mode
            var config = new BulkOperationConfig().withBatchSize(bulk == Bulk.IMMEDIATE ? 100 : 5)
                                                  .withDeferredSubdivision(bulk != Bulk.IMMEDIATE);
            index.configureBulkOperations(config);
            if (bulk == Bulk.CALLERS) {
                index.enableBulkLoading();
            }
            var disarm = failFrom(index, failAt);

            var threw = false;
            try {
                index.insertAll(entries);
            } catch (IllegalStateException e) {
                threw = true;
            }
            disarm.run();
            if (!threw) {
                break;
            }
            failures++;

            index.insertAll(entries);
            if (bulk == Bulk.CALLERS) {
                index.finalizeBulkLoading();
            }

            assertEquals(ENTRIES, index.entityCount(), "at " + failAt);
            for (var entry : entries) {
                assertEquals(entry.content(), manager.getEntityContent(entry.id()));
                assertEquals(entry.position(), manager.getEntityPosition(entry.id()));
                assertEquals(entry.bounds(), manager.getEntityBounds(entry.id()));
            }
            IndexKind.assertFiled(index);
            IndexKind.assertRemovable(index);
        }
        assertTrue(failures > ENTRIES, "the batch was failed all through, " + failures + " times");
    }

    /**
     * An insert under a held id files the entity in no node twice, so that one removal takes it out of all of them. It
     * stays in the nodes it was in: the index converter files one id at several levels that way.
     */
    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void anInsertUnderAHeldIdListsItOnceInANode(IndexKind kind) {
        var index = create(kind);
        var manager = index.getEntityManager();
        var id = new LongEntityID(7);
        var first = new Point3f(100_000, 100_000, 100_000);
        var second = new Point3f(300_000, 200_000, 100_000);
        index.insert(id, first, LEVEL, "first", box(first, 0));
        var nodes = manager.getEntityLocations(id);
        assertEquals(spans(kind), nodes.size() > 1, "a box that spans several nodes");

        index.insert(id, first, LEVEL, "first", box(first, 0));
        assertEquals(nodes, manager.getEntityLocations(id), "where it was");
        IndexKind.assertFiled(index);

        index.insert(id, second, LEVEL, "first", box(second, 0));
        assertEquals(second, manager.getEntityPosition(id));
        assertTrue(manager.getEntityLocations(id).containsAll(nodes), "the nodes it was in");
        IndexKind.assertFiled(index);
        IndexKind.assertRemovable(index);
    }
}
