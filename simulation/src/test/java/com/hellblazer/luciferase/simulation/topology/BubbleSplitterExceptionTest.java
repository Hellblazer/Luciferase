/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU Affero General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.simulation.topology;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/**
 * Luciferase-vm9ja: an exception inside {@link BubbleSplitter#execute} (the drain, or the adding of the children)
 * leaves nothing behind: the children are out of the grid, every record is back in the source, the accountant agrees
 * with the stores, and the exception reaches the caller. A child that a writer added an entity to directly is drained
 * into the source before it is removed, on every failure path.
 * <p>
 * Each exception is injected through a seam: an accountant that throws at its n-th move, a spy source whose
 * {@code takeRecord} throws once, a grid whose {@code addBubble} throws at the n-th child. Nothing is timed.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class BubbleSplitterExceptionTest {

    private static final int ENTITIES = 24;

    private ThrowingGrid         grid;
    private ScriptedAccountant   accountant;
    private TopologyMetrics      metrics;
    private BubbleSplitter       splitter;
    private EnhancedBubble       source;
    private Tet                  sourceCell;
    private int                  baseBubbles;
    private final Random         rnd = new Random(0x5E1ECL);

    @BeforeEach
    void setUp() {
        grid = new ThrowingGrid((byte) 21);
        grid.createOneCubeBubbles(512f, 10L);
        accountant = new ScriptedAccountant();
        metrics = new TopologyMetrics();
        splitter = new BubbleSplitter(grid, accountant, OperationTracker.NOOP, metrics);
        baseBubbles = grid.getBubbleCount();
        var first = grid.getBubblesWithKeys().entrySet().iterator().next();
        source = first.getValue();
        sourceCell = Tet.tetrahedron(first.getKey());
        populate(source, ENTITIES);
    }

    @AfterEach
    void tearDown() {
        for (var bubble : new ArrayList<>(grid.getAllBubbles())) {
            bubble.close();
        }
    }

    /** The accountant throws at the n-th move: the record is in a child and still in the source. */
    @Test
    void exceptionAtAMove_putsEveryRecordBackAndRemovesTheChildren() {
        var before = snapshot();
        accountant.throwAtMove(ENTITIES / 2);

        var thrown = assertThrows(IllegalStateException.class, () -> splitter.execute(splitProposal()));

        assertEquals("injected", thrown.getMessage());
        assertBack(before);
        assertEquals(1L, metrics.getSplitMetrics().failuresByReason().get("EXCEPTION"));
    }

    /** The first move throws: nothing had moved yet. */
    @Test
    void exceptionAtTheFirstMove_leavesTheGridAsItWas() {
        var before = snapshot();
        accountant.throwAtMove(1);

        assertThrows(IllegalStateException.class, () -> splitter.execute(splitProposal()));

        assertBack(before);
    }

    /**
     * The accountant has moved the entity to the child, and taking the record from the source throws: the record is
     * in both stores and the accountant names the child. The move is finished and then undone with the others.
     */
    @Test
    void exceptionAfterTheAccountantMoved_leavesTheRecordInOneStoreOnly() {
        var key = grid.getKeyForBubble(source.id());
        grid.removeBubble(source.id());
        var spySource = spy(source);
        grid.addBubble(spySource, key);
        source = spySource;
        var before = snapshot();
        // takeRecord is called by the split once per moved record: the 5th throws, once.
        doCallRealMethod().doCallRealMethod().doCallRealMethod().doCallRealMethod()
            .doThrow(new IllegalStateException("injected")).doCallRealMethod().when(spySource).takeRecord(argThat(id -> true));

        assertThrows(IllegalStateException.class, () -> splitter.execute(splitProposal()));

        assertBack(before);
    }

    /** An unlocked writer adds an entity to a child during the split, and a later move fails: the entity is not stranded. */
    @Test
    void entityAddedToAChildDuringTheSplit_isDrainedIntoTheSourceWhenTheSplitFails() {
        var arrival = new UUID(rnd.nextLong(), rnd.nextLong());
        var arrivalRecord = new AtomicRecord();
        accountant.onMove((n, id) -> {
            if (n == 3) {
                for (var bubble : grid.getAllBubbles()) {
                    if (bubble != source && !before.stores().containsKey(bubble.id())) {
                        arrivalRecord.record = new EnhancedBubble.EntityRecord(arrival.toString(), interiorPoint(sourceCell),
                                                                              "arrival", 1L);
                        bubble.putRecord(arrivalRecord.record);
                        accountant.register(bubble.id(), arrival);
                        return;
                    }
                }
                fail("no child in the grid");
            }
        });
        before = snapshot();
        accountant.refuseMove(ENTITIES / 2);

        var result = splitter.execute(splitProposal());

        assertFalse(result.success(), result.message());
        assertTrue(result.stateRestored());
        assertEquals(baseBubbles, grid.getBubbleCount(), "every child is out of the grid");
        assertNotNull(arrivalRecord.record, "the arrival was planted");
        assertEquals(ENTITIES + 1, source.entityCount(), "the arrival is in the source with the others");
        assertEquals(arrivalRecord.record, DuplicateCopies.recordOf(source, arrival.toString()), "whole");
        assertEquals(source.id(), accountant.getLocationOfEntity(arrival));
        assertEquals(ENTITIES + 1, accountant.entitiesInBubble(source.id()).size());
        assertTrue(accountant.validate().success());
    }

    /** The same drain on the exception path: the arrival reaches the source and the exception propagates. */
    @Test
    void entityAddedToAChildDuringTheSplit_isDrainedIntoTheSourceWhenTheSplitThrows() {
        var arrival = new UUID(rnd.nextLong(), rnd.nextLong());
        accountant.onMove((n, id) -> {
            if (n == 3) {
                for (var bubble : grid.getAllBubbles()) {
                    if (bubble != source && !before.stores().containsKey(bubble.id())) {
                        bubble.putRecord(new EnhancedBubble.EntityRecord(arrival.toString(), interiorPoint(sourceCell),
                                                                         "arrival", 1L));
                        accountant.register(bubble.id(), arrival);
                        return;
                    }
                }
                fail("no child in the grid");
            }
        });
        before = snapshot();
        accountant.throwAtMove(ENTITIES / 2);

        assertThrows(IllegalStateException.class, () -> splitter.execute(splitProposal()));

        assertEquals(baseBubbles, grid.getBubbleCount(), "every child is out of the grid");
        assertEquals(ENTITIES + 1, source.entityCount());
        assertEquals(source.id(), accountant.getLocationOfEntity(arrival));
        assertTrue(accountant.validate().success());
    }

    /** A child the accountant will not release stays in the grid, so the entity it holds is still reachable. */
    @Test
    void childThatCannotBeDrained_staysInTheGrid() {
        var arrival = new UUID(rnd.nextLong(), rnd.nextLong());
        var holder = new java.util.concurrent.atomic.AtomicReference<EnhancedBubble>();
        accountant.onMove((n, id) -> {
            if (n == 3) {
                for (var bubble : grid.getAllBubbles()) {
                    if (bubble != source && !before.stores().containsKey(bubble.id())) {
                        bubble.putRecord(new EnhancedBubble.EntityRecord(arrival.toString(), interiorPoint(sourceCell),
                                                                         "arrival", 1L));
                        accountant.register(bubble.id(), arrival);
                        holder.set(bubble);
                        accountant.refuseAllMovesOf(arrival);
                        return;
                    }
                }
            }
        });
        before = snapshot();
        accountant.refuseMove(ENTITIES / 2);

        var result = splitter.execute(splitProposal());

        assertFalse(result.success(), result.message());
        assertEquals(baseBubbles + 1, grid.getBubbleCount(), "only the child that holds the arrival is left");
        assertSame(holder.get(), grid.getBubbleById(holder.get().id()));
        assertEquals(1, holder.get().entityCount());
        assertEquals(ENTITIES, source.entityCount(), "the split's own records are back");
        assertTrue(accountant.validate().success());
    }

    /** The grid refuses the fourth child: the three already added are removed and the exception reaches the caller. */
    @Test
    void exceptionWhileAddingTheChildren_removesTheOnesAdded() {
        var before = snapshot();
        grid.throwAtAdd(4);

        var thrown = assertThrows(IllegalStateException.class, () -> splitter.execute(splitProposal()));

        assertEquals("injected add", thrown.getMessage());
        assertBack(before);
    }

    /** Through the executor the exception becomes a failed result: the caller's tick is not unwound. */
    @Test
    void executor_reportsAnExceptionAsAFailedSplit() {
        var executor = new TopologyExecutor(grid, accountant, metrics);
        var before = snapshot();
        accountant.throwAtMove(ENTITIES / 2);

        var result = executor.execute(splitProposal());

        assertFalse(result.success());
        assertTrue(result.message().contains("injected"), result.message());
        assertEquals(ENTITIES, result.entitiesBefore());
        assertEquals(ENTITIES, result.entitiesAfter());
        assertBack(before);
    }

    // ---- helpers ----

    private Snapshot before;

    private void assertBack(Snapshot expected) {
        assertEquals(baseBubbles, grid.getBubbleCount(), "no child is left in the grid");
        assertSame(source, grid.getBubbleById(source.id()), "the source is in the grid");
        assertEquals(expected.stores(), snapshot().stores(), "every record is where it was, whole");
        assertEquals(expected.accounted(), snapshot().accounted(), "the accountant holds what it held");
        assertTrue(accountant.validate().success());
        assertEquals(1, snapshot().holders(accountant.entitiesInBubble(source.id()).iterator().next().toString()));
    }

    private void populate(EnhancedBubble bubble, int count) {
        var cell = Tet.tetrahedron(grid.getKeyForBubble(bubble.id()));
        for (int i = 0; i < count; i++) {
            var uuid = new UUID(rnd.nextLong(), rnd.nextLong());
            bubble.putRecord(new EnhancedBubble.EntityRecord(uuid.toString(), interiorPoint(cell), "e" + i, 3L));
            accountant.register(bubble.id(), uuid);
        }
    }

    private Point3f interiorPoint(Tet cell) {
        var v = cell.coordinates();
        var w = new double[4];
        double sum = 0;
        for (int k = 0; k < 4; k++) {
            w[k] = 0.05 + rnd.nextDouble();
            sum += w[k];
        }
        double x = 0, y = 0, z = 0;
        for (int k = 0; k < 4; k++) {
            x += w[k] / sum * v[k].x;
            y += w[k] / sum * v[k].y;
            z += w[k] / sum * v[k].z;
        }
        return new Point3f((float) x, (float) y, (float) z);
    }

    private SplitProposal splitProposal() {
        return new SplitProposal(UUID.randomUUID(), source.id(), new SplitPlane(new Point3f(1f, 0f, 0f), 0f),
                                 DigestAlgorithm.DEFAULT.getOrigin(), 1_000L);
    }

    private Snapshot snapshot() {
        var stores = new HashMap<UUID, Map<String, EnhancedBubble.EntityRecord>>();
        for (var bubble : grid.getAllBubbles()) {
            var records = new HashMap<String, EnhancedBubble.EntityRecord>();
            for (var r : bubble.getAllEntityRecords()) {
                records.put(r.id(), r);
            }
            stores.put(bubble.id(), records);
        }
        var accounted = new HashMap<UUID, Set<UUID>>();
        for (var bubbleId : accountant.getDistribution().keySet()) {
            accounted.put(bubbleId, new HashSet<>(accountant.entitiesInBubble(bubbleId)));
        }
        return new Snapshot(stores, accounted);
    }

    private record Snapshot(Map<UUID, Map<String, EnhancedBubble.EntityRecord>> stores, Map<UUID, Set<UUID>> accounted) {
        int holders(String id) {
            return (int) stores.values().stream().filter(m -> m.containsKey(id)).count();
        }
    }

    private static final class AtomicRecord {
        EnhancedBubble.EntityRecord record;
    }

    /** An accountant that runs a hook before each move, and throws at, or refuses, the n-th. */
    private static final class ScriptedAccountant extends EntityAccountant {
        private int throwAt = -1;
        private int refuseAt = -1;
        private int moves;
        private UUID refuseAll;
        private BiConsumer<Integer, UUID> onMove = (n, id) -> { };

        void onMove(BiConsumer<Integer, UUID> hook) {
            onMove = hook;
        }

        void throwAtMove(int n) {
            throwAt = n;
        }

        void refuseMove(int n) {
            refuseAt = n;
        }

        void refuseAllMovesOf(UUID id) {
            refuseAll = id;
        }

        @Override
        public boolean moveBetweenBubbles(UUID entityId, UUID fromBubble, UUID toBubble) {
            moves++;
            onMove.accept(moves, entityId);
            if (moves == throwAt) {
                throw new IllegalStateException("injected");
            }
            if (moves == refuseAt || entityId.equals(refuseAll)) {
                return false;
            }
            return super.moveBetweenBubbles(entityId, fromBubble, toBubble);
        }
    }

    /** A grid whose n-th addBubble, counted from {@link #throwAtAdd}, throws. */
    private static final class ThrowingGrid extends TetreeBubbleGrid {
        private int throwAt = -1;
        private int adds;

        ThrowingGrid(byte maxLevel) {
            super(maxLevel);
        }

        void throwAtAdd(int n) {
            throwAt = n;
            adds = 0;
        }

        @Override
        public void addBubble(EnhancedBubble bubble, TetreeKey<?> key) {
            if (throwAt > 0 && ++adds == throwAt) {
                throw new IllegalStateException("injected add");
            }
            super.addBubble(bubble, key);
        }
    }
}
