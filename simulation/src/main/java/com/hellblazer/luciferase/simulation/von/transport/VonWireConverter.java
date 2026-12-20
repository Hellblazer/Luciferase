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

package com.hellblazer.luciferase.simulation.von.transport;

import com.hellblazer.luciferase.geometry.MortonCurve;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.Point3f;
import com.hellblazer.luciferase.lucien.von.proto.VonBubbleBounds;
import com.hellblazer.luciferase.lucien.von.proto.VonEnvelope;
import com.hellblazer.luciferase.lucien.von.proto.VonGhostData;
import com.hellblazer.luciferase.lucien.von.proto.VonGhostList;
import com.hellblazer.luciferase.lucien.von.proto.VonMessage;
import com.hellblazer.luciferase.lucien.von.proto.VonMigrationMessage;
import com.hellblazer.luciferase.lucien.von.proto.VonNeighborInfo;
import com.hellblazer.luciferase.lucien.von.proto.VonNeighborList;
import com.hellblazer.luciferase.simulation.von.TransportBubbleBounds;
import com.hellblazer.luciferase.simulation.von.TransportGhostData;
import com.hellblazer.luciferase.simulation.von.TransportMigrationMessage;
import com.hellblazer.luciferase.simulation.von.TransportNeighborInfo;
import com.hellblazer.luciferase.simulation.von.TransportVonMessage;

import java.util.ArrayList;
import java.util.UUID;

/**
 * The one place that converts between the protobuf wire messages ({@code lucien/von.proto}) and the
 * {@code Transport*} records (RDR-004 Direction B, Luciferase-irh).
 * <p>
 * Both directions run the same validation, so a message that would be rejected on receipt is refused on
 * send:
 * <ul>
 *   <li>required fields are present: {@code type}, {@code sourceBubbleId}, {@code targetBubbleId} of a
 *       message; position and velocity of a ghost; {@code nodeId} of a neighbor; {@code subtype} and
 *       {@code transactionId} of a migration message;</li>
 *   <li>every field the code downstream parses with {@link UUID#fromString(String)} parses
 *       ({@code MessageConverter} does that for the message ids, the neighbor id and the migration ids);</li>
 *   <li>every double and float the code downstream uses as a coordinate or velocity is finite;</li>
 *   <li>the ghost list and the neighbor list stay within {@link #MAX_GHOSTS} and {@link #MAX_NEIGHBORS}
 *       (the old {@code ObjectInputFilter} allowed about 1000 of either; {@code GhostBoundarySync}
 *       caps a neighbor at 1000 ghosts);</li>
 *   <li>bounds carry a tree level in {@code 0..MAX_REFINEMENT_LEVEL} and rebuild into a
 *       {@code BubbleBounds}.</li>
 * </ul>
 * Anything that fails is a {@link VonWireException}. The converter is stateless and never throws a
 * runtime exception for bad input.
 *
 * @author hal.hildebrand
 */
public final class VonWireConverter {

    /** Most ghosts one message may carry. */
    public static final int MAX_GHOSTS = 1024;
    /** Most neighbors one message may carry. */
    public static final int MAX_NEIGHBORS = 1024;

    private VonWireConverter() {
    }

    // ==================== record -> wire ====================

    /**
     * Encode a record as a wire envelope.
     *
     * @throws VonWireException if the record fails validation
     */
    public static VonEnvelope toProto(TransportVonMessage msg) throws VonWireException {
        if (msg == null) {
            throw new VonWireException("message is null");
        }
        validate(msg);

        var b = VonMessage.newBuilder()
                          .setType(msg.type())
                          .setSourceBubbleId(msg.sourceBubbleId())
                          .setTargetBubbleId(msg.targetBubbleId())
                          .setPosX(msg.posX())
                          .setPosY(msg.posY())
                          .setPosZ(msg.posZ())
                          .setTimestamp(msg.timestamp());
        if (msg.entityId() != null) {
            b.setEntityId(msg.entityId());
        }
        if (msg.ghosts() != null) {
            var list = VonGhostList.newBuilder();
            for (var g : msg.ghosts()) {
                list.addItems(toProto(g));
            }
            b.setGhosts(list);
        }
        if (msg.bucket() != null) {
            b.setBucket(msg.bucket());
        }
        if (msg.neighbors() != null) {
            var list = VonNeighborList.newBuilder();
            for (var n : msg.neighbors()) {
                list.addItems(toProto(n));
            }
            b.setNeighbors(list);
        }
        if (msg.queryId() != null) {
            b.setQueryId(msg.queryId());
        }
        if (msg.bounds() != null) {
            b.setBounds(toProto(msg.bounds()));
        }
        if (msg.migration() != null) {
            b.setMigration(toProto(msg.migration()));
        }
        return VonEnvelope.newBuilder().setVonMessage(b).build();
    }

