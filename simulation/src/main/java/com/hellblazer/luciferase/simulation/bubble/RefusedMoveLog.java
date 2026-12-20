package com.hellblazer.luciferase.simulation.bubble;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Counts the moves a bubble's store has refused and says which of them to log. An entity that stays refused would
 * log on every tick, so each entity's first refusal is logged and then every {@value #EVERY}th. The entities
 * tracked are capped at {@value #MAX_TRACKED}, so a bubble that churns through ids cannot grow the map without
 * bound; past the cap a refusal of an entity not yet tracked counts toward one shared tally that logs every
 * {@value #EVERY}th.
 */
final class RefusedMoveLog {

    static final long EVERY = 100;
    static final int MAX_TRACKED = 1000;

    private final Map<String, AtomicLong> perEntity = new ConcurrentHashMap<>();
    private final AtomicLong overflow = new AtomicLong();
    private final AtomicLong total = new AtomicLong();

    /**
     * Record one refusal of {@code entityId}'s move.
     *
     * @return that entity's refusal count when this refusal is to be logged, otherwise 0
     */
    long record(String entityId) {
        total.incrementAndGet();
        var counter = perEntity.get(entityId);
        if (counter == null && perEntity.size() < MAX_TRACKED) {
            counter = perEntity.computeIfAbsent(entityId, id -> new AtomicLong());
        }
        if (counter == null) {
            var n = overflow.incrementAndGet();
            return n % EVERY == 0 ? n : 0;
        }
        var n = counter.incrementAndGet();
        return n == 1 || n % EVERY == 0 ? n : 0;
    }

    /** All refusals recorded, for every entity. */
    long total() {
        return total.get();
    }
}
