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
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.Point3f;
import com.hellblazer.luciferase.lucien.von.proto.VonBubbleBounds;
import com.hellblazer.luciferase.lucien.von.proto.VonEnvelope;
import com.hellblazer.luciferase.lucien.von.proto.VonGhostData;
import com.hellblazer.luciferase.lucien.von.proto.VonGhostList;
import com.hellblazer.luciferase.lucien.von.proto.VonMessage;
import com.hellblazer.luciferase.lucien.von.proto.VonMigrationMessage;
import com.hellblazer.luciferase.lucien.von.proto.VonNeighborInfo;
import com.hellblazer.luciferase.lucien.von.proto.VonNeighborList;
import com.hellblazer.luciferase.simulation.von.MessageConverter;
import com.hellblazer.luciferase.simulation.von.TransportBubbleBounds;
import com.hellblazer.luciferase.simulation.von.TransportGhostData;
import com.hellblazer.luciferase.simulation.von.TransportMigrationMessage;
import com.hellblazer.luciferase.simulation.von.TransportNeighborInfo;
import com.hellblazer.luciferase.simulation.von.TransportVonMessage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.UUID;

/**
 * The one place that converts between the protobuf wire messages ({@code lucien/von.proto}) and the
 * {@code Transport*} records, and the one place a frame is accepted (RDR-004 Direction B, Luciferase-irh).
 * <p>
 * Both directions run the same validation, so a message that would be rejected on receipt is refused on
 * send. A message is accepted only if everything {@link MessageConverter#fromTransport} later parses or
 * requires is present and valid:
 * <ul>
 *   <li>{@code type} is one of {@link MessageConverter#TYPES}; a migration {@code subtype} is one of
 *       {@link MessageConverter#MIGRATION_SUBTYPES}; a {@code Migration} message carries its payload;</li>
 *   <li>required fields are present: {@code type}, {@code sourceBubbleId}, {@code targetBubbleId} of a
 *       message; position and velocity of a ghost; {@code nodeId} of a neighbor; {@code subtype} and
 *       {@code transactionId} of a migration message; {@code queryId} and {@code entityId} (the query type
 *       or response data) of a Query and a QueryResponse;</li>
 *   <li>every id that {@code MessageConverter} parses with {@link UUID#fromString(String)} is a UUID: the
 *       message ids, {@code queryId}, the neighbor id, and each migration id (the {@code tok*} and
 *       {@code snap*} group ids, {@code sourceId}, {@code destId}, {@code destProcessId});</li>
 *   <li>every double the code downstream uses as a coordinate is finite, and the snapshot position is all
 *       three coordinates or none;</li>
 *   <li>a ghost's entity id, tree id and content class, and a migration's entity ids, are at most
 *       {@link #MAX_ID_CHARS} characters; a ghost's content value and a migration's snapshot content are at most
 *       {@link #MAX_CONTENT_CHARS}; a migration's reason is at most {@link #MAX_REASON_CHARS}; and the
 *       message-level {@code entityId}, which carries a Query's type and a QueryResponse's data, is at most
 *       {@link #MAX_MESSAGE_TEXT_CHARS}. No other string is free text: the rest are UUIDs, or names from a closed
 *       set;</li>
 *   <li>the ghost list and the neighbor list stay within {@link #MAX_GHOSTS} and {@link #MAX_NEIGHBORS}
 *       (checked before any entry is converted);</li>
 *   <li>bounds have a tree level in {@code 0..MAX_REFINEMENT_LEVEL} (checked on the 32-bit wire value, before
 *       any narrowing to a byte), {@code rdgMin <= rdgMax} on each axis, and a key that is the TM index of a
 *       real tetrahedron: decoding it and encoding the tetrahedron again gives the same bits.</li>
 * </ul>
 * As a last check the converter builds the domain message with {@code MessageConverter.fromTransport} and
 * refuses the frame if that throws, so a frame the handler cannot convert never reaches it.
 * <p>
 * A ghost with a non-finite position or velocity is dropped, not the message, matching how the receiving
 * bubble isolates bad ghosts (Luciferase-8kgil). One counter is shared by send and receive: the first message
 * that drops a ghost in either direction, then every {@link #DROP_WARN_EVERY}th such message, logs a WARN
 * naming the first dropped entity id.
 * <p>
 * Anything else that fails is a {@link VonWireException}; no input makes the converter throw a runtime
 * exception (a final guard turns any that escapes into a {@code VonWireException}). Messages of the
 * exception name the field and never contain a string taken from the frame (see {@link VonWireException}).
 * The only state is the counter that rate-limits the dropped-ghost warning.
 *
 * @author hal.hildebrand
 */
