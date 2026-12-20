/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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

package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link EntityPhysicsManager#updateBubbleEntities} takes the bubble's mutation lock, as the splitter, merger and
 * migration do (Luciferase-pwhyp).
 * <p>
 * Before, the update read the bubble's records, then removed and re-added each entity with no lock. A split that ran
 * between the read and the write took the entity into a child, and the update then added it back into the source: a
 * duplicate, or an entry stranded once the source left the grid. The first test replays that interleaving
 * deterministically: a behaviour hook, which runs inside the update after the records were read, starts the splitter
 * on another thread and waits until the splitter has either finished or is queued on the bubble's lock. Which of the
 * two happens is decided by the code under test, not by timing: if the update does not hold the lock the splitter
 * finishes, if it does the splitter queues.
 */
@Timeout(60)
class EntityPhysicsManagerLockingTest {

    private static final long DEADLINE_NANOS = 30_000_000_000L;

    /** Behaviour with a fixed velocity and a hook that runs, once, the first time a velocity is computed. */
    private static final class HookedBehavior implements EntityBehavior {
        private final Vector3f velocity;
        private final Consumer<String> onFirstCompute;
        private boolean fired;

        HookedBehavior(Vector3f velocity, Consumer<String> onFirstCompute) {
            this.velocity = velocity;
            this.onFirstCompute = onFirstCompute;
        }

        @Override
        public Vector3f computeVelocity(String entityId, Point3f position, Vector3f current, EnhancedBubble bubble,
                                        float deltaTime) {
            if (!fired) {
                fired = true;
                onFirstCompute.accept(entityId);
            }
            return new Vector3f(velocity);
        }

        @Override
        public float getAoiRadius() {
            return 10f;
        }

        @Override
        public float getMaxSpeed() {
            return 100f;
        }
    }

    private static EnhancedBubble newBubble() {
        return new EnhancedBubble(UUID.randomUUID(), (byte) 10, 10);
    }

    @Test
    void aSplitCannotInterleaveWithTheUpdate() throws Exception {
        try (var source = newBubble(); var child = newBubble()) {
            source.addEntity("a", new Point3f(10f, 10f, 10f), "content-a");
            source.addEntity("b", new Point3f(20f, 20f, 20f), "content-b");

            // The splitter: holds both locks the way BubbleSplitter does, takes every record out of the source and
            // puts it into the child.
            var splitter = new Thread(() -> {
                try (var ignored = MutationLocks.lock(source, child)) {
                    for (var id : source.getEntities()) {
                        child.putRecord(source.takeRecord(id));
                    }
                }
            }, "splitter");

            var splitterQueued = new boolean[1];
            var behavior = new HookedBehavior(new Vector3f(1f, 0f, 0f), firstEntity -> {
                splitter.start();
                var deadline = System.nanoTime() + DEADLINE_NANOS;
                while (splitter.isAlive() && !source.getMutationLock().hasQueuedThread(splitter)) {
                    assertTrue(System.nanoTime() < deadline, "the splitter neither finished nor queued on the lock");
                    Thread.onSpinWait();
                }
                splitterQueued[0] = source.getMutationLock().hasQueuedThread(splitter);
            });
            var physics = new EntityPhysicsManager(behavior, new WorldBounds(0f, 200f));
            physics.setVelocity("a", new Vector3f());
            physics.setVelocity("b", new Vector3f());

            physics.updateBubbleEntities(source, 1f);
            splitter.join(30_000);
            assertFalse(splitter.isAlive());

            assertTrue(splitterQueued[0],
                       "the update must hold the bubble's mutation lock, so that a splitter queues behind it");
            assertEquals(0, source.entityCount(), "the update must not put an entity back into the split source");
            assertTrue(source.getEntities().isEmpty());
            assertEquals(2, child.entityCount(), "each entity is in exactly one bubble");
            // The update ran before the split took the entities, so the child holds the moved positions
            for (var record : child.getAllEntityRecords()) {
                var start = record.id().equals("a") ? 10f : 20f;
                assertEquals(start + 1f, record.position().x, 1e-4f, "entity " + record.id() + " moved by v*dt");
            }
        }
    }

    @Test
    void anUpdateKeepsWhatTheEntityCarries() {
        try (var bubble = newBubble()) {
            bubble.putRecord(new EnhancedBubble.EntityRecord("p", new Point3f(10f, 10f, 10f), "content", 7L,
                                                             new Vector3f(), EntityType.PREY, 4.5f));
            var physics = new EntityPhysicsManager(new HookedBehavior(new Vector3f(2f, 0f, 0f), id -> { }),
                                                   new WorldBounds(0f, 200f));
            physics.setVelocity("p", new Vector3f());

            physics.updateBubbleEntities(bubble, 1f);

            var record = bubble.getAllEntityRecords().get(0);
            assertEquals(12f, record.position().x, 1e-4f);
            assertEquals(7L, record.addedBucket(), "a move does not reset the time stamp the entity was added at");
            assertEquals(EntityType.PREY, record.type(), "a move does not drop the type");
            assertEquals(4.5f, record.sensingRadius(), "a move does not drop the sensing radius");
            assertEquals(2f, record.velocity().x, 1e-6f, "the bubble holds the velocity of the move");
            assertEquals(2f, physics.getVelocity("p").x, 1e-6f);
        }
    }

    @Test
    void aRefusedPositionLeavesThatEntityWhereItWasAndTheRestMove() {
        try (var bubble = newBubble()) {
            // World bounds reach below zero, so a push to the left clamps to a negative position, which the bubble
            // refuses. "near-edge" would go negative; "far" would not.
            bubble.addEntity("near-edge", new Point3f(1f, 50f, 50f), "c");
            bubble.addEntity("far", new Point3f(100f, 50f, 50f), "c");
            var oldVelocity = new Vector3f(0.5f, 0f, 0f);
            var physics = new EntityPhysicsManager(new HookedBehavior(new Vector3f(-10f, 0f, 0f), id -> { }),
                                                   new WorldBounds(-50f, 200f));
            physics.setVelocity("near-edge", oldVelocity);
            physics.setVelocity("far", new Vector3f());

            physics.updateBubbleEntities(bubble, 1f);

            assertEquals(2, bubble.entityCount(), "a refused move must not lose the entity");
            var byId = new java.util.HashMap<String, EnhancedBubble.EntityRecord>();
            bubble.getAllEntityRecords().forEach(r -> byId.put(r.id(), r));
            assertEquals(1f, byId.get("near-edge").position().x, 1e-6f, "the refused entity stays put");
            assertEquals(90f, byId.get("far").position().x, 1e-4f, "the other entity still moves");
            assertEquals(oldVelocity, physics.getVelocity("near-edge"), "a refused move keeps the old velocity");
            assertEquals(-10f, physics.getVelocity("far").x, 1e-6f);
            // And the spatial index still finds the refused entity
            assertEquals(2, bubble.kNearestNeighbors(new Point3f(50f, 50f, 50f), 2).size());
        }
    }
}
