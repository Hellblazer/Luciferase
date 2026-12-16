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

import com.hellblazer.luciferase.simulation.distributed.integration.TestClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3d;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Idempotency-key lifetime (Luciferase-2yer2): the (entity, source, dest) key must block a duplicate of an
 * in-flight migration but must not outlive a successful one, or a legitimate later migration between the
 * same pair is rejected until the token expires.
 *
 * @author hal.hildebrand
 */
class CrossProcessMigrationIdempotencyTest {

    private static final String ENTITY = "idem-entity";

    private TestClock             clock;
    private MigrationMetrics      metrics;
    private CrossProcessMigration migration;
    private ClockedBubble         a;
    private ClockedBubble         b;
    private IdempotencyStore      dedup;
    private CrossProcessMigration peer;

    @BeforeEach
    void setUp() {
        clock = new TestClock(1_000L);
        metrics = new MigrationMetrics();
        dedup = new IdempotencyStore();
        migration = new CrossProcessMigration(dedup, metrics, MigrationConfig.defaults());
        migration.setClock(clock);
        a = new ClockedBubble(clock);
        b = new ClockedBubble(clock);
        a.put(ENTITY);
    }

    @AfterEach
    void tearDown() {
        migration.stop();
        if (peer != null) {
            peer.stop();
        }
    }

    /** A->B, B->A, A->B: the third hop repeats the first hop's key and must not be rejected. */
    @Test
    void sequentialMigrationsBetweenTheSamePairSucceed() throws Exception {
        var first = migration.migrate(ENTITY, a, b).get(5, TimeUnit.SECONDS);
        assertTrue(first.success(), "A->B: " + first.reason());
        assertTrue(b.holds(ENTITY) && !a.holds(ENTITY));

        var back = migration.migrate(ENTITY, b, a).get(5, TimeUnit.SECONDS);
        assertTrue(back.success(), "B->A: " + back.reason());
        assertTrue(a.holds(ENTITY) && !b.holds(ENTITY));

        var again = migration.migrate(ENTITY, a, b).get(5, TimeUnit.SECONDS);
        assertTrue(again.success(), "second A->B must not be rejected by the first A->B's key: " + again.reason());
        assertTrue(b.holds(ENTITY) && !a.holds(ENTITY), "entity must end at B only");
        assertEquals(3, metrics.getSuccessfulMigrations());
    }

    /**
     * Duplicates submitted while the first migration is in flight are rejected, every one of them. The
     * first migration is held in flight by issuing the duplicates from inside the destination's add.
     * The duplicates go through a second coordinator that shares the idempotency store: it has its own
     * controller thread (so the blocking get cannot deadlock the first one's) and its own lock map, so
     * only the idempotency key stands in the way. Within one coordinator a duplicate cannot interleave
     * with the migration at all, because PREPARE and COMMIT run inside a single controller event.
     */
    @Test
    void duplicatesOfAnInFlightMigrationAreAllRejected() throws Exception {
        peer = new CrossProcessMigration(dedup, new MigrationMetrics(), MigrationConfig.defaults());
        peer.setClock(clock);
        var duplicateReasons = new ArrayList<String>();
        b.onAdd = () -> {
            for (int i = 0; i < 2; i++) {
                try {
                    var dup = peer.migrate(ENTITY, a, b).get(5, TimeUnit.SECONDS);
                    duplicateReasons.add(dup.success() ? "SUCCESS" : dup.reason());
                } catch (Exception e) {
                    duplicateReasons.add(e.toString());
                }
            }
        };

        var result = migration.migrate(ENTITY, a, b).get(5, TimeUnit.SECONDS);

        assertTrue(result.success(), "the original migration must still succeed: " + result.reason());
        assertEquals(List.of("ALREADY_APPLIED", "ALREADY_APPLIED"), duplicateReasons,
                     "each duplicate of the in-flight migration must be rejected, "
                     + "and rejecting one must not release the original's key");
        assertTrue(b.holds(ENTITY) && !a.holds(ENTITY));
    }

    /** A bubble that is not an EntityStoreOperations: the production stub branches (removed = added = true). */
    private static final class PlainBubble implements BubbleReference {
        private final UUID id = UUID.randomUUID();

        @Override public boolean isLocal() { return false; }
        @Override public LocalBubbleReference asLocal() { return null; }
        @Override public RemoteBubbleProxy asRemote() { throw new IllegalStateException("Not remote"); }
        @Override public UUID getBubbleId() { return id; }
        @Override public Point3d getPosition() { return new Point3d(); }
        @Override public Set<UUID> getNeighbors() { return new HashSet<>(); }
    }

    /**
     * Pins today's behavior through the production stub branches: with no EntityStoreOperations nothing
     * reports whether the entity is at the source, so PREPARE assumes removal succeeded. With the key
     * released on success, a repeat of a completed migration is not stopped by anything and re-executes.
     * Whether a request id should make the repeat a no-op is a protocol decision for the owner.
     */
    @Test
    void repeatOfCompletedMigrationReExecutesWhenSourceIsNotAnEntityStore() throws Exception {
        var plainSource = new PlainBubble();
        var plainDest = new PlainBubble();

        var first = migration.migrate(ENTITY, plainSource, plainDest).get(5, TimeUnit.SECONDS);
        var repeat = migration.migrate(ENTITY, plainSource, plainDest).get(5, TimeUnit.SECONDS);

        assertTrue(first.success());
        assertTrue(repeat.success(), "the repeat re-executes: nothing rejects it, got " + repeat.reason());
        assertEquals(2, metrics.getSuccessfulMigrations());
        assertEquals(0, metrics.getDuplicatesRejected());
    }
}
