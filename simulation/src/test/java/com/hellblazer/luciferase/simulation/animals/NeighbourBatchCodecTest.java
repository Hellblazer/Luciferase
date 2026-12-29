/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.animals;

import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.luciferase.lucien.animals.proto.NeighbourBatchRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.ghost.GhostRecord;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NeighbourBatchCodecTest {

    private final Random random = new Random(42);

    private String uuid() {
        return new UUID(random.nextLong(), random.nextLong()).toString();
    }

    private GhostRecord ghost(String id, EntityType type) {
        return new GhostRecord(id, new Point3f(random.nextFloat() * 1024, random.nextFloat() * 1024, random.nextFloat()),
                               new Vector3f(-random.nextFloat(), random.nextFloat() * 90, 0), type);
    }

    private static NeighbourBatch ofGhosts(List<GhostRecord> ghosts) {
        return new NeighbourBatch(1, 1, 0, ghosts, Set.of(), Set.of(), List.of(), List.of(), Set.of());
    }

    @Test
    void whatIsReadIsWhatWasWritten() {
        var a = ghost(uuid(), EntityType.PREY);
        var b = ghost(uuid(), EntityType.PREDATOR);
        var c = ghost(uuid(), EntityType.PREY);
        var batch = new NeighbourBatch(Long.MIN_VALUE + 3, 77, 12.5, List.of(a, b, c), Set.of(b.id(), c.id()),
                                       Set.of(c.id()),
                                       List.of(new NeighbourBatch.Strike(9, uuid(), "a prey", new Point3f(1, 2.5f, -3))),
                                       List.of(new NeighbourBatch.Answer(-4, 5, true), new NeighbourBatch.Answer(6, 0, false)),
                                       Set.of(uuid(), uuid()));
        assertEquals(batch, NeighbourBatchCodec.decode(NeighbourBatchCodec.encode(batch)));
    }

    @Test
    void anEmptyBatchIsRead() {
        var batch = ofGhosts(List.of());
        assertEquals(batch, NeighbourBatchCodec.decode(NeighbourBatchCodec.encode(batch)));
    }

    @Test
    void idsThatAreNotUuidsAsTheyAreWrittenAreKeptAsTheyAre() {
        var upper = uuid().toUpperCase();
        for (var odd : List.of("node-3-17", upper, "", "0-0-0-0-0")) {
            var batch = ofGhosts(List.of(ghost(uuid(), EntityType.PREY), ghost(odd, EntityType.PREDATOR)));
            assertEquals(batch, NeighbourBatchCodec.decode(NeighbourBatchCodec.encode(batch)), odd);
        }
    }

    @Test
    void aGhostTakes41Bytes() {
        var ghosts = new ArrayList<GhostRecord>();
        for (int i = 0; i < 1000; i++) {
            ghosts.add(ghost(uuid(), i % 10 == 0 ? EntityType.PREDATOR : EntityType.PREY));
        }
        int size = NeighbourBatchCodec.encode(ofGhosts(ghosts)).length;
        assertTrue(size >= 41_000 && size < 41_100, "size " + size);
    }

    @Test
    void whatIsNoBatchIsRefused() {
        var good = NeighbourBatchRecord.parser();
        assertThrows(IllegalArgumentException.class, () -> NeighbourBatchCodec.decode(new byte[] { 1, 2, 3 }));
        var one = NeighbourBatchCodec.encode(ofGhosts(List.of(ghost(uuid(), EntityType.PREY))));
        for (var spoil : List.<Consumer<NeighbourBatchRecord.Builder>>of(
        r -> r.setFormat(2),
        r -> r.getGhostsBuilder().clearMarks(),
        r -> r.getGhostsBuilder().addPositions(1),
        r -> r.getGhostsBuilder().clearVelocities(),
        r -> r.getGhostsBuilder().setPositions(0, Float.NaN),
        r -> r.getGhostsBuilder().clearTypes(),
        r -> r.getGhostsBuilder().setTypes(0, "UNICORN"),
        r -> r.getGhostsBuilder().getIdsBuilder().addNames("another"),
        r -> r.setSlack(Double.NaN))) {
            NeighbourBatchRecord.Builder record;
            try {
                record = good.parseFrom(one).toBuilder();
            } catch (InvalidProtocolBufferException e) {
                throw new AssertionError(e);
            }
            spoil.accept(record);
            var bytes = record.build().toByteArray();
            assertThrows(IllegalArgumentException.class, () -> NeighbourBatchCodec.decode(bytes));
        }
    }
}
