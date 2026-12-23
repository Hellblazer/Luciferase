/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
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

package com.hellblazer.luciferase.simulation.distributed.migration;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;

import java.util.UUID;

/**
 * Immutable transaction state for Write-Ahead Log (WAL) persistence.
 * <p>
 * Captures all transaction data needed for crash recovery:
 * - Transaction identifiers (transactionId, idempotencyToken)
 * - Participating processes (sourceProcess, destProcess)
 * - Bubble endpoints (sourceBubble, destBubble)
 * - Entity state snapshot (for rollback - serializable form)
 * - Transaction phase (PREPARE, COMMIT, ABORT)
 * - Timestamps for TTL enforcement
 * <p>
 * Used by MigrationLogPersistence to record transactions in WAL.
 * On process restart, incomplete transactions are recovered and resolved.
 * <p>
 * Note: The snapshot is stored in a Jackson-serializable form: position, velocity, type, sensing radius and
 * the content when it is a String or the entity type. {@link MigrationRecovery} rebuilds the entity from it
 * when neither bubble holds it (Luciferase-jv5rh).
 *
 * @param transactionId    Unique transaction identifier (UUID)
 * @param entityId         String identifier of entity being migrated
 * @param sourceProcess    UUID of source process
 * @param destProcess      UUID of destination process
 * @param sourceBubble     UUID of source bubble
 * @param destBubble       UUID of destination bubble
 * @param snapshot         SerializedSnapshot for rollback (Jackson-serializable, no Point3d)
 * @param idempotencyToken UUID for idempotency deduplication
 * @param phase            MigrationPhase (PREPARE, COMMIT, ABORT)
 * @param timestamp        WAL record creation timestamp (ms)
 * @author hal.hildebrand
 */
