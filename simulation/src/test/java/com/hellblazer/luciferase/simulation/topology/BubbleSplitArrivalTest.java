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
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.MutationLocks;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Arrivals into the source bubble while a split is running (Luciferase-uxgbi).
 * <p>
 * {@link BubbleSplitConcurrencyTest} covers entities that leave the source during a split. These
 * tests cover the opposite direction: an entity migrating INTO the source after the splitter took
 * its snapshot, or after it finished moving the snapshot's entities but before it removed the
 * source from the grid. Either way the entity must end under a live bubble, never under the
 * removed source.
 * <p>
 * The interleavings are forced without sleeps or thread timing: an {@link EntityAccountant}
 * subclass runs a one-shot action at a fixed point inside {@link BubbleSplitter#execute} (the
 * count the splitter takes of the source, and the first accountant move), and an
 * {@link OperationTracker} runs the arrival from another thread at the instant the splitter
 * announces the source removal.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class BubbleSplitArrivalTest {

    private static final TestClock   CLOCK = new TestClock(1_000L);
    private static final WorldBounds WORLD = new WorldBounds(0.0f, 100.0f);

    private TetreeBubbleGrid grid;
    private HookedAccountant accountant;
    private TopologyMetrics  metrics;
    private Tet              sourceCell;
    private EnhancedBubble   source;
    private EnhancedBubble   peer;
    private final Random     rnd = new Random(0x75A9L);

    @BeforeEach
    void setUp() {
        grid       = new TetreeBubbleGrid((byte) 21);
        grid.createBubbles(1, WORLD, 10L);
        accountant = new HookedAccountant();
        metrics    = new TopologyMetrics();

        float cc = WORLD.center();
        sourceCell = grid.getSpatialIndex().locateTetrahedron(new Point3f(cc, cc, cc), grid.getBaseLevel());
        assertNotNull(sourceCell);
        source = grid.getBubble(sourceCell.tmIndex());
        assertNotNull(source, "the world-centre cell must be a registered bubble");

        // A peer bubble outside the grid: the origin of arrivals, tracked only by the accountant.
        peer = new EnhancedBubble(UUID.randomUUID(), grid.getBaseLevel(), 10L);
    }

    @AfterEach
    void tearDown() {
        peer.close();
    }

    /** An entity arrives after the splitter's entity count and before its snapshot. */
    @Test
    void arrivalBeforeSnapshot_isRedistributedToAChild() {
        populate(source, 40);
        var arrival = addToPeer();
        accountant.beforeFirstCountOfSource(source.id(), () -> arrive(arrival));

        var result = split();

        assertTrue(result.success(), "split must succeed: " + result.message());
        assertLiveOwner(arrival);
        assertInvariants(46);
    }

    /** An entity arrives while the splitter is redistributing: after its first accountant move. */
    @Test
    void arrivalDuringRedistribution_isRedistributedToAChild() {
        populate(source, 40);
        var arrival = addToPeer();
        accountant.afterFirstMove(() -> arrive(arrival));

        var result = split();

        assertTrue(result.success(), "split must succeed: " + result.message());
        assertLiveOwner(arrival);
        assertInvariants(46);
    }

    /**
     * An arriver that follows the mutation-lock protocol and starts after the splitter moved
     * everything but before the source leaves the grid. The splitter must keep the source lock
     * until the source is gone, so the arriver cannot land in it; the arriver revalidates once it
     * has the locks and leaves the entity in the peer when the source is no longer live.
     */
    @Test
    void arrivalBetweenLastMoveAndRemoval_cannotLandInRemovedSource() throws Exception {
        populate(source, 40);
        var arrival = addToPeer();
        var arriver = new Thread(() -> {
            try (var ignored = MutationLocks.lock(peer, source)) {
                if (grid.getBubbleById(source.id()) == null) {
                    return; // source was removed while we waited: the entity stays in the peer
                }
                arriveLocked(arrival);
            }
        }, "arriver");

        var tracker = new OperationTracker() {
            @Override
            public void recordBubbleAdded(UUID bubbleId) { }

            @Override
            public void recordBubbleRemoved(UUID bubbleId, EnhancedBubble snapshot, TetreeKey<?> key) {
                if (!bubbleId.equals(source.id())) {
                    return;
                }
                arriver.start();
                // Wait until the arriver is either done (the splitter did not hold the source lock)
                // or queued behind the splitter on it. One of the two always becomes true.
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (arriver.isAlive() && !source.getMutationLock().hasQueuedThread(arriver)) {
                    assertTrue(System.nanoTime() < deadline, "arriver neither finished nor queued on the source lock");
                    LockSupport.parkNanos(100_000L);
                }
            }
        };

        var result = new BubbleSplitter(grid, accountant, tracker, metrics).execute(proposal());
        arriver.join(TimeUnit.SECONDS.toMillis(10));

        assertFalse(arriver.isAlive(), "arriver must finish once the splitter releases the locks");
        assertTrue(result.success(), "split must succeed: " + result.message());
        assertNull(grid.getBubbleById(source.id()), "source must be removed");
        assertInvariants(46);
    }

    /**
     * An arrival that is registered with the accountant but has not reached the source's store yet
     * when the splitter checks that the source is empty. The splitter cannot redistribute what it
     * cannot see, and must not remove a source the accountant still lists entities under: it fails
     * and rolls back, leaving the source and its entities in place.
     */
    @Test
    void halfAppliedArrival_failsAndRollsBackInsteadOfStrandingTheEntity() {
        populate(source, 40);
        var stray = UUID.randomUUID();
        accountant.afterFirstMove(() -> accountant.register(source.id(), stray));
        int bubblesBefore = grid.getBubbleCount();

        var result = split();

        assertFalse(result.success(), "split must fail when the source cannot be drained: " + result.message());
        assertEquals(1L, metrics.getSplitMetrics().failedSplits());
        assertNotNull(grid.getBubbleById(source.id()), "source must stay in the grid");
        assertEquals(bubblesBefore, grid.getBubbleCount(), "the failed split leaves no child bubbles");
        assertEquals(40, source.entityCount(), "every entity is back in the source store");
        assertEquals(41, accountant.entitiesInBubble(source.id()).size(), "40 entities and the stray");
        assertTrue(accountant.entitiesInBubble(source.id()).contains(stray));
        assertEveryAccountedEntityUnderLiveBubble();
        assertTrue(accountant.validate().success());
    }

    // -----------------------------------------------------------------------------------------------

    private BubbleSplitter.SplitExecutionResult split() {
        return new BubbleSplitter(grid, accountant, OperationTracker.NOOP, metrics).execute(proposal());
    }

    private SplitProposal proposal() {
        return new SplitProposal(UUID.randomUUID(), source.id(), new SplitPlane(new Point3f(1f, 0f, 0f), 0f),
                                 DigestAlgorithm.DEFAULT.getOrigin(), CLOCK.currentTimeMillis());
    }

    /** Seeded random point strictly inside the source cell. */
    private Point3f interiorPoint() {
        var v = sourceCell.coordinates();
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

    private void populate(EnhancedBubble bubble, int count) {
        for (int i = 0; i < count; i++) {
            var id = UUID.randomUUID();
            bubble.addEntity(id.toString(), interiorPoint(), null);
            accountant.register(bubble.id(), id);
        }
        // The peer holds 5 more, and each test adds one arrival: the world total is count + 6.
        for (int i = 0; i < 5; i++) {
            var id = UUID.randomUUID();
            peer.addEntity(id.toString(), interiorPoint(), null);
            accountant.register(peer.id(), id);
        }
    }

    /** One more entity in the peer, destined to migrate into the source. */
    private UUID addToPeer() {
        var id = UUID.randomUUID();
        peer.addEntity(id.toString(), interiorPoint(), null);
        accountant.register(peer.id(), id);
        return id;
    }

    /** The peer-to-source migration, under both mutation locks. */
    private void arrive(UUID id) {
        try (var ignored = MutationLocks.lock(peer, source)) {
            arriveLocked(id);
        }
    }

    private void arriveLocked(UUID id) {
        var record = peer.getAllEntityRecords().stream()
                         .filter(r -> r.id().equals(id.toString())).findFirst().orElseThrow();
        source.addEntity(record.id(), record.position(), record.content());
        assertTrue(accountant.moveBetweenBubbles(id, peer.id(), source.id()));
        peer.removeEntity(record.id());
    }

    private void assertLiveOwner(UUID entityId) {
        var owner = accountant.getLocationOfEntity(entityId);
        assertNotNull(owner, "entity " + entityId + " must still be accounted for");
        assertNotEquals(source.id(), owner, "entity must not stay under the split source");
        var bubble = grid.getBubbleById(owner);
        assertNotNull(bubble, "entity's bubble must be live in the grid");
        assertTrue(bubble.getEntities().contains(entityId.toString()), "the live bubble must hold the entity");
    }

    /** Conservation, a live owner for every accounted entity, and accountant and stores agreeing. */
    private void assertInvariants(int expectedTotal) {
        assertNull(grid.getBubbleById(source.id()), "source must be gone after a successful split");
        assertEveryAccountedEntityUnderLiveBubble();

        int accounted = accountant.getDistribution().values().stream().mapToInt(Integer::intValue).sum();
        assertEquals(expectedTotal, accounted, "accountant total must be conserved");

        int storeSide = peer.entityCount();
        for (var bubble : grid.getAllBubbles()) {
            var accountedHere = accountant.entitiesInBubble(bubble.id());
            var held = new HashSet<UUID>();
            bubble.getEntities().forEach(e -> held.add(UUID.fromString(e)));
            assertEquals(accountedHere, held, "accountant and store must agree for bubble " + bubble.id());
            storeSide += bubble.entityCount();
        }
        assertEquals(expectedTotal, storeSide, "store-side total must be conserved");
        assertTrue(accountant.validate().success(), "accountant must validate");
    }

    private void assertEveryAccountedEntityUnderLiveBubble() {
        for (var entry : accountant.getDistribution().entrySet()) {
            if (entry.getValue() == 0) {
                continue;
            }
            var id = entry.getKey();
            assertTrue(id.equals(peer.id()) || grid.getBubbleById(id) != null,
                       "bubble " + id + " holds " + entry.getValue() + " accounted entities but is not live");
        }
    }

    /** An accountant that runs one-shot actions at fixed points of a split. */
    private static final class HookedAccountant extends EntityAccountant {
        private final AtomicReference<Runnable> beforeCount = new AtomicReference<>();
        private final AtomicReference<Runnable> afterMove   = new AtomicReference<>();
        private volatile UUID                   countedBubble;

        void beforeFirstCountOfSource(UUID sourceId, Runnable action) {
            countedBubble = sourceId;
            beforeCount.set(action);
        }

        void afterFirstMove(Runnable action) {
            afterMove.set(action);
        }

        @Override
        public Set<UUID> entitiesInBubble(UUID bubbleId) {
            if (bubbleId.equals(countedBubble)) {
                runOnce(beforeCount);
            }
            return super.entitiesInBubble(bubbleId);
        }

        @Override
        public boolean moveBetweenBubbles(UUID entityId, UUID fromBubble, UUID toBubble) {
            boolean moved = super.moveBetweenBubbles(entityId, fromBubble, toBubble);
            if (moved) {
                runOnce(afterMove);
            }
            return moved;
        }

        private static void runOnce(AtomicReference<Runnable> slot) {
            var action = slot.getAndSet(null);
            if (action != null) {
                action.run();
            }
        }
    }
}
