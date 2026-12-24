// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import org.slf4j.Logger;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The level each spanning entity was inserted at, as the first move to see it spanning found it. A tree that is not
 * split that deep around a moved entity files it coarser; this is what lets a later move or split span it again. A
 * record is for the entity whose content it saw: an ID used again for another entity starts afresh.
 */
final class SpanLevels<ID extends EntityID, Content> {

    private record Kept(Object content, byte level) {
    }

    private final Map<ID, Kept> kept = new ConcurrentHashMap<>();

    /**
     * The deepest level to file the entity at when it moves out of {@code source}: the one kept for it, else the
     * coarsest it is held at, or the root for an entity in no node.
     */
    <Key extends SpatialKey<Key>> byte levelToFile(SpatialIndex<Key, ID, Content> source, ID entityId) {
        var held = (byte) source.getEntityLocations(entityId).stream().mapToInt(key -> key.getLevel()).min().orElse(0);
        var content = source.getEntity(entityId);
        var record = kept.get(entityId);
        if (record != null && record.content() != content) {
            kept.remove(entityId);
            record = null;
        }
        if (source.getEntitySpanCount(entityId) > 1 && (record == null || record.level() < held)) {
            record = new Kept(content, held);
            kept.put(entityId, record);
        }
        return record == null ? held : record.level();
    }

    /** Whether a level is kept for the entity: it spanned when a move saw it. */
    boolean spans(ID entityId) {
        return kept.containsKey(entityId);
    }

    void forget(ID entityId) {
        kept.remove(entityId);
    }

    void clear() {
        kept.clear();
    }

    /** Span again each kept entity of the tree that the tree is now split deeper around. */
    <Key extends SpatialKey<Key>> void spanAgain(AbstractSpatialIndex<Key, ID, Content> index, Logger log) {
        kept.forEach((entityId, record) -> {
            if (!index.containsEntity(entityId) || index.getEntity(entityId) != record.content()) {
                return;
            }
            var position = index.getEntityPosition(entityId);
            var level = (byte) Math.min(record.level(), index.getMaxDepth());
            var held = index.getEntityLocations(entityId).stream().mapToInt(key -> key.getLevel()).min().orElse(0);
            // One node is either a span that was lost or a box that fits its cell; filing it again settles both
            if (index.isReachedFromRoot(entityId)
                && (index.getEntitySpanCount(entityId) == 1 || index.levelFromRoot(position, level) > held)) {
                try {
                    index.updateEntityFromRoot(entityId, position, level);
                } catch (RuntimeException e) {
                    log.warn("Entity {} could not be spanned again at level {}", entityId, level, e);
                }
            }
        });
    }
}
