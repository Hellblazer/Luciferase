// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A batch that a change listener inserts from inside a parallel insert's region is not that region: neither fails the
 * other (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class NestedBulkInsertTest {

    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void aBatchInsertedByAListenerDoesNotFailTheRegion(IndexKind kind) throws InterruptedException {
        var index = kind.create(new SequentialLongIDGenerator(), () -> {
        });
        index.configureParallelOperations(ParallelBulkOperations.defaultConfig()
                                                                .withThreadCount(4)
                                                                .withTaskThreshold(2)
                                                                .withBatchSize(8));
        var once = new AtomicBoolean();
        index.getEntityManager().addChangeListener(id -> {
            if (once.compareAndSet(false, true)) {
                index.insertBatch(List.of(new Point3f(500_000, 100_000, 100_000)), List.of("nested"), IndexKind.LEVEL);
            }
        });

        var result = index.insertBatchParallel(IndexKind.positions(5, 40), Collections.nCopies(40, "x"),
                                               IndexKind.LEVEL);

        assertEquals(List.of(), result.getFailedInputs(), () -> result.getErrors().toString());
        assertEquals(41, index.entityCount());
        IndexKind.assertFiled(index);
    }
}
