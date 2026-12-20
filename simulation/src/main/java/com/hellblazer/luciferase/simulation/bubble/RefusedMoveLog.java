package com.hellblazer.luciferase.simulation.bubble;

import java.util.Map;
import java.util.HashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Counts the moves a bubble's store has refused and says which of them to log. An entity that stays refused would
 * log on every tick, so each entity's first refusal is logged and then every {@value #EVERY}th. The entities
 * tracked are capped at {@value #MAX_TRACKED}, so a bubble that churns through ids cannot grow the map without
 * bound. Entries are never evicted: once {@value #MAX_TRACKED} distinct ids have been refused, every later id
 * shares one tally for the life of the object, and its report says so ({@link Logged#ofEntity()} is false).
 * {@link #record} is synchronized, so the cap is exact however many first refusals arrive together.
 */
final class RefusedMoveLog {

    static final long EVERY = 100;
    static final int MAX_TRACKED = 1000;

    /**
     * A refusal to log.
     *
     * @param count    the refusals counted so far: of that entity when {@code ofEntity}, else of every entity past the cap together
     * @param ofEntity whether {@code count} is the entity's own
     */
    record Logged(long count, boolean ofEntity) {
        /** The count as a log line states it. */
        String describe() {
            return ofEntity ? count + " refusals of this entity so far"
                            : count + " refusals so far of entities past the first " + MAX_TRACKED
                              + " refused ids, counted together";
        }
    }

    private final Map<String, AtomicLong> perEntity = new HashMap<>();
    private final AtomicLong overflow = new AtomicLong();
    private final AtomicLong total = new AtomicLong();

    /**
     * Record one refusal of {@code entityId}'s move.
     *
     * @return what to log for this refusal, or {@code null} when it is not to be logged
     */
    synchronized Logged record(String entityId) {
        total.incrementAndGet();
        var counter = perEntity.get(entityId);
        if (counter == null && perEntity.size() < MAX_TRACKED) {
            counter = new AtomicLong();
            perEntity.put(entityId, counter);
        }
        if (counter == null) {
            var n = overflow.incrementAndGet();
            return n % EVERY == 0 ? new Logged(n, false) : null;
        }
        var n = counter.incrementAndGet();
        return n == 1 || n % EVERY == 0 ? new Logged(n, true) : null;
    }

    /** How many entities have their own count; never more than {@value #MAX_TRACKED}. */
    synchronized int trackedCount() {
        return perEntity.size();
    }

    /** All refusals recorded, for every entity. */
    long total() {
        return total.get();
    }
}
