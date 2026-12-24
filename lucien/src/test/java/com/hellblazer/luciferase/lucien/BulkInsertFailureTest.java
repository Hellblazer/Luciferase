// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityIDGenerator;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A batch insert that throws leaves bulk-loading mode as it found it (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class BulkInsertFailureTest {

    private static final byte LEVEL = 10;

    private final AtomicBoolean fail = new AtomicBoolean();
    private final AtomicLong    next = new AtomicLong();

    private Octree<LongEntityID, String> index() {
        EntityIDGenerator<LongEntityID> generator = () -> {
            if (fail.get()) {
                throw new IllegalStateException("forced");
            }
            return new LongEntityID(next.incrementAndGet());
        };
        var index = new Octree<LongEntityID, String>(generator, 2, (byte) 21);
        // the batches under test turn bulk loading on only when subdivision is deferred
        index.configureBulkOperations(new BulkOperationConfig().withDeferredSubdivision(true));
        return index;
    }

    private static List<Point3f> positions() {
        var positions = new ArrayList<Point3f>();
        for (int i = 0; i < 6; i++) {
            positions.add(new Point3f(10 + 300 * i, 10, 10));
        }
        return positions;
    }

    /** Inserts into one cell, over its threshold, one by one: the cell splits unless subdivision is still deferred. */
    private void assertSubdivisionIsNotDeferred(Octree<LongEntityID, String> index) {
        fail.set(false);
        for (var position : positions()) {
            index.insert(position, LEVEL, "after");
        }
        assertFalse(index.bulkLoadingMode, "bulk-loading mode");
        assertTrue(index.nodes().count() > 1, "the cell over its threshold was subdivided");
    }

    @Test
    void anInsertBatchThatThrowsEndsBulkLoading() {
        var index = index();
        fail.set(true);

        assertThrows(IllegalStateException.class,
                     () -> index.insertBatch(positions(), Collections.nCopies(6, "batch"), LEVEL));

        assertSubdivisionIsNotDeferred(index);
    }

    @Test
    void anInsertBatchWithSpanningThatThrowsEndsBulkLoading() {
        var index = index();
        var bounds = positions().stream()
                                .map(p -> new EntityBounds(p, new Point3f(p.x + 1, p.y + 1, p.z + 1)))
                                .toList();
        fail.set(true);

        assertThrows(IllegalStateException.class,
                     () -> index.insertBatchWithSpanning(bounds, Collections.nCopies(6, "batch"), LEVEL));

        assertSubdivisionIsNotDeferred(index);
    }

    /** The fourth entity's ID fails: the three stored before it go too, as for {@code insertBatch}. */
    @Test
    void anInsertBatchWithSpanningThatThrowsStoresNothing() {
        for (var deferred : List.of(true, false)) {
            var ids = new AtomicLong();
            EntityIDGenerator<LongEntityID> generator = () -> {
                if (ids.get() == 3) {
                    throw new IllegalStateException("forced");
                }
                return new LongEntityID(ids.incrementAndGet());
            };
            var index = new Octree<LongEntityID, String>(generator, 2, (byte) 21);
            index.configureBulkOperations(new BulkOperationConfig().withDeferredSubdivision(deferred));
            var bounds = positions().stream()
                                    .map(p -> new EntityBounds(p, new Point3f(p.x + 1, p.y + 1, p.z + 1)))
                                    .toList();

            assertThrows(IllegalStateException.class,
                         () -> index.insertBatchWithSpanning(bounds, Collections.nCopies(6, "batch"), LEVEL));

            assertEquals(0, index.entityCount(), "deferred " + deferred);
            assertTrue(index.nodes().allMatch(node -> node.entityIds().isEmpty()), "no id left in a node");
        }
    }

    /** A caller that was already bulk loading stays in that mode: the batch did not turn it on. */
    @Test
    void aFailedBatchLeavesTheCallersBulkLoadingOn() {
        var index = index();
        index.enableBulkLoading();
        fail.set(true);

        assertThrows(IllegalStateException.class,
                     () -> index.insertBatch(positions(), Collections.nCopies(6, "batch"), LEVEL));

        assertTrue(index.bulkLoadingMode, "the caller's bulk loading");
    }
}
