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
package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import com.hellblazer.luciferase.simulation.topology.BubbleSplitter;
import com.hellblazer.luciferase.simulation.topology.OperationTracker;
import com.hellblazer.luciferase.simulation.topology.SplitPlane;
import com.hellblazer.luciferase.simulation.topology.SplitProposal;
import com.hellblazer.luciferase.simulation.topology.TopologyMetrics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.Comparator;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A migration that routed into a bubble before a split removed it, and is queued on the mutation
 * locks while the split runs, must not add the entity to the removed bubble (Luciferase-uxgbi).
 * <p>
 * {@link TetrahedralMigration#checkMigrations} resolves the destination before it takes the
 * locks. The interleaving is forced without sleeps: a router subclass pauses the migration thread
 * after it has routed to the source cell; the test thread then takes the mutation lock of the
 * migration's source bubble (the first of its two locks, because that bubble has the smaller id),
 * lets the migration continue until it is queued on that lock, runs the split to completion, and
 * releases the lock. The migration then holds both locks with a destination that is no longer in
 * the grid.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class TetrahedralMigrationSplitRaceTest {

    private static final TestClock   CLOCK = new TestClock(1_000L);
    private static final WorldBounds WORLD = new WorldBounds(0.0f, 100.0f);

    private TetreeBubbleGrid grid;
    private EntityAccountant accountant;

    @BeforeEach
    void setUp() {
        grid       = new TetreeBubbleGrid((byte) 21);
        grid.createBubbles(8, WORLD, 10L);
        accountant = new EntityAccountant();
    }

    @Test
    void migrationQueuedBehindSplit_declinesInsteadOfAddingToTheRemovedBubble() throws Exception {
        // The split source has the largest id of the bubbles whose cell centroid is inside the world, so
        // the migration's own source bubble (any other one) sorts first in the lock order.
        var source = grid.getAllBubbles().stream()
                         .filter(b -> inWorld(centroid(cell(b))))
                         .max(Comparator.comparing(EnhancedBubble::id))
                         .orElseThrow();
        var sourceCell = cell(source);
        var target     = centroid(sourceCell);

        // The migrant starts in the bubble farthest from the source cell, which sorts before it.
        var origin = grid.getAllBubbles().stream()
                         .filter(b -> b.id().compareTo(source.id()) < 0)
                         .max(Comparator.comparingDouble(b -> distance2(centroid(cell(b)), target)))
                         .orElseThrow();
        assertFalse(cell(origin).contains12DOP(target.x, target.y, target.z), "the migrant must be outside its bubble");

        var migrant = UUID.randomUUID();
        origin.addEntity(migrant.toString(), target, null);
        accountant.register(origin.id(), migrant);
        for (var child : sourceCell.geometricSubdivide()) {
            var id = UUID.randomUUID();
            source.addEntity(id.toString(), centroid(child), null);
            accountant.register(source.id(), id);
        }
        int storeTotalBefore = storeTotal();

        // Route, then pause until the test thread holds the origin's lock.
        var routed = new CountDownLatch(1);
        var go     = new CountDownLatch(1);
        var tetree = grid.getSpatialIndex();
        var router = new TetrahedralMigrationRouter(tetree, grid) {
            @Override
            public MigrationDecision routeMigration(TetrahedralContainmentChecker.MigrationRecord migration) {
                var decision = super.routeMigration(migration);
                routed.countDown();
                try {
                    assertTrue(go.await(10, TimeUnit.SECONDS), "test thread must release the router");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return decision;
            }
        };
        var migration = new TetrahedralMigration(grid, new TetrahedralContainmentChecker(tetree, grid), router);
        var migrator  = new Thread(() -> migration.checkMigrations(1L), "migrator");
        migrator.start();
        assertTrue(routed.await(10, TimeUnit.SECONDS), "migration must reach the router");

        var originLock = origin.getMutationLock();
        originLock.lock();
        try {
            go.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!originLock.hasQueuedThread(migrator)) {
                assertTrue(migrator.isAlive() && System.nanoTime() < deadline,
                           "migration must queue on the origin's lock");
                LockSupport.parkNanos(100_000L);
            }

            var result = new BubbleSplitter(grid, accountant, OperationTracker.NOOP, new TopologyMetrics()).execute(
                new SplitProposal(UUID.randomUUID(), source.id(), new SplitPlane(new Point3f(1f, 0f, 0f), 0f),
                                  DigestAlgorithm.DEFAULT.getOrigin(), CLOCK.currentTimeMillis()));
            assertTrue(result.success(), "split must succeed: " + result.message());
            assertNull(grid.getBubbleById(source.id()), "source must be removed");
        } finally {
            originLock.unlock();
        }
        migrator.join(TimeUnit.SECONDS.toMillis(10));
        assertFalse(migrator.isAlive(), "migration must finish once the lock is free");

        // The migration declined: one failure, no success, and the entity is still where it was. The
        // removed source's store did not receive it.
        assertEquals(0L, migration.getMetrics().getTotalMigrations(), "no migration may succeed");
        assertEquals(1L, migration.getMetrics().getFailureCount(), "the stale migration must fail cleanly");
        assertTrue(origin.getEntities().contains(migrant.toString()), "the entity must stay in its origin");
        assertFalse(source.getEntities().contains(migrant.toString()), "the removed source must not receive it");
        assertEquals(storeTotalBefore, storeTotal(), "store-side total must be conserved");
    }

    private int storeTotal() {
        return grid.getAllBubbles().stream().mapToInt(EnhancedBubble::entityCount).sum();
    }

    private Tet cell(EnhancedBubble bubble) {
        return Tet.tetrahedron(grid.getKeyForBubble(bubble.id()));
    }

    private static Point3f centroid(Tet tet) {
        var v = tet.coordinates();
        return new Point3f((v[0].x + v[1].x + v[2].x + v[3].x) / 4f, (v[0].y + v[1].y + v[2].y + v[3].y) / 4f,
                           (v[0].z + v[1].z + v[2].z + v[3].z) / 4f);
    }

    private static boolean inWorld(Point3f p) {
        return p.x > 1f && p.y > 1f && p.z > 1f && p.x < 99f && p.y < 99f && p.z < 99f;
    }

    private static double distance2(Point3f a, Point3f b) {
        double dx = a.x - b.x, dy = a.y - b.y, dz = a.z - b.z;
        return dx * dx + dy * dy + dz * dz;
    }
}
