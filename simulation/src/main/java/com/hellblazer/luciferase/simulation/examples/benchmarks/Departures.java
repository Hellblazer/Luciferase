// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.examples.benchmarks;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3f;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Collectors;

/**
 * The entities a migration benchmark node has sent and does not yet know to have arrived. An entity being sent is out
 * of the world but still held here; if the send fails it goes back where it was. Only the completion of a send arrives
 * on another thread; {@link #depart}, {@link #settle} and {@link #ids} belong to the node's tick thread.
 */
public final class Departures {

    private final EnhancedBubble bubble;
    private final Map<String, Point3f> inFlight = new ConcurrentHashMap<>();
    private final Queue<Outcome> outcomes = new ConcurrentLinkedQueue<>();

    public Departures(EnhancedBubble bubble) {
        this.bubble = bubble;
    }

    /**
     * Take the entity out of the world until {@code sent} says whether the other node took it.
     *
     * @param entityId the entity
     * @param position where to put it back if the send fails
     * @param sent     true once the other node has taken it
     */
    public void depart(String entityId, Point3f position, CompletableFuture<Boolean> sent) {
        inFlight.put(entityId, position);
        bubble.removeEntity(entityId);
        sent.whenComplete((delivered, error) -> outcomes.add(new Outcome(entityId, error == null && delivered)));
    }

    /**
     * Apply the sends that have finished.
     *
     * @return the number that delivered
     */
    public int settle() {
        var delivered = 0;
        for (var outcome = outcomes.poll(); outcome != null; outcome = outcomes.poll()) {
            var position = inFlight.remove(outcome.entityId());
            if (position == null) {
                continue;
            }
            if (outcome.delivered()) {
                delivered++;
            } else {
                bubble.addEntity(outcome.entityId(), position, EntityType.PREY);
            }
        }
        return delivered;
    }

    /** The ids of the entities held: those in the world and those being sent. */
    public Set<String> ids() {
        var ids = bubble.getAllEntityRecords().stream().map(record -> record.id()).collect(Collectors.toSet());
        ids.addAll(inFlight.keySet());
        return ids;
    }

    private record Outcome(String entityId, boolean delivered) {
    }
}