public final class VonWireConverter {

    private static final Logger log = LoggerFactory.getLogger(VonWireConverter.class);

    /** Most ghosts one message may carry. */
    public static final int MAX_GHOSTS = 1024;
    /** Most neighbors one message may carry. */
    public static final int MAX_NEIGHBORS = 1024;
    /**
     * Longest id-like string (a ghost's entity id, tree id and content class, a migration's entity ids) the
     * converter accepts, in characters. A UUID is 36; the bound keeps a hostile peer from filling a log line
     * downstream with a string that is valid on the wire.
     */
    public static final int MAX_ID_CHARS = 256;
    /**
     * Longest ghost content value or migration snapshot content, in characters. A chosen ceiling. The only
     * content the repository's own code writes is an {@code EntityType} name; any other string comes from a
     * {@code ContentCodec} the embedding application supplies.
     */
    public static final int MAX_CONTENT_CHARS = 32_768;
    /** Longest migration failure reason, in characters. A chosen ceiling; nothing in simulation/src/main sets a reason. */
    public static final int MAX_REASON_CHARS = 4_096;
    /**
     * Longest message-level {@code entityId}, in characters. It carries a Query's type (a short word) and a
     * QueryResponse's data. The rule: the cap is above the longest reply a bubble builds. A neighbors reply is
     * comma-separated UUIDs, 37 characters each, which is 37,887 characters at {@link #MAX_NEIGHBORS} neighbors
     * (a test pins this), and {@code Bubble.handleQuery} cuts the reply at {@link #MAX_NEIGHBORS} with a WARN, so
     * a bubble with more neighbors still answers. 65,536 characters are at most 192 KB as UTF-8, under
     * {@code VonWire.MAX_FRAME_BYTES}.
     */
    public static final int MAX_MESSAGE_TEXT_CHARS = 65_536;
    /** One WARN for the first message that drops a ghost, then one for every this-many such messages. */
    static final int DROP_WARN_EVERY = 100;

    private static final java.util.concurrent.atomic.AtomicLong DROPPING_MESSAGES =
    new java.util.concurrent.atomic.AtomicLong();

    /** Test hook: start the drop-warning counter again. */
    static void resetDropWarnings() {
        DROPPING_MESSAGES.set(0);
    }

    /**
     * Log that ghosts with a non-finite number were dropped from one message. The first message that drops
     * anything is logged, and then every {@link #DROP_WARN_EVERY}th, so a ghost that stays NaN does not log at
     * tick rate. The line names the first dropped entity id, cut by {@link LogText#bounded}.
     */
    private static void warnDropped(int dropped, int total, String firstEntityId, String direction) {
        long messages = DROPPING_MESSAGES.incrementAndGet();
        if (messages == 1 || messages % DROP_WARN_EVERY == 0) {
            log.warn("Dropped {} of {} ghosts with a non-finite position or velocity from an {} message "
                     + "(first entityId={}; {} messages have dropped ghosts so far, logged 1 in {})",
                     dropped, total, direction, LogText.bounded(firstEntityId), messages, DROP_WARN_EVERY);
        }
    }

    private VonWireConverter() {
    }

    // ==================== record -> wire ====================

    /**
     * Encode a record as a wire envelope.
     *
     * @throws VonWireException if the record fails validation
     */
    public static VonEnvelope toProto(TransportVonMessage msg) throws VonWireException {
        try {
            return encode(msg);
        } catch (VonWireException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new VonWireException(VonWireException.Kind.INVALID_FIELD,
                                       "message cannot be encoded: " + e.getClass().getSimpleName(), e);
        }
    }

