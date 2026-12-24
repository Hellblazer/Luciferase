/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.Objects;

/**
 * What an entity identifier has to be to go on the log. A batch carries it as a protobuf string, which is UTF-8: a
 * surrogate without its pair would go out as {@code ?}, and two identifiers could arrive as one.
 */
final class EntityIds {

    private EntityIds() {
    }

    /** @return {@code entityId}, if it is not empty and holds no surrogate without its pair */
    static String require(String entityId) {
        Objects.requireNonNull(entityId, "entityId");
        if (entityId.isEmpty()) {
            throw new IllegalArgumentException("an empty entity identifier");
        }
        if (!wellFormed(entityId)) {
            throw new IllegalArgumentException("an identifier with an unpaired surrogate");
        }
        return entityId;
    }

    static boolean wellFormed(String text) {
        return text.codePoints().noneMatch(c -> c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE);
    }
}
