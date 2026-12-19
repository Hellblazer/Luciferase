package com.hellblazer.luciferase.simulation.topology;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import org.slf4j.Logger;

import java.util.UUID;

/**
 * What a rollback does when it meets an id that two bubbles hold (Luciferase-onv6v): {@code putRecord} refuses the
 * second copy. The rule is the same at every site. The copy in the bubble the accountant names survives, because
 * it is the one the rest of the system already reads; the copy the rollback took from the other bubble is dropped.
 * The copies are not assumed to be equal: a copy re-added through {@code addEntity} has zero velocity and zero
 * sensing radius, and it would survive over a whole record. So the drop is logged loud, with both records in full.
 */
final class DuplicateCopies {

    private DuplicateCopies() {
    }

    /** The bubble's record of {@code entityId}, or {@code null} if it holds none. */
    static EnhancedBubble.EntityRecord recordOf(EnhancedBubble bubble, String entityId) {
        if (bubble == null) {
            return null;
        }
        for (var record : bubble.getAllEntityRecords()) {
            if (record.id().equals(entityId)) {
                return record;
            }
        }
        return null;
    }

    /**
     * Logs at error that {@code dropped} is discarded in favour of {@code kept}: the entity id, both bubble ids,
     * both records in full (position, velocity, type, sensing radius) and whether the two differed.
     *
     * @return true if the copies differ (or the surviving copy could not be read)
     */
    static boolean logDropped(Logger log, String site, String entityId, UUID keptIn, EnhancedBubble.EntityRecord kept,
                              UUID droppedFrom, EnhancedBubble.EntityRecord dropped, Throwable refusal) {
        boolean differ = kept == null || !kept.equals(dropped);
        log.error("{} entity {} is held by bubble {} and bubble {}: the copy in bubble {} stays (the accountant names it) "
                  + "and the copy from bubble {} is dropped. The copies {}. kept=[position={} velocity={} type={} "
                  + "sensingRadius={}] dropped=[position={} velocity={} type={} sensingRadius={}]",
                  site, entityId, keptIn, droppedFrom, keptIn, droppedFrom,
                  differ ? "DIFFER" : "are identical",
                  kept == null ? null : kept.position(), kept == null ? null : kept.velocity(),
                  kept == null ? null : kept.type(), kept == null ? null : kept.sensingRadius(),
                  dropped.position(), dropped.velocity(), dropped.type(), dropped.sensingRadius(), refusal);
        return differ;
    }
}