    private static VonGhostData toProto(TransportGhostData g) {
        var b = VonGhostData.newBuilder()
                            .setPosition(Point3f.newBuilder().setX(g.posX()).setY(g.posY()).setZ(g.posZ()))
                            .setEpoch(g.epoch())
                            .setVersion(g.version())
                            .setTimestamp(g.timestamp())
                            .setVelocity(Point3f.newBuilder().setX(g.velX()).setY(g.velY()).setZ(g.velZ()));
        if (g.entityId() != null) {
            b.setEntityId(g.entityId());
        }
        if (g.contentClass() != null) {
            b.setContentClass(g.contentClass());
        }
        if (g.contentValue() != null) {
            b.setContentValue(g.contentValue());
        }
        if (g.sourceTreeId() != null) {
            b.setSourceTreeId(g.sourceTreeId());
        }
        return b.build();
    }

    private static VonNeighborInfo toProto(TransportNeighborInfo n) {
        var b = VonNeighborInfo.newBuilder()
                               .setNodeId(n.nodeId())
                               .setPosX(n.posX())
                               .setPosY(n.posY())
                               .setPosZ(n.posZ());
        if (n.bounds() != null) {
            b.setBounds(toProto(n.bounds()));
        }
        return b.build();
    }

    private static VonBubbleBounds toProto(TransportBubbleBounds bb) {
        return VonBubbleBounds.newBuilder()
                              .setLevel(bb.level())
                              .setLowBits(bb.lowBits())
                              .setHighBits(bb.highBits())
                              .setRdgMinX(bb.rdgMinX())
                              .setRdgMinY(bb.rdgMinY())
                              .setRdgMinZ(bb.rdgMinZ())
                              .setRdgMaxX(bb.rdgMaxX())
                              .setRdgMaxY(bb.rdgMaxY())
                              .setRdgMaxZ(bb.rdgMaxZ())
                              .build();
    }

    private static VonMigrationMessage toProto(TransportMigrationMessage m) {
        var b = VonMigrationMessage.newBuilder()
                                   .setSubtype(m.subtype())
                                   .setTransactionId(m.transactionId())
                                   .setTimestamp(m.timestamp());
        if (m.tokEntityId() != null) {
            b.setTokEntityId(m.tokEntityId());
        }
        if (m.tokSourceProcessId() != null) {
            b.setTokSourceProcessId(m.tokSourceProcessId());
        }
        if (m.tokDestProcessId() != null) {
            b.setTokDestProcessId(m.tokDestProcessId());
        }
        if (m.tokTimestamp() != null) {
            b.setTokTimestamp(m.tokTimestamp());
        }
        if (m.tokNonce() != null) {
            b.setTokNonce(m.tokNonce());
        }
        if (m.snapEntityId() != null) {
            b.setSnapEntityId(m.snapEntityId());
        }
        if (m.snapPosX() != null) {
            b.setSnapPosX(m.snapPosX());
        }
        if (m.snapPosY() != null) {
            b.setSnapPosY(m.snapPosY());
        }
        if (m.snapPosZ() != null) {
            b.setSnapPosZ(m.snapPosZ());
        }
        if (m.snapContent() != null) {
            b.setSnapContent(m.snapContent());
        }
        if (m.snapAuthorityBubbleId() != null) {
            b.setSnapAuthorityBubbleId(m.snapAuthorityBubbleId());
        }
        if (m.snapEpoch() != null) {
            b.setSnapEpoch(m.snapEpoch());
        }
        if (m.snapVersion() != null) {
            b.setSnapVersion(m.snapVersion());
        }
        if (m.snapTimestamp() != null) {
            b.setSnapTimestamp(m.snapTimestamp());
        }
        if (m.sourceId() != null) {
            b.setSourceId(m.sourceId());
        }
        if (m.destId() != null) {
            b.setDestId(m.destId());
        }
        if (m.success() != null) {
            b.setSuccess(m.success());
        }
        if (m.reason() != null) {
            b.setReason(m.reason());
        }
        if (m.destProcessId() != null) {
            b.setDestProcessId(m.destProcessId());
        }
        if (m.confirmed() != null) {
            b.setConfirmed(m.confirmed());
        }
        return b.build();
    }

    // ==================== wire -> record ====================

