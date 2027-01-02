/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.entity;

import java.nio.charset.StandardCharsets;

/**
 * How long the identifier of an entity may be. With it and {@code EntityState.MAX_CONTENT_BYTES} one entity, with all
 * that is said of it, has a largest size, so that it always fits in a message.
 * <p>
 * The limit holds where an entity is created or added, and where one is remembered as a target. It does not hold where a
 * log, a backup or a message is read: what was written with a longer identifier still loads.
 */
public final class EntityIdentifiers {

    /** The most bytes of UTF-8 that a new entity's identifier may be. */
    public static final int MAX_BYTES = 256;

    private EntityIdentifiers() {
    }

    public static boolean fits(String entityId) {
        return entityId.getBytes(StandardCharsets.UTF_8).length <= MAX_BYTES;
    }

    /**
     * @return {@code entityId}
     * @throws IllegalArgumentException it is longer than {@link #MAX_BYTES} bytes of UTF-8
     */
    public static String requireFits(String entityId) {
        if (!fits(entityId)) {
            throw new IllegalArgumentException("an entity identifier of "
                                               + entityId.getBytes(StandardCharsets.UTF_8).length + " bytes, above "
                                               + MAX_BYTES);
        }
        return entityId;
    }
}