public record TransactionState(
    UUID transactionId,
    String entityId,
    UUID sourceProcess,
    UUID destProcess,
    UUID sourceBubble,
    UUID destBubble,
    SerializedSnapshot snapshot,
    UUID idempotencyToken,
    MigrationPhase phase,
    long timestamp
) {
    /**
     * Jackson constructor — explicit @JsonProperty bindings so WAL recovery deserialization
     * works regardless of whether the ParameterNamesModule is registered on the ObjectMapper
     * (Luciferase-0frcy.34). The previous implicit record binding silently failed at recovery
     * time, causing every PREPARE record to be skipped (crash recovery was a no-op).
     */
    @JsonCreator
    public TransactionState(
        @JsonProperty("transactionId") UUID transactionId,
        @JsonProperty("entityId") String entityId,
        @JsonProperty("sourceProcess") UUID sourceProcess,
        @JsonProperty("destProcess") UUID destProcess,
        @JsonProperty("sourceBubble") UUID sourceBubble,
        @JsonProperty("destBubble") UUID destBubble,
        @JsonProperty("snapshot") SerializedSnapshot snapshot,
        @JsonProperty("idempotencyToken") UUID idempotencyToken,
        @JsonProperty("phase") MigrationPhase phase,
        @JsonProperty("timestamp") long timestamp
    ) {
        this.transactionId = transactionId;
        this.entityId = entityId;
        this.sourceProcess = sourceProcess;
        this.destProcess = destProcess;
        this.sourceBubble = sourceBubble;
        this.destBubble = destBubble;
        this.snapshot = snapshot;
        this.idempotencyToken = idempotencyToken;
        this.phase = phase;
        this.timestamp = timestamp;
    }
    /**
     * MigrationPhase enum for transaction state tracking.
     */
    public enum MigrationPhase {
        PREPARE,  // Entity removed from source, awaiting commit
        COMMIT,   // Entity added to destination, migration complete
        ABORT,    // Entity rolled back to source
        /**
         * Resolved but needing an operator: the rollback failed or the outcome of the removal is unknown,
         * so the entity may be in no bubble. Written by the coordinator in place of leaving the PREPARE
         * dangling; {@code MigrationLogPersistence.loadIncomplete()} does not return these and
         * {@code loadOrphaned()} does.
         */
        ORPHANED,
        /**
         * Resolved without a rebuild: the entity is in one bubble, which is neither this transaction's source
         * nor its destination, so a later move has taken it on.
         */
        SUPERSEDED
    }

    /**
     * Jackson-serializable snapshot of the entity for WAL storage.
     * <p>
     * Holds what recovery needs to put the entity back when no bubble holds it: position, velocity, type,
     * sensing radius and added time, and the content when it can be written without guessing. Content is
     * written only when it is a {@code String} or the entity's {@link EntityType}; any other content class
     * is recorded by name in {@code contentKind} ("UNSUPPORTED:&lt;class&gt;") and is not rebuilt (a
     * {@code toString()} stand-in would be a silent collapse, RDR-004).
     *
     * @param entityId          Entity identifier
     * @param authorityBubbleId Authority bubble (for epoch tracking)
     * @param epoch             Entity epoch at snapshot time
     * @param version           Entity version within epoch
     * @param timestamp         Snapshot creation timestamp
     * @param posX              Position x, null when the snapshot had no position
     * @param posY              Position y
     * @param posZ              Position z
     * @param content           Content text when {@code contentKind} is STRING, the {@link EntityType} name when it
     *                          is TYPE, otherwise null
     * @param contentKind       NONE, STRING, TYPE (the content is an {@link EntityType}, which need not be the
     *                          entity's own type) or UNSUPPORTED:&lt;class&gt;;
     *                          null in a record written before this field existed, read as NONE
     * @param velX              Velocity x, null in a record written before velocity was kept (read as zero)
     * @param velY              Velocity y
     * @param velZ              Velocity z
     * @param type              {@link EntityType} name, or null
     * @param sensingRadius     Sensing radius, zero or positive
     * @param addedBucket       Simulation time the entity was first added
     * @param memTarget         {@link BehaviourMemory#target()}; the memory fields are written only for an
     *                          entity that remembers something, and a record without them reads as
     *                          {@link BehaviourMemory#NONE}
     * @param memHeld           {@link BehaviourMemory#held()}
     * @param memEffort         {@link BehaviourMemory#effort()}
     * @param memRecovery       {@link BehaviourMemory#recovery()}
     * @param memChase          {@link BehaviourMemory#chase()}; a record without it reads as zero
     * @param memEnergy         {@link BehaviourMemory#energy()}; a record without it reads as
     *                          {@link BehaviourMemory#UNSET_ENERGY}
     */
    public record SerializedSnapshot(
        String entityId,
        UUID authorityBubbleId,
        long epoch,
        long version,
        long timestamp,
        Double posX,
        Double posY,
        Double posZ,
        String content,
        String contentKind,
        Float velX,
        Float velY,
        Float velZ,
        String type,
        float sensingRadius,
        long addedBucket,
        @JsonInclude(JsonInclude.Include.NON_NULL) String memTarget,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer memHeld,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer memEffort,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer memRecovery,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer memChase,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer memEnergy
    ) {
        @JsonCreator
        public SerializedSnapshot(
            @JsonProperty("entityId") String entityId,
            @JsonProperty("authorityBubbleId") UUID authorityBubbleId,
            @JsonProperty("epoch") long epoch,
            @JsonProperty("version") long version,
            @JsonProperty("timestamp") long timestamp,
            @JsonProperty("posX") Double posX,
            @JsonProperty("posY") Double posY,
            @JsonProperty("posZ") Double posZ,
            @JsonProperty("content") String content,
            @JsonProperty("contentKind") String contentKind,
            @JsonProperty("velX") Float velX,
            @JsonProperty("velY") Float velY,
            @JsonProperty("velZ") Float velZ,
            @JsonProperty("type") String type,
            @JsonProperty("sensingRadius") float sensingRadius,
            @JsonProperty("addedBucket") long addedBucket,
            @JsonProperty("memTarget") String memTarget,
            @JsonProperty("memHeld") Integer memHeld,
            @JsonProperty("memEffort") Integer memEffort,
            @JsonProperty("memRecovery") Integer memRecovery,
            @JsonProperty("memChase") Integer memChase,
            @JsonProperty("memEnergy") Integer memEnergy
        ) {
            this.entityId = entityId;
            this.authorityBubbleId = authorityBubbleId;
            this.epoch = epoch;
            this.version = version;
            this.timestamp = timestamp;
            this.posX = posX;
            this.posY = posY;
            this.posZ = posZ;
            this.content = content;
            this.contentKind = contentKind;
            this.velX = velX;
            this.velY = velY;
            this.velZ = velZ;
            this.type = type;
            this.sensingRadius = sensingRadius;
            this.addedBucket = addedBucket;
            this.memTarget = memTarget;
            this.memHeld = memHeld;
            this.memEffort = memEffort;
            this.memRecovery = memRecovery;
            this.memChase = memChase;
            this.memEnergy = memEnergy;
        }

        /** An identity-only snapshot: no position, content or motion state. */
        public SerializedSnapshot(String entityId, UUID authorityBubbleId, long epoch, long version,
                                  long timestamp) {
            this(entityId, authorityBubbleId, epoch, version, timestamp, null, null, null, null, "NONE", null, null,
                 null, null, 0f, 0L, null, null, null, null, null, null);
        }

        /**
         * Project a full {@link EntitySnapshot} into the Jackson-serializable form.
         */
        public static SerializedSnapshot from(EntitySnapshot snapshot) {
            var position = snapshot.position();
            var velocity = snapshot.velocity();
            String text = null;
            String kind;
            var content = snapshot.content();
            if (content == null) {
                kind = "NONE";
            } else if (content instanceof String str) {
                text = str;
                kind = "STRING";
            } else if (content instanceof EntityType contentType) {
                text = contentType.name();
                kind = "TYPE";
            } else {
                kind = "UNSUPPORTED:" + content.getClass().getName();
            }
            var memory = snapshot.memory();
            boolean remembers = !memory.equals(BehaviourMemory.NONE);
            return new SerializedSnapshot(snapshot.entityId(), snapshot.authorityBubbleId(), snapshot.epoch(),
                                          snapshot.version(), snapshot.timestamp(),
                                          position == null ? null : position.x,
                                          position == null ? null : position.y,
                                          position == null ? null : position.z,
                                          text, kind, velocity.x, velocity.y, velocity.z,
                                          snapshot.type() == null ? null : snapshot.type().name(),
                                          snapshot.sensingRadius(), snapshot.addedBucket(), memory.target(),
                                          remembers ? memory.held() : null, remembers ? memory.effort() : null,
                                          remembers ? memory.recovery() : null, remembers ? memory.chase() : null,
                                          remembers ? memory.energy() : null);
        }

        /**
         * Rebuild the entity snapshot, or return null when the record cannot place the entity: no
         * position, or content of a class the WAL does not write.
         */
        public EntitySnapshot toEntitySnapshot() {
            if (posX == null || posY == null || posZ == null) {
                return null;
            }
            var entityType = type == null ? null : EntityType.valueOf(type);
            Object rebuilt;
            var kindName = contentKind == null ? "NONE" : contentKind;
            switch (kindName) {
                case "STRING" -> rebuilt = content;
                case "TYPE" -> rebuilt = content == null ? null : EntityType.valueOf(content);
                case "NONE" -> rebuilt = null;
                default -> {
                    return null;
                }
            }
            if (kindName.equals("TYPE") && rebuilt == null) {
                return null;
            }
            var velocity = new Vector3f(velX == null ? 0f : velX, velY == null ? 0f : velY, velZ == null ? 0f : velZ);
            return new EntitySnapshot(entityId, new Point3d(posX, posY, posZ), rebuilt, authorityBubbleId, epoch,
                                      version, timestamp, velocity, entityType, sensingRadius, addedBucket,
                                      new BehaviourMemory(memTarget, memHeld == null ? 0 : memHeld,
                                                          memEffort == null ? 0 : memEffort,
                                                          memRecovery == null ? 0 : memRecovery,
                                                          memChase == null ? 0 : memChase,
                                                          memEnergy == null ? BehaviourMemory.UNSET_ENERGY : memEnergy));
        }
    }
}