    /**
     * Decode a wire envelope into a record.
     *
     * @throws VonWireException if the envelope carries no known message kind, lacks a required field, or
     *                          fails validation
     */
    public static TransportVonMessage fromProto(VonEnvelope env) throws VonWireException {
        if (env == null) {
            throw new VonWireException("envelope is null");
        }
        if (env.getBodyCase() != VonEnvelope.BodyCase.VON_MESSAGE) {
            throw new VonWireException("unset or unknown message kind (body case " + env.getBodyCase() + ")");
        }
        var m = env.getVonMessage();
        require(m.hasType(), "type");
        require(m.hasSourceBubbleId(), "sourceBubbleId");
        require(m.hasTargetBubbleId(), "targetBubbleId");

        java.util.List<TransportGhostData> ghosts = null;
        if (m.hasGhosts()) {
            var items = m.getGhosts().getItemsList();
            if (items.size() > MAX_GHOSTS) {
                throw new VonWireException("ghost list has " + items.size() + " entries, limit " + MAX_GHOSTS);
            }
            ghosts = new ArrayList<>(items.size());
            for (var g : items) {
                ghosts.add(fromProto(g));
            }
        }
        java.util.List<TransportNeighborInfo> neighbors = null;
        if (m.hasNeighbors()) {
            var items = m.getNeighbors().getItemsList();
            if (items.size() > MAX_NEIGHBORS) {
                throw new VonWireException("neighbor list has " + items.size() + " entries, limit " + MAX_NEIGHBORS);
            }
            neighbors = new ArrayList<>(items.size());
            for (var n : items) {
                neighbors.add(fromProto(n));
            }
        }

        var msg = new TransportVonMessage(
            m.getType(), m.getSourceBubbleId(), m.getTargetBubbleId(),
            m.getPosX(), m.getPosY(), m.getPosZ(),
            m.hasEntityId() ? m.getEntityId() : null,
            m.getTimestamp(),
            ghosts,
            m.hasBucket() ? m.getBucket() : null,
            neighbors,
            m.hasQueryId() ? m.getQueryId() : null,
            m.hasBounds() ? fromProto(m.getBounds()) : null,
            m.hasMigration() ? fromProto(m.getMigration()) : null);
        validate(msg);
        return msg;
    }

    private static TransportGhostData fromProto(VonGhostData g) throws VonWireException {
        require(g.hasPosition(), "ghost.position");
        require(g.hasVelocity(), "ghost.velocity");
        var p = g.getPosition();
        var v = g.getVelocity();
        return new TransportGhostData(
            g.hasEntityId() ? g.getEntityId() : null,
            p.getX(), p.getY(), p.getZ(),
            g.hasContentClass() ? g.getContentClass() : null,
            g.hasContentValue() ? g.getContentValue() : null,
            g.hasSourceTreeId() ? g.getSourceTreeId() : null,
            g.getEpoch(), g.getVersion(), g.getTimestamp(),
            v.getX(), v.getY(), v.getZ());
    }

    private static TransportNeighborInfo fromProto(VonNeighborInfo n) throws VonWireException {
        require(n.hasNodeId(), "neighbor.nodeId");
        return new TransportNeighborInfo(
            n.getNodeId(), n.getPosX(), n.getPosY(), n.getPosZ(),
            n.hasBounds() ? fromProto(n.getBounds()) : null);
    }

    private static TransportBubbleBounds fromProto(VonBubbleBounds bb) throws VonWireException {
        if (bb.getLevel() < 0 || bb.getLevel() > MortonCurve.MAX_REFINEMENT_LEVEL) {
            throw new VonWireException("bounds.level " + bb.getLevel() + " outside 0.."
                                       + MortonCurve.MAX_REFINEMENT_LEVEL);
        }
        return new TransportBubbleBounds(
            (byte) bb.getLevel(), bb.getLowBits(), bb.getHighBits(),
            bb.getRdgMinX(), bb.getRdgMinY(), bb.getRdgMinZ(),
            bb.getRdgMaxX(), bb.getRdgMaxY(), bb.getRdgMaxZ());
    }

    private static TransportMigrationMessage fromProto(VonMigrationMessage m) throws VonWireException {
        require(m.hasSubtype(), "migration.subtype");
        require(m.hasTransactionId(), "migration.transactionId");
        return new TransportMigrationMessage(
            m.getSubtype(), m.getTransactionId(), m.getTimestamp(),
            m.hasTokEntityId() ? m.getTokEntityId() : null,
            m.hasTokSourceProcessId() ? m.getTokSourceProcessId() : null,
            m.hasTokDestProcessId() ? m.getTokDestProcessId() : null,
            m.hasTokTimestamp() ? m.getTokTimestamp() : null,
            m.hasTokNonce() ? m.getTokNonce() : null,
            m.hasSnapEntityId() ? m.getSnapEntityId() : null,
            m.hasSnapPosX() ? m.getSnapPosX() : null,
            m.hasSnapPosY() ? m.getSnapPosY() : null,
            m.hasSnapPosZ() ? m.getSnapPosZ() : null,
            m.hasSnapContent() ? m.getSnapContent() : null,
            m.hasSnapAuthorityBubbleId() ? m.getSnapAuthorityBubbleId() : null,
            m.hasSnapEpoch() ? m.getSnapEpoch() : null,
            m.hasSnapVersion() ? m.getSnapVersion() : null,
            m.hasSnapTimestamp() ? m.getSnapTimestamp() : null,
            m.hasSourceId() ? m.getSourceId() : null,
            m.hasDestId() ? m.getDestId() : null,
            m.hasSuccess() ? m.getSuccess() : null,
            m.hasReason() ? m.getReason() : null,
            m.hasDestProcessId() ? m.getDestProcessId() : null,
            m.hasConfirmed() ? m.getConfirmed() : null);
    }

