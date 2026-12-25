/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * The state of an entity that a move carries, and that the ownership map keeps (RDR-025, "The transaction"): position,
 * velocity, type, sensing radius, the bucket the entity was added in, its behaviour memory and its content. These are
 * the fields of {@code TransactionState.SerializedSnapshot} that are not the entity's identifier, bubble or version,
 * less its clock readings; the target starts from them and nothing else.
 *
 * @param position      where the entity stands, never null
 * @param velocity      null reads as zero
 * @param type          null when none is known
 * @param sensingRadius the largest distance at which another entity can change this entity's next move
 * @param addedBucket   the simulation time the entity was first added
 * @param memory        null reads as {@link BehaviourMemory#NONE}
 * @param contentKind   what {@code content} is; null reads as {@link ContentKind#NONE}
 * @param content       the entity's content as text, null exactly when there is none, and at most
 *                      {@link #MAX_CONTENT_BYTES} bytes of UTF-8. Content of a class that has no {@link ContentKind}
 *                      cannot be carried: an entity that holds it cannot be transferred
 */
public record EntityState(Point3d position, Vector3f velocity, EntityType type, float sensingRadius, long addedBucket,
                          BehaviourMemory memory, ContentKind contentKind, String content) {

    /** The kinds of content a snapshot can carry, as {@code TransactionState.SerializedSnapshot} names them. */
    public enum ContentKind {
        NONE,
        /** The content is the string. */
        STRING,
        /** The content is the {@link EntityType} of this name. */
        TYPE
    }

    /**
     * The most bytes of UTF-8 an entity's content may be. A batch is cut at a size limit but always takes one move, so
     * the content of one entity bounds how far a batch can pass the limit.
     */
    public static final int MAX_CONTENT_BYTES = 4096;

    public EntityState {
        position = new Point3d(Objects.requireNonNull(position, "position"));
        velocity = velocity == null ? new Vector3f() : new Vector3f(velocity);
        memory = memory == null ? BehaviourMemory.NONE : memory;
        if (memory.target() != null && !EntityIds.wellFormed(memory.target())) {
            throw new IllegalArgumentException("a remembered identifier with an unpaired surrogate");
        }
        contentKind = contentKind == null ? ContentKind.NONE : contentKind;
        if ((contentKind == ContentKind.NONE) != (content == null)) {
            throw new IllegalArgumentException("content of kind " + contentKind + (content == null ? " is missing" : ""));
        }
        if (content != null) {
            if (!EntityIds.wellFormed(content)) {
                throw new IllegalArgumentException("content with an unpaired surrogate");
            }
            var bytes = content.getBytes(StandardCharsets.UTF_8).length;
            if (bytes > MAX_CONTENT_BYTES) {
                throw new IllegalArgumentException("content of " + bytes + " bytes, above " + MAX_CONTENT_BYTES);
            }
            if (contentKind == ContentKind.TYPE) {
                EntityType.valueOf(content);
            }
        }
    }

    /** The position, as a copy. */
    @Override
    public Point3d position() {
        return new Point3d(position);
    }

    /** The velocity, as a copy. */
    @Override
    public Vector3f velocity() {
        return new Vector3f(velocity);
    }
}