    private static VonEnvelope encode(TransportVonMessage msg) throws VonWireException {
        if (msg == null) {
            throw invalid("message is null");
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
            int dropped = 0;
            String firstDropped = null;
            for (var g : msg.ghosts()) {
                if (finiteGhost(g)) {
                    list.addItems(toProto(g));
                } else if (dropped++ == 0) {
                    firstDropped = g.entityId();
                }
            }
            if (dropped > 0) {
                warnDropped(dropped, msg.ghosts().size(), firstDropped, "outgoing");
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
        try {
            return decode(env);
        } catch (VonWireException e) {
            throw e;
        } catch (RuntimeException e) {
            // No cause: a runtime exception raised while reading a peer's frame can quote the frame's text.
            throw new VonWireException(VonWireException.Kind.INVALID_FIELD,
                                       "envelope cannot be decoded: " + e.getClass().getSimpleName());
        }
    }

    private static TransportVonMessage decode(VonEnvelope env) throws VonWireException {
        if (env == null) {
            throw invalid("envelope is null");
        }
        if (env.getBodyCase() != VonEnvelope.BodyCase.VON_MESSAGE) {
            throw new VonWireException(VonWireException.Kind.UNKNOWN_KIND, "unset or unknown message kind");
        }
        var m = env.getVonMessage();
        require(m.hasType(), "type");
        require(m.hasSourceBubbleId(), "sourceBubbleId");
        require(m.hasTargetBubbleId(), "targetBubbleId");

        java.util.List<TransportGhostData> ghosts = null;
        if (m.hasGhosts()) {
            var items = m.getGhosts().getItemsList();
            if (items.size() > MAX_GHOSTS) {
                throw limit("ghost list", MAX_GHOSTS);
            }
            ghosts = new ArrayList<>(items.size());
            int dropped = 0;
            String firstDropped = null;
            for (var g : items) {
                var ghost = fromProto(g);
                if (finiteGhost(ghost)) {
                    ghosts.add(ghost);
                } else if (dropped++ == 0) {
                    firstDropped = ghost.entityId();
                }
            }
            if (dropped > 0) {
                warnDropped(dropped, items.size(), firstDropped, "incoming");
            }
        }
        java.util.List<TransportNeighborInfo> neighbors = null;
        if (m.hasNeighbors()) {
            var items = m.getNeighbors().getItemsList();
            if (items.size() > MAX_NEIGHBORS) {
                throw limit("neighbor list", MAX_NEIGHBORS);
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
        // Checked on the int32 before the byte cast: 261 would otherwise wrap to a valid level 5.
        if (bb.getLevel() < 0 || bb.getLevel() > MortonCurve.MAX_REFINEMENT_LEVEL) {
            throw invalid("bounds.level is outside 0.." + MortonCurve.MAX_REFINEMENT_LEVEL);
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
        if (!MessageConverter.TYPES.contains(msg.type())) {
            throw invalid("type is not a known message type");
        }
        uuid(msg.sourceBubbleId(), "sourceBubbleId");
        uuid(msg.targetBubbleId(), "targetBubbleId");
        finite(msg.posX(), "posX");
        finite(msg.posY(), "posY");
        finite(msg.posZ(), "posZ");

        textLength(msg.entityId(), "entityId", MAX_MESSAGE_TEXT_CHARS);
        boolean query = msg.type().equals("Query") || msg.type().equals("QueryResponse");
        if (query) {
            uuid(msg.queryId(), "queryId");
            if (msg.entityId() == null) {
                throw invalid("missing required field entityId");
            }
        } else {
            optUuid(msg.queryId(), "queryId");
        }

        if (msg.ghosts() != null) {
            if (msg.ghosts().size() > MAX_GHOSTS) {
                throw limit("ghost list", MAX_GHOSTS);
            }
            for (var g : msg.ghosts()) {
                if (g == null) {
                    throw invalid("ghost list holds a null entry");
                }
                textLength(g.entityId(), "ghost.entityId", MAX_ID_CHARS);
                textLength(g.sourceTreeId(), "ghost.sourceTreeId", MAX_ID_CHARS);
                textLength(g.contentClass(), "ghost.contentClass", MAX_ID_CHARS);
                textLength(g.contentValue(), "ghost.contentValue", MAX_CONTENT_CHARS);
            }
        }
        if (msg.neighbors() != null) {
            if (msg.neighbors().size() > MAX_NEIGHBORS) {
                throw limit("neighbor list", MAX_NEIGHBORS);
            }
            for (var n : msg.neighbors()) {
                if (n == null) {
                    throw invalid("neighbor list holds a null entry");
                }
                uuid(n.nodeId(), "neighbor.nodeId");
                finite(n.posX(), "neighbor.posX");
                finite(n.posY(), "neighbor.posY");
                finite(n.posZ(), "neighbor.posZ");
                validate(n.bounds());
            }
        }
        validate(msg.bounds());
        if (msg.type().equals("Migration") && msg.migration() == null) {
            throw invalid("a Migration message needs its migration payload");
        }
        if (msg.migration() != null) {
            validate(msg.migration());
        }

        // Last check: whatever MessageConverter would later parse or require must convert.
        try {
            MessageConverter.fromTransport(msg);
        } catch (RuntimeException e) {
            // No cause, for the same reason: UUID.fromString and the like put the offending string in the message.
            throw new VonWireException(VonWireException.Kind.INVALID_FIELD,
                                       "message does not convert to a domain message: " + e.getClass().getSimpleName());
        }
    }

    private static boolean finiteGhost(TransportGhostData g) {
        return Double.isFinite(g.posX()) && Double.isFinite(g.posY()) && Double.isFinite(g.posZ())
               && Double.isFinite(g.velX()) && Double.isFinite(g.velY()) && Double.isFinite(g.velZ());
    }

    private static void validate(TransportBubbleBounds bb) throws VonWireException {
        if (bb == null) {
            return;
        }
        if (bb.level() < 0 || bb.level() > MortonCurve.MAX_REFINEMENT_LEVEL) {
            throw invalid("bounds.level is outside 0.." + MortonCurve.MAX_REFINEMENT_LEVEL);
        }
        if (bb.rdgMinX() > bb.rdgMaxX() || bb.rdgMinY() > bb.rdgMaxY() || bb.rdgMinZ() > bb.rdgMaxZ()) {
            throw invalid("bounds.rdgMin is above rdgMax on an axis");
        }
        boolean canonical;
        try {
            // A valid key is the TM index of a real tetrahedron, so decoding it and encoding the tetrahedron
            // again gives the same key. Random bits, a wrong type step or stray high bits do not.
            var key = TetreeKey.create(bb.level(), bb.lowBits(), bb.highBits());
            var again = key.toTet().tmIndex();
            canonical = again.getLevel() == bb.level() && again.getLowBits() == bb.lowBits()
                        && again.getHighBits() == bb.highBits();
        } catch (RuntimeException | AssertionError e) {
            // Tet.tetrahedron asserts on a key it cannot decode when assertions are on.
            canonical = false;
        }
        if (!canonical) {
            throw invalid("bounds key is not the key of a tetrahedron at the stated level");
        }
    }

    private static void textLength(String value, String field, int max) throws VonWireException {
        if (value != null && value.length() > max) {
            throw invalid(field + " is longer than " + max + " characters");
        }
    }

    private static void validate(TransportMigrationMessage m) throws VonWireException {
        textLength(m.tokEntityId(), "migration.tokEntityId", MAX_ID_CHARS);
        textLength(m.snapEntityId(), "migration.snapEntityId", MAX_ID_CHARS);
        textLength(m.snapContent(), "migration.snapContent", MAX_CONTENT_CHARS);
        textLength(m.reason(), "migration.reason", MAX_REASON_CHARS);
        if (m.subtype() == null) {
            throw invalid("missing required field migration.subtype");
        }
        if (!MessageConverter.MIGRATION_SUBTYPES.contains(m.subtype())) {
            throw invalid("migration.subtype is not a known subtype");
        }
        uuid(m.transactionId(), "migration.transactionId");
        optUuid(m.tokSourceProcessId(), "migration.tokSourceProcessId");
        optUuid(m.tokDestProcessId(), "migration.tokDestProcessId");
        optUuid(m.tokNonce(), "migration.tokNonce");
        optUuid(m.snapAuthorityBubbleId(), "migration.snapAuthorityBubbleId");
        optUuid(m.sourceId(), "migration.sourceId");
        optUuid(m.destId(), "migration.destId");
        optUuid(m.destProcessId(), "migration.destProcessId");
        int pos = (m.snapPosX() != null ? 1 : 0) + (m.snapPosY() != null ? 1 : 0) + (m.snapPosZ() != null ? 1 : 0);
        if (pos != 0 && pos != 3) {
            throw invalid("migration.snapPos must be all three coordinates or none");
        }
        optFinite(m.snapPosX(), "migration.snapPosX");
        optFinite(m.snapPosY(), "migration.snapPosY");
        optFinite(m.snapPosZ(), "migration.snapPosZ");
    }

    private static VonWireException invalid(String message) {
        return new VonWireException(VonWireException.Kind.INVALID_FIELD, message);
    }

    private static VonWireException limit(String what, int max) {
        return new VonWireException(VonWireException.Kind.LIST_LIMIT, what + " has more than " + max + " entries");
    }

    private static void require(boolean present, String field) throws VonWireException {
        if (!present) {
            throw invalid("missing required field " + field);
        }
    }

    private static void uuid(String value, String field) throws VonWireException {
        if (value == null) {
            throw invalid("missing required field " + field);
        }
        try {
            UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            // No cause: UUID.fromString's message quotes the string.
            throw new VonWireException(VonWireException.Kind.INVALID_FIELD, field + " is not a UUID");
        }
    }

    private static void optUuid(String value, String field) throws VonWireException {
        if (value != null) {
            uuid(value, field);
        }
    }

    private static void finite(double value, String field) throws VonWireException {
        if (!Double.isFinite(value)) {
            throw invalid(field + " is not finite");
        }
    }

    private static void optFinite(Double value, String field) throws VonWireException {
        if (value != null) {
            finite(value, field);
        }
    }
}
