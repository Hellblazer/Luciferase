/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 * <p>
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 * <p>
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU Affero General Public License for more
 * details.
 * <p>
 * You should have received a copy of the GNU Affero General Public License along with this program.  If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityData;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.internal.StandingBatch;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Batches and single writes against the write gate: a tree that has left its forest refuses them, a refused one stores
 * nothing, and a batch stored before its tree left stands (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class BatchGateRefusalTest {

    private static final byte LEVEL = IndexKind.LEVEL;
    private static final int  BATCH = 8;

    enum Batch { PLAIN, SPANNING, LOADER }

    /** An octree that does what it is told before its next ghost update for a batch, of either kind. */
    private static final class Hooked extends Octree<LongEntityID, String> {
        private Runnable beforeGhostUpdate;

        private Hooked() {
            super(new SequentialLongIDGenerator());
        }

        @Override
        protected void triggerGhostUpdateAfterAdaptation() {
            triggerGhostUpdateAfterBulkInsert();
        }

        @Override
        protected void triggerGhostUpdateAfterBulkInsert() {
            var hook = beforeGhostUpdate;
            beforeGhostUpdate = null;
            if (hook != null) {
                hook.run();
            }
        }

        private void store(Batch batch) {
            var positions = positions();
            var contents = positions.stream().map(p -> "c").toList();
            switch (batch) {
                case PLAIN -> insertBatch(positions, contents, LEVEL);
                case SPANNING -> insertBatchWithSpanning(positions.stream().map(p -> new EntityBounds(p, 5f)).toList(),
                                                         contents, LEVEL);
                case LOADER -> insertAllOrNothing(IntStream.range(0, BATCH)
                                                           .mapToObj(i -> new EntityData<>(new LongEntityID(1_000 + i),
                                                                                           positions.get(i), LEVEL,
                                                                                           "c"))
                                                           .toList());
            }
        }
    }

    private static List<Point3f> positions() {
        return IntStream.range(0, BATCH).mapToObj(i -> new Point3f(100 + 3_000 * i, 100, 100)).toList();
    }

    private static Forest<MortonKey, LongEntityID, String> forestOf(Hooked index) {
        var forest = new Forest<MortonKey, LongEntityID, String>();
        forest.addTree(index);
        return forest;
    }

    private static void leave(Forest<MortonKey, LongEntityID, String> forest) {
        assertTrue(forest.removeTree(forest.getAllTrees().getFirst().getTreeId()));
    }

    /**
     * The tree leaves its forest after the batch is stored and before its ghost update, which the index then refuses.
     * The batch can no more be taken back than written: it stands, and the call says so by returning.
     */
    @ParameterizedTest
    @EnumSource(Batch.class)
    void aBatchStoredBeforeItsTreeLeftStands(Batch batch) {
        var index = new Hooked();
        var forest = forestOf(index);
        index.beforeGhostUpdate = () -> {
            leave(forest);
            index.insert(new Point3f(9, 9, 9), LEVEL, "refused"); // as the ghost layer's own write lock is
        };

        assertDoesNotThrow(() -> index.store(batch));

        assertEquals(BATCH, index.entityCount());
    }

    /** A ghost update that fails while the index takes writes still takes the batch out. */
    @ParameterizedTest
    @EnumSource(Batch.class)
    void aBatchWhoseGhostUpdateFailsStoresNothing(Batch batch) {
        var index = new Hooked();
        forestOf(index);
        index.beforeGhostUpdate = () -> {
            throw new IllegalStateException("forced");
        };

        var thrown = assertThrows(IllegalStateException.class, () -> index.store(batch));

        assertEquals("forced", thrown.getMessage());
        assertEquals(0, index.entityCount());
    }

    @ParameterizedTest
    @EnumSource(Batch.class)
    void aBatchIntoARemovedTreeStoresNothing(Batch batch) {
        var index = new Hooked();
        var forest = forestOf(index);
        var held = index.insert(new Point3f(9, 9, 9), LEVEL, "held");
        leave(forest);

        assertThrows(IllegalStateException.class, () -> index.store(batch));
        assertThrows(IllegalStateException.class, () -> index.insert(held, new Point3f(5_000, 9, 9), LEVEL, "held"));
        assertThrows(IllegalStateException.class, () -> index.removeEntity(held));

        assertEquals(1, index.entityCount());
        assertEquals(new Point3f(9, 9, 9), index.getEntityPosition(held));
    }

    /** A region the gate refuses is reported as not inserted, and nothing of it is stored. */
    @Test
    void aParallelBatchIntoARemovedTreeStoresNothing() throws InterruptedException {
        var index = new Hooked();
        var forest = forestOf(index);
        index.configureParallelOperations(
        ParallelBulkOperations.defaultConfig().withThreadCount(2).withTaskThreshold(2).withBatchSize(3));
        leave(forest);

        var result = index.insertBatchParallel(positions(), positions().stream().map(p -> "c").toList(), LEVEL);

        assertEquals(IntStream.range(0, BATCH).boxed().toList(), result.getFailedInputs().stream().sorted().toList());
        assertEquals(0, index.entityCount());
    }

    /** A listener of a live index that writes a removed tree fails the batch that told it, which stores nothing. */
    @ParameterizedTest
    @EnumSource(Batch.class)
    void aBatchFailedByARefusalInAListenerStoresNothing(Batch batch) {
        var gone = new Hooked();
        var forest = forestOf(gone);
        leave(forest);
        var index = new Hooked();
        index.getEntityManager().addChangeListener(id -> gone.insert(new Point3f(9, 9, 9), LEVEL, "refused"));

        assertThrows(IllegalStateException.class, () -> index.store(batch));

        assertEquals(0, index.entityCount());
        IndexKind.assertFiled(index); // no node holds an entity of the batch
    }

    @ParameterizedTest
    @EnumSource(Batch.class)
    void aBatchWhoseGhostUpdateFailsWithAnErrorStoresNothing(Batch batch) {
        var index = new Hooked();
        forestOf(index);
        index.beforeGhostUpdate = () -> {
            throw new AssertionError("forced");
        };

        var thrown = assertThrows(AssertionError.class, () -> index.store(batch));

        assertEquals("forced", thrown.getMessage());
        assertEquals(0, index.entityCount());
        IndexKind.assertFiled(index);
    }

    /**
     * A ghost update that fails for a reason of its own, as the tree leaves its forest: the batch cannot be taken out,
     * and the failure is the caller's to hear, with what stands. So is the refusal of another index.
     */
    @ParameterizedTest
    @EnumSource(Batch.class)
    void aGhostFailureThatIsNotTheRefusalIsThrownThoughTheBatchStands(Batch batch) {
        var gone = new Hooked();
        leave(forestOf(gone));
        for (Runnable failure : List.<Runnable>of(() -> {
            throw new IllegalStateException("unrelated");
        }, () -> gone.insert(new Point3f(9, 9, 9), LEVEL, "refused"))) {
            var index = new Hooked();
            var forest = forestOf(index);
            index.beforeGhostUpdate = () -> {
                leave(forest);
                failure.run();
            };

            var thrown = assertThrows(IllegalStateException.class, () -> index.store(batch));

            var standing = StandingBatch.of(thrown, index.lock);
            assertNotNull(standing, thrown.toString());
            assertEquals(BATCH, standing.ids().size());
            assertEquals(BATCH, standing.stored());
            assertEquals(BATCH, index.entityCount());
        }
    }

    /** A batch that stands is not reported as failed inputs, which a caller inserts again. */
    @Test
    void aParallelBatchThatStandsAfterAnErrorReportsItsEntitiesAsInserted() throws InterruptedException {
        var index = new Hooked();
        var forest = forestOf(index);
        index.beforeGhostUpdate = () -> {
            leave(forest);
            throw new AssertionError("forced");
        };

        var result = index.insertBatchParallel(positions(), positions().stream().map(p -> "c").toList(), LEVEL);

        assertEquals(List.of(), result.getFailedInputs());
        assertEquals(index.getEntityManager().getAllEntityIds(), Set.copyOf(result.getInsertedIds()));
        assertEquals(BATCH, result.getInsertedIds().size());
        assertEquals(1, result.getErrors().size(), "the failure is still reported");
    }

    /** A stack-built batch that does not track ids has none to give, and says how many it stored all the same. */
    @Test
    void aStandingStackBuiltBatchThatTracksNoIdsSaysHowManyItStored() {
        var index = new Hooked();
        var forest = forestOf(index);
        var bulk = BulkOperationConfig.highPerformance().withStackBasedBuilder(true).withStackBuilderThreshold(1);
        bulk.getStackBuilderConfig().withTrackInsertedIds(false);
        index.configureBulkOperations(bulk);
        index.beforeGhostUpdate = () -> {
            leave(forest);
            throw new AssertionError("forced");
        };

        var thrown = assertThrows(AssertionError.class, () -> index.store(Batch.PLAIN));

        var standing = StandingBatch.of(thrown, index.lock);
        assertEquals(List.of(), standing.ids());
        assertEquals(BATCH, standing.stored());
        assertTrue(standing.getMessage().contains(BATCH + " entities are stored"), standing.getMessage());
        assertEquals(BATCH, index.entityCount());
    }

    /**
     * What a listener's batch into another index left standing there is not this index's: its own batch is taken out, and
     * all of its inputs are reported as failed.
     */
    @Test
    void aBatchStandingInAnotherIndexIsNotReportedAsThisOnes() throws InterruptedException {
        var other = new Hooked();
        var forest = forestOf(other);
        other.beforeGhostUpdate = () -> {
            leave(forest);
            throw new AssertionError("forced");
        };
        var index = new Hooked();
        var told = new AtomicBoolean();
        index.getEntityManager().addChangeListener(id -> {
            if (told.compareAndSet(false, true)) {
                other.store(Batch.PLAIN);
            }
        });

        var result = index.insertBatchParallel(positions(), positions().stream().map(p -> "c").toList(), LEVEL);

        assertEquals(BATCH, other.entityCount(), "the other index's batch stands");
        assertEquals(0, index.entityCount());
        assertEquals(IntStream.range(0, BATCH).boxed().toList(), result.getFailedInputs().stream().sorted().toList());
        assertEquals(Collections.nCopies(BATCH, null), result.getInsertedIds());
    }
}
