/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.simulation.distributed.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.MutationLocks;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.von.Bubble;
import com.hellblazer.luciferase.simulation.von.Transport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.hellblazer.luciferase.simulation.distributed.migration.MigrationAwait.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * A migration between two real bubbles moves the entity's whole record, and so does its rollback
 * (Luciferase-jv5rh, Luciferase-zzhsv): velocity, type, sensing radius and the time the entity was added
 * come out of the destination as they went in.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class LocalBubbleReferenceMigrationTest {

    private static final String ENTITY = "predator-1";

    private TestClock             clock;
    private CrossProcessMigration migration;
    private Bubble                bubbleA;
    private Bubble                bubbleB;
    private LocalBubbleReference  a;
    private LocalBubbleReference  b;

    private final EnhancedBubble.EntityRecord original = new EnhancedBubble.EntityRecord(
    ENTITY, new Point3f(1.5f, 2.5f, 3.5f), "payload", 42L, new Vector3f(0.5f, -1f, 2f), EntityType.PREDATOR, 7.5f,
    new BehaviourMemory("prey-9", 12, 34, 5, 61, 1_234_567));

    @BeforeEach
    void setUp() {
        clock = new TestClock(1_000L);
        bubbleA = new Bubble(UUID.randomUUID(), (byte) 12, 10L, mock(Transport.class));
        bubbleB = new Bubble(UUID.randomUUID(), (byte) 12, 10L, mock(Transport.class));
        a = new LocalBubbleReference(bubbleA, clock);
        b = new LocalBubbleReference(bubbleB, clock);
        bubbleA.putRecord(original);
        migration = new CrossProcessMigration(new IdempotencyStore(), new MigrationMetrics(), MigrationConfig.defaults());
        migration.setClock(clock);
    }

    @AfterEach
    void tearDown() {
        migration.stop();
    }

    private static void assertSameRecord(EnhancedBubble.EntityRecord expected, EnhancedBubble.EntityRecord actual) {
        assertNotNull(actual);
        assertEquals(expected.id(), actual.id());
        assertEquals(expected.position(), actual.position());
        assertEquals(expected.content(), actual.content());
        assertEquals(expected.addedBucket(), actual.addedBucket(), "the time the entity was added");
        assertEquals(expected.velocity(), actual.velocity(), "velocity");
        assertEquals(expected.type(), actual.type(), "type");
        assertEquals(expected.sensingRadius(), actual.sensingRadius(), "sensing radius");
        assertEquals(expected.memory(), actual.memory(), "what its behaviour remembers");
    }

    /** The migration log keeps the memory, writes nothing for an entity without one, and reads an older entry. */
    @Test
    void theMigrationLogKeepsWhatAnEntityRemembers() throws Exception {
        var mapper = new ObjectMapper();
        var written = mapper.writeValueAsString(TransactionState.SerializedSnapshot.from(a.getEntitySnapshot(ENTITY)));
        var read = mapper.readValue(written, TransactionState.SerializedSnapshot.class).toEntitySnapshot();
        assertEquals(original.memory(), read.memory());

        var forgetful = new EntitySnapshot(ENTITY, new Point3d(1, 2, 3), "payload", UUID.randomUUID(), 1L, 1L, 1L);
        var without = mapper.writeValueAsString(TransactionState.SerializedSnapshot.from(forgetful));
        assertFalse(without.contains("mem"), "an entry for an entity that remembers nothing is as it was: " + without);
        assertEquals(BehaviourMemory.NONE,
                     mapper.readValue(without, TransactionState.SerializedSnapshot.class).toEntitySnapshot().memory());

        // An entry logged before there was energy: none counted, which is not the same as none left.
        var older = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(written);
        assertNotNull(older.remove("memEnergy"), "the entry had it: " + written);
        var was = mapper.treeToValue(older, TransactionState.SerializedSnapshot.class).toEntitySnapshot().memory();
        assertEquals(BehaviourMemory.UNSET_ENERGY, was.energy());
        assertEquals(original.memory().withEnergy(BehaviourMemory.UNSET_ENERGY), was, "and the rest as it was");
    }

    private static EnhancedBubble.EntityRecord record(Bubble bubble, String id) {
        return bubble.getAllEntityRecords().stream().filter(r -> r.id().equals(id)).findFirst().orElse(null);
    }

    @Test
    void migrationKeepsVelocityTypeSensingRadiusAndAddedBucket() throws Exception {
        var result = await(migration.migrate(ENTITY, a, b));

        assertTrue(result.success(), result.reason());
        assertNull(record(bubbleA, ENTITY), "the source no longer holds the entity");
        assertSameRecord(original, record(bubbleB, ENTITY));
    }

    @Test
    void rollbackKeepsTheWholeRecord() throws Exception {
        // The destination already holds the id, so it refuses the add (ownership is exclusive) and the
        // migration aborts: the entity goes back to the source as it left.
        var squatter = new EnhancedBubble.EntityRecord(ENTITY, new Point3f(9f, 9f, 9f), "other", 1L, new Vector3f(),
                                                       EntityType.PREY, 0f);
        bubbleB.putRecord(squatter);

        var result = await(migration.migrate(ENTITY, a, b));

        assertFalse(result.success());
        assertEquals("COMMIT_FAILED", result.reason());
        assertSameRecord(original, record(bubbleA, ENTITY));
        assertSameRecord(squatter, record(bubbleB, ENTITY));
        assertTrue(migration.getOrphanedEntities().isEmpty());
    }

    @Test
    void roundTripKeepsTheWholeRecord() throws Exception {
        assertTrue(await(migration.migrate(UUID.randomUUID(), ENTITY, a, b)).success());
        assertTrue(await(migration.migrate(UUID.randomUUID(), ENTITY, b, a)).success());

        assertSameRecord(original, record(bubbleA, ENTITY));
        assertNull(record(bubbleB, ENTITY));
    }

    @Test
    void snapshotOfAnEntityNotHeldIsNull() {
        assertNull(a.getEntitySnapshot("nobody"));
        assertFalse(a.removeEntity("nobody"));
    }

    @Test
    void addingASnapshotWithNoPositionIsRefused() {
        assertFalse(b.addEntity(new EntitySnapshot(ENTITY, null, null, UUID.randomUUID(), 0L, 0L, 0L)));
    }

    @Test
    void snapshotCarriesTheRecordsMotionState() {
        var snapshot = a.getEntitySnapshot(ENTITY);

        assertNotNull(snapshot);
        assertEquals(new Vector3f(0.5f, -1f, 2f), snapshot.velocity());
        assertEquals(EntityType.PREDATOR, snapshot.type());
        assertEquals(7.5f, snapshot.sensingRadius());
        assertEquals(42L, snapshot.addedBucket());
        assertEquals(1_000L, snapshot.timestamp());
    }

    /**
     * A grid move, a split or a merge of the entity takes the entity out of one bubble and puts it in the next
     * under both bubbles' mutation locks. A cross-process commit of the same entity takes the same locks, so it
     * waits for the move and then finds the entity gone: the two cannot both succeed, and exactly one bubble ends
     * up holding the entity.
     */
    @Test
    void aCrossProcessCommitWaitsForAGridMoveOfTheSameEntity() throws Exception {
        var bubbleC = new Bubble(UUID.randomUUID(), (byte) 12, 10L, mock(Transport.class));
        java.util.concurrent.CompletableFuture<MigrationResult> commit;
        try (var ignored = MutationLocks.lock(bubbleA, bubbleC)) {
            var taken = bubbleA.takeRecord(ENTITY);  // the grid move has the record in hand
            assertNotNull(taken);
            // another thread: the locks are reentrant, so the test thread would walk straight through them
            commit = java.util.concurrent.CompletableFuture.supplyAsync(() -> migration.migrate(ENTITY, a, b).join());

            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!bubbleA.getMutationLock().hasQueuedThreads() && !commit.isDone() && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertFalse(commit.isDone(), "the commit waits for the move; it did not run beside it");
            assertTrue(bubbleA.getMutationLock().hasQueuedThreads(), "the commit is queued on the source's lock");

            bubbleC.putRecord(taken);  // the move completes: the entity is in C
        }

        var result = await(commit);

        assertFalse(result.success(), "the entity is not where the commit expected it");
        assertEquals("PREPARE_FAILED", result.reason());
        assertNotNull(record(bubbleC, ENTITY), "the grid move stands");
        assertNull(record(bubbleA, ENTITY));
        assertNull(record(bubbleB, ENTITY), "the commit did not put a second copy in B");
    }
}