    // ==================== validation (both directions) ====================

    private static void validate(TransportVonMessage msg) throws VonWireException {
        uuid(msg.sourceBubbleId(), "sourceBubbleId");
        uuid(msg.targetBubbleId(), "targetBubbleId");
        finite(msg.posX(), "posX");
        finite(msg.posY(), "posY");
        finite(msg.posZ(), "posZ");

        if (msg.ghosts() != null) {
            if (msg.ghosts().size() > MAX_GHOSTS) {
                throw new VonWireException("ghost list has " + msg.ghosts().size() + " entries, limit " + MAX_GHOSTS);
            }
            for (var g : msg.ghosts()) {
                if (g == null) {
                    throw new VonWireException("ghost list holds a null entry");
                }
                finite(g.posX(), "ghost.posX");
                finite(g.posY(), "ghost.posY");
                finite(g.posZ(), "ghost.posZ");
                finite(g.velX(), "ghost.velX");
                finite(g.velY(), "ghost.velY");
                finite(g.velZ(), "ghost.velZ");
            }
        }
        if (msg.neighbors() != null) {
            if (msg.neighbors().size() > MAX_NEIGHBORS) {
                throw new VonWireException(
                    "neighbor list has " + msg.neighbors().size() + " entries, limit " + MAX_NEIGHBORS);
            }
            for (var n : msg.neighbors()) {
                if (n == null) {
                    throw new VonWireException("neighbor list holds a null entry");
                }
                uuid(n.nodeId(), "neighbor.nodeId");
                finite(n.posX(), "neighbor.posX");
                finite(n.posY(), "neighbor.posY");
                finite(n.posZ(), "neighbor.posZ");
                validate(n.bounds());
            }
        }
        validate(msg.bounds());
        if (msg.migration() != null) {
            validate(msg.migration());
        }
    }

    private static void validate(TransportBubbleBounds bb) throws VonWireException {
        if (bb == null) {
            return;
        }
        if (bb.level() < 0 || bb.level() > MortonCurve.MAX_REFINEMENT_LEVEL) {
            throw new VonWireException("bounds.level " + bb.level() + " outside 0.." + MortonCurve.MAX_REFINEMENT_LEVEL);
        }
        try {
            bb.toBubbleBounds();
        } catch (RuntimeException e) {
            throw new VonWireException("bounds do not form a BubbleBounds: " + e.getMessage(), e);
        }
    }

    private static void validate(TransportMigrationMessage m) throws VonWireException {
        if (m.subtype() == null) {
            throw new VonWireException("missing required field migration.subtype");
        }
        if (m.transactionId() == null) {
            throw new VonWireException("missing required field migration.transactionId");
        }
        uuid(m.transactionId(), "migration.transactionId");
        optUuid(m.tokSourceProcessId(), "migration.tokSourceProcessId");
        optUuid(m.tokDestProcessId(), "migration.tokDestProcessId");
        optUuid(m.tokNonce(), "migration.tokNonce");
        optUuid(m.snapAuthorityBubbleId(), "migration.snapAuthorityBubbleId");
        optUuid(m.sourceId(), "migration.sourceId");
        optUuid(m.destId(), "migration.destId");
        optUuid(m.destProcessId(), "migration.destProcessId");
        optFinite(m.snapPosX(), "migration.snapPosX");
        optFinite(m.snapPosY(), "migration.snapPosY");
        optFinite(m.snapPosZ(), "migration.snapPosZ");
    }

    private static void require(boolean present, String field) throws VonWireException {
        if (!present) {
            throw new VonWireException("missing required field " + field);
        }
    }

    private static void uuid(String value, String field) throws VonWireException {
        if (value == null) {
            throw new VonWireException("missing required field " + field);
        }
        try {
            UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new VonWireException(field + " is not a UUID", e);
        }
    }

    private static void optUuid(String value, String field) throws VonWireException {
        if (value != null) {
            uuid(value, field);
        }
    }

    private static void finite(double value, String field) throws VonWireException {
        if (!Double.isFinite(value)) {
            throw new VonWireException(field + " is not finite");
        }
    }

    private static void optFinite(Double value, String field) throws VonWireException {
        if (value != null) {
            finite(value, field);
        }
    }
}
