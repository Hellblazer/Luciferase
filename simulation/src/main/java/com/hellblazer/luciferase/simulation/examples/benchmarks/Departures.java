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
    // The send of each entity that is still waited for: the last one made, if the entity has been sent again since
    private final Map<String, Attempt> inFlight = new ConcurrentHashMap<>();
    private final Queue<Outcome> outcomes = new ConcurrentLinkedQueue<>();
    private long attempts;

    public Departures(EnhancedBubble bubble) {
        this.bubble = bubble;
    }

    /**
     * Take the entity out of the world until {@code sent} says whether the other node took it. A send that is refused
     * on the spot leaves the entity where it is.
     *
     * @param entityId the entity
     * @param position where to put it back if the send fails
     * @param sent     true once the other node has taken it
     */
    public void depart(String entityId, Point3f position, CompletableFuture<Boolean> sent) {
        var answer = sent.handle((delivered, error) -> error == null && delivered);
        if (answer.isDone() && !answer.join()) {
            return;
        }
        var attempt = new Attempt(++attempts, position);
        inFlight.put(entityId, attempt);
        bubble.removeEntity(entityId);
        answer.thenAccept(delivered -> outcomes.add(new Outcome(entityId, attempt, delivered)));
    }

    /**
     * Apply the sends that have finished. The outcome of a send that a later one of the same entity has replaced is
     * ignored: the entity has been back since.
     *
     * @return the number that delivered
     */
    public int settle() {
        var delivered = 0;
        for (var outcome = outcomes.poll(); outcome != null; outcome = outcomes.poll()) {
            if (!inFlight.remove(outcome.entityId(), outcome.attempt())) {
                continue;
            }
            if (outcome.delivered()) {
                delivered++;
            } else if (!bubble.hasEntity(outcome.entityId())) {
                // Not if the other node has sent it back meanwhile: it is here already
                bubble.addEntity(outcome.entityId(), outcome.attempt().position(), EntityType.PREY);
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

    private record Attempt(long token, Point3f position) {
    }

    private record Outcome(String entityId, Attempt attempt, boolean delivered) {
    }
}
