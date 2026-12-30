// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The record of which entities have been given bounds ({@code EntityManager.entitiesGivenBounds}) keeps no id of an
 * entity that is gone, however it went: cell descents look at these for boxes that reach into a cell.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class GivenBoundsRemovalTest {

    enum Removal {
        REMOVE, REMOVE_THROUGH_MANAGER, REMOVE_BATCH, CLEAR, CLEAR_MANAGER, FAILED_BATCH
    }

    static Stream<Arguments> kindsAndRemovals() {
        return Stream.of(IndexKind.values())
                     .flatMap(kind -> Stream.of(Removal.values()).map(removal -> Arguments.of(kind, removal)));
    }

    @ParameterizedTest
    @MethodSource("kindsAndRemovals")
    void noBoundsRecordOutlivesItsEntity(IndexKind kind, Removal removal) {
        var index = kind.create(new SequentialLongIDGenerator(), () -> {
        });
        var manager = index.getEntityManager();
        var boxes = IndexKind.positions(4, 3)
                             .stream()
                             .map(p -> new EntityBounds(new Point3f(p.x, p.y, p.z),
                                                        new Point3f(p.x + 2, p.y + 2, p.z + 2)))
                             .toList();
        var contents = List.of("a", "b", "c");

        if (removal == Removal.FAILED_BATCH) {
            var recorded = new ArrayList<Integer>();
            manager.addChangeListener(id -> {
                if (recorded.isEmpty()) {
                    recorded.add(manager.entitiesGivenBounds().size());
                    throw new IllegalStateException("forced");
                }
            });
            assertThrows(IllegalStateException.class,
                         () -> index.insertBatchWithSpanning(boxes, contents, IndexKind.LEVEL));
            assertEquals(List.of(1), recorded, "the batch failed with a bounds record made");
        } else {
            var ids = index.insertBatchWithSpanning(boxes, contents, IndexKind.LEVEL);
            assertEquals(Set.copyOf(ids), manager.entitiesGivenBounds());
            switch (removal) {
                case REMOVE -> ids.forEach(index::removeEntity);
                case REMOVE_THROUGH_MANAGER -> ids.forEach(manager::removeEntity);
                case REMOVE_BATCH -> index.removeBatchParallel(new ArrayList<LongEntityID>(ids)).join();
                case CLEAR -> index.clear();
                case CLEAR_MANAGER -> manager.clear();
                case FAILED_BATCH -> throw new AssertionError(removal);
            }
        }

        assertEquals(Set.of(), manager.entitiesGivenBounds());
    }
}
