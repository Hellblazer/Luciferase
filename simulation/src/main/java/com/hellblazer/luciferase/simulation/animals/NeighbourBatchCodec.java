/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.animals;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.luciferase.lucien.animals.proto.AnswerRecord;
import com.hellblazer.luciferase.lucien.animals.proto.GhostColumns;
import com.hellblazer.luciferase.lucien.animals.proto.IdColumn;
import com.hellblazer.luciferase.lucien.animals.proto.NeighbourBatchRecord;
import com.hellblazer.luciferase.lucien.animals.proto.StrikeRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.ghost.GhostRecord;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/** The wire form of {@code animals.proto}. */
public final class NeighbourBatchCodec {

    /** A node drops a batch of another format: what it can't read it can't act on. */
    public static final int FORMAT = 1;

    private static final int FROZEN      = 1;
    private static final int LEFT        = 2;
    private static final int TYPE_SHIFT  = 2;
    private static final int UUID_BYTES  = 16;
    private static final int UUID_LENGTH = 36;

    private NeighbourBatchCodec() {
    }

    public static byte[] encode(NeighbourBatch batch) {
        var record = NeighbourBatchRecord.newBuilder()
                                         .setFormat(FORMAT)
                                         .setRun(batch.run())
                                         .setTick(batch.tick())
                                         .setSlack(batch.slack())
                                         .setGhosts(ghosts(batch))
                                         .setEaten(ids(batch.eaten()));
        for (var strike : batch.strikes()) {
            var at = strike.at();
            record.addStrikes(StrikeRecord.newBuilder()
                                          .setNumber(strike.number())
                                          .setHunterId(strike.hunterId())
                                          .setPreyId(strike.preyId())
                                          .setX(at.x)
                                          .setY(at.y)
                                          .setZ(at.z));
        }
        for (var answer : batch.answers()) {
            record.addAnswers(
            AnswerRecord.newBuilder().setRun(answer.run()).setNumber(answer.number()).setCaught(answer.caught()));
        }
        return record.build().toByteArray();
    }

    /** @throws IllegalArgumentException the bytes are not a batch of this format */
    public static NeighbourBatch decode(byte[] bytes) {
        NeighbourBatchRecord record;
        try {
            record = NeighbourBatchRecord.parseFrom(bytes);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("not a batch of a neighbour", e);
        }
        if (record.getFormat() != FORMAT) {
            throw new IllegalArgumentException("a neighbour's batch of format " + record.getFormat());
        }
        var columns = record.getGhosts();
        var ids = ids(columns.getIds());
        int count = ids.size();
        if (columns.getPositionsCount() != 3 * count || columns.getVelocitiesCount() != 3 * count
            || columns.getMarks().size() != count) {
            throw new IllegalArgumentException(
            count + " ghosts with " + columns.getPositionsCount() + " coordinates, " + columns.getVelocitiesCount()
            + " of velocities and " + columns.getMarks().size() + " marks");
        }
        var types = columns.getTypesList().stream().map(EntityType::valueOf).toList();
        var ghosts = new ArrayList<GhostRecord>(count);
        var frozen = new HashSet<String>();
        var left = new HashSet<String>();
        for (int i = 0; i < count; i++) {
            int mark = Byte.toUnsignedInt(columns.getMarks().byteAt(i));
            int type = mark >> TYPE_SHIFT;
            if (type >= types.size()) {
                throw new IllegalArgumentException("a ghost of type " + type + " of " + types.size());
            }
            ghosts.add(new GhostRecord(ids.get(i), new Point3f(columns.getPositions(3 * i), columns.getPositions(3 * i + 1),
                                                              columns.getPositions(3 * i + 2)),
                                       new Vector3f(columns.getVelocities(3 * i), columns.getVelocities(3 * i + 1),
                                                    columns.getVelocities(3 * i + 2)), types.get(type)));
            if ((mark & FROZEN) != 0) {
                frozen.add(ids.get(i));
            }
            if ((mark & LEFT) != 0) {
                left.add(ids.get(i));
            }
        }
        var strikes = record.getStrikesList()
                            .stream()
                            .map(s -> new NeighbourBatch.Strike(s.getNumber(), s.getHunterId(), s.getPreyId(),
                                                                new Point3f(s.getX(), s.getY(), s.getZ())))
                            .toList();
        var answers = record.getAnswersList()
                            .stream()
                            .map(a -> new NeighbourBatch.Answer(a.getRun(), a.getNumber(), a.getCaught()))
                            .toList();
        return new NeighbourBatch(record.getRun(), record.getTick(), record.getSlack(), ghosts, frozen, left, strikes,
                                  answers, new HashSet<>(ids(record.getEaten())));
    }

    private static GhostColumns ghosts(NeighbourBatch batch) {
        var columns = GhostColumns.newBuilder().setIds(ids(batch.ghosts().stream().map(GhostRecord::id).toList()));
        var types = new ArrayList<EntityType>();
        var marks = new byte[batch.ghosts().size()];
        for (int i = 0; i < marks.length; i++) {
            var ghost = batch.ghosts().get(i);
            var p = ghost.position();
            var v = ghost.velocity();
            columns.addPositions(p.x).addPositions(p.y).addPositions(p.z);
            columns.addVelocities(v.x).addVelocities(v.y).addVelocities(v.z);
            int type = types.indexOf(ghost.type());
            if (type < 0) {
                type = types.size();
                types.add(ghost.type());
                columns.addTypes(ghost.type().name());
            }
            marks[i] = (byte) (type << TYPE_SHIFT | (batch.frozen().contains(ghost.id()) ? FROZEN : 0)
                               | (batch.left().contains(ghost.id()) ? LEFT : 0));
        }
        return columns.setMarks(ByteString.copyFrom(marks)).build();
    }

    private static IdColumn ids(Collection<String> ids) {
        var bytes = ByteBuffer.allocate(UUID_BYTES * ids.size());
        for (var id : ids) {
            var uuid = uuid(id);
            if (uuid == null) {
                return IdColumn.newBuilder().addAllNames(ids).build();
            }
            bytes.putLong(uuid.getMostSignificantBits()).putLong(uuid.getLeastSignificantBits());
        }
        return IdColumn.newBuilder().setUuids(ByteString.copyFrom(bytes.flip())).build();
    }

    /** @return null unless the id is exactly what the UUID is written as, so that it is read back as it was */
    private static UUID uuid(String id) {
        if (id.length() != UUID_LENGTH) {
            return null;
        }
        try {
            var uuid = UUID.fromString(id);
            return uuid.toString().equals(id) ? uuid : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static List<String> ids(IdColumn column) {
        if (column.getUuids().isEmpty()) {
            return column.getNamesList();
        }
        if (column.getNamesCount() > 0 || column.getUuids().size() % UUID_BYTES != 0) {
            throw new IllegalArgumentException(
            column.getUuids().size() + " bytes of ids and " + column.getNamesCount() + " names");
        }
        var bytes = column.getUuids().asReadOnlyByteBuffer();
        var ids = new ArrayList<String>(bytes.remaining() / UUID_BYTES);
        while (bytes.hasRemaining()) {
            ids.add(new UUID(bytes.getLong(), bytes.getLong()).toString());
        }
        return ids;
    }
}
