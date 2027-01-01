/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.luciferase.lucien.ownership.proto.NodeMessageRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

import static com.hellblazer.luciferase.simulation.consensus.ownership.DirectHarness.WORLD;
import static com.hellblazer.luciferase.simulation.consensus.ownership.DirectHarness.state;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The bytes of what only a direct world sends and keeps. */
@Timeout(60)
class DirectHandoverCodecTest {

    private static final UUID A = DirectHarness.region(0);
    private static final UUID B = DirectHarness.region(1);

    private static HandoverRecords records() {
        var owed = new TreeMap<Crossing, HandoverRecords.Owed>(Map.of(
        new Crossing("a", 2), new HandoverRecords.Owed(B, 1, state("one"), false),
        new Crossing("b", 1), new HandoverRecords.Owed(B, 2, null, true)));
        var accepted = new TreeMap<Crossing, HandoverRecords.Accepted>(
        Map.of(new Crossing("c", 3), new HandoverRecords.Accepted(B, 4, 9)));
        var got = new TreeMap<UUID, Slots>(Map.of(B, new Slots(4, 2, new TreeSet<>(Set.of(5L, 9L)))));
        var given = new TreeMap<UUID, Long>(Map.of(B, 2L));
        return new HandoverRecords(owed, accepted, got, given, new TreeSet<>(Set.of("c")));
    }

    private static RegionState region(HandoverRecords records) {
        return new RegionState(A, 2, List.of(new RegionState.Resident("c", 3, state("three"), false)), records);
    }

    private static Backup backup(RegionState region) {
        var node = World.digest("A");
        return new Backup(node, 7, new BackupName(3, 11), List.of(region), List.of(), List.of(), Map.of());
    }

    private static List<NodeMessage> directMessages() {
        var node = World.digest("A");
        var handover = new Handover(A, 2, B, 1, new Crossing("a", 2), state("one"), false);
        var summary = new Summary(new BaseName(node, 7, new BackupName(3, 11)), A, 2, B, 2, new TreeSet<>(Set.of(1L)),
                                  new TreeSet<>(Set.of(new Crossing("a", 2))), new Slots(4, 1, new TreeSet<>()),
                                  new TreeSet<>(Set.of(new Crossing("c", 3))));
        var without = new Summary(new BaseName(node, 7, new BackupName(3, 11)), A, 2, B, 0, new TreeSet<>(),
                                  new TreeSet<>(), null, new TreeSet<>());
        var messages = new ArrayList<NodeMessage>();
        messages.add(new Handovers(List.of(handover, new Handover(A, 2, B, 2, new Crossing("b", 1), null, true))));
        messages.add(new Summaries(List.of(summary, without), new TreeSet<>(Set.of(B))));
        messages.add(backup(region(records())));
        messages.add(new RegionGiven(7, region(records())));
        messages.add(new BackupAnswer(new BackupAsk(node, 7, new BackupName(3, 11)), backup(region(records())), 5));
        return messages;
    }

    @Test
    void whatADirectWorldSendsReadsBackAsItWas() {
        for (var message : directMessages()) {
            assertEquals(message, OwnershipCodec.decodeMessage(OwnershipCodec.encodeMessage(message, WORLD), WORLD));
        }
    }

    @Test
    void aWorldThatMovesEntitiesThroughTheLogHasNoneOfIt() {
        for (var message : directMessages()) {
            refused(() -> OwnershipCodec.encodeMessage(message));
        }
    }

    @Test
    void norDoesItReadIt() throws InvalidProtocolBufferException {
        for (var message : directMessages()) {
            var record = NodeMessageRecord.parseFrom(OwnershipCodec.encodeMessage(message, WORLD));
            var logged = record.toBuilder().setFormat(Batch.FORMAT).clearWorld().build().toByteArray();
            refused(() -> OwnershipCodec.decodeMessage(logged));
        }
    }

    @Test
    void aRegionWithNothingOfHandoversHasNoRecordOfThem() throws InvalidProtocolBufferException {
        var bytes = OwnershipCodec.encodeMessage(new RegionGiven(7, region(HandoverRecords.NONE)));
        var sent = NodeMessageRecord.parseFrom(bytes).getGiven().getState();
        assertEquals(false, sent.hasHandovers());
    }

    @Test
    void anEntryThatIsThereTwiceIsRefused() throws InvalidProtocolBufferException {
        var record = NodeMessageRecord.parseFrom(
        OwnershipCodec.encodeMessage(new RegionGiven(7, region(records())), WORLD));
        var handovers = record.getGiven().getState().getHandovers();
        var twice = List.of(handovers.toBuilder().addOwed(handovers.getOwed(0)).build(),
                            handovers.toBuilder().addAccepted(handovers.getAccepted(0)).build(),
                            handovers.toBuilder().addGot(handovers.getGot(0)).build(),
                            handovers.toBuilder().addGiven(handovers.getGiven(0)).build(),
                            handovers.toBuilder().addDied(handovers.getDied(0)).build(),
                            handovers.toBuilder()
                                     .setGot(0, handovers.getGot(0)
                                                         .toBuilder()
                                                         .setSlots(handovers.getGot(0)
                                                                            .getSlots()
                                                                            .toBuilder()
                                                                            .addBeyond(5)))
                                     .build());
        for (var doubled : twice) {
            var given = record.getGiven();
            var bytes = record.toBuilder()
                              .setGiven(given.toBuilder()
                                             .setState(given.getState().toBuilder().setHandovers(doubled)))
                              .build()
                              .toByteArray();
            refused(() -> OwnershipCodec.decodeMessage(bytes, WORLD));
        }
    }

    private static void refused(Executable what) {
        assertThrows(IllegalArgumentException.class, what);
    }
}
