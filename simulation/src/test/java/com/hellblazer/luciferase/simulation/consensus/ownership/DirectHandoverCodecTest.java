/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.luciferase.lucien.ownership.proto.NodeMessageRecord;
import com.hellblazer.luciferase.lucien.ownership.proto.ReportRecord;
import com.hellblazer.luciferase.lucien.ownership.proto.SlotRunRecord;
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
        var got = new TreeMap<UUID, Slots>(Map.of(B, new Slots(4, 2, new TreeMap<>(Map.of(5L, 5L, 9L, 12L)))));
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
                                  new TreeSet<>(Set.of(new Crossing("a", 2))), new Slots(4, 1, new TreeMap<>()),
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
    void aHandoverWithAPartMissingIsRefused() throws InvalidProtocolBufferException {
        var handover = new Handover(A, 2, B, 1, new Crossing("a", 2), state("one"), false);
        var record = NodeMessageRecord.parseFrom(
        OwnershipCodec.encodeMessage(new Handovers(List.of(handover)), WORLD));
        var whole = record.getHandovers().getHandovers(0);
        for (var without : List.of(whole.toBuilder().clearFrom(), whole.toBuilder().clearTo(),
                                   whole.toBuilder().clearCrossing())) {
            var bytes = record.toBuilder()
                              .setHandovers(record.getHandovers().toBuilder().setHandovers(0, without))
                              .build()
                              .toByteArray();
            refused(() -> OwnershipCodec.decodeMessage(bytes, WORLD));
        }
    }

    @Test
    void aSummaryWithAPartMissingIsRefused() throws InvalidProtocolBufferException {
        var summary = new Summary(new BaseName(World.digest("A"), 7, new BackupName(3, 11)), A, 2, B, 0,
                                  new TreeSet<>(), new TreeSet<>(), null, new TreeSet<>());
        var record = NodeMessageRecord.parseFrom(
        OwnershipCodec.encodeMessage(new Summaries(List.of(summary), new TreeSet<>()), WORLD));
        var whole = record.getSummaries().getSummaries(0);
        for (var without : List.of(whole.toBuilder().clearNode(), whole.toBuilder().clearName(),
                                   whole.toBuilder().clearFrom(), whole.toBuilder().clearTo())) {
            var bytes = record.toBuilder()
                              .setSummaries(record.getSummaries().toBuilder().setSummaries(0, without))
                              .build()
                              .toByteArray();
            refused(() -> OwnershipCodec.decodeMessage(bytes, WORLD));
        }
    }

    /** A report of B's for A, with an arrival of what came from A, and in the record that is sent. */
    private static NodeMessageRecord reportRecord() throws InvalidProtocolBufferException {
        var report = new Report(B, 7, 2, A, 3, 0, 1,
                                List.of(new Report.Arrived(new Crossing("a", 2), false, state("one"), false)),
                                new TreeSet<>(Set.of(new Crossing("a", 2))));
        return NodeMessageRecord.parseFrom(OwnershipCodec.encodeMessage(new Reports(List.of(report)), WORLD));
    }

    /** Refused, and for this reason. */
    private static void refusedReport(NodeMessageRecord record, ReportRecord report, String why) {
        var bytes = record.toBuilder()
                          .setReports(record.getReports().toBuilder().setReports(0, report))
                          .build()
                          .toByteArray();
        assertEquals(why, assertThrows(IllegalArgumentException.class,
                                       () -> OwnershipCodec.decodeMessage(bytes, WORLD)).getMessage());
    }

    @Test
    void anArrivalOfAReportWithoutItsCrossingIsRefused() throws InvalidProtocolBufferException {
        var record = reportRecord();
        var whole = record.getReports().getReports(0);
        refusedReport(record, whole.toBuilder()
                                   .setArrivals(0, whole.getArrivals(0).toBuilder().clearCrossing())
                                   .build(), "an arrival without its crossing");
    }

    @Test
    void aReportWithoutItsRegionsIsRefused() throws InvalidProtocolBufferException {
        var record = reportRecord();
        var whole = record.getReports().getReports(0);
        for (var without : List.of(whole.toBuilder().clearFrom(), whole.toBuilder().clearTo())) {
            refusedReport(record, without.build(), "a report with a part missing");
        }
    }

    @Test
    void aReportThatListsACrossingTwiceIsRefused() throws InvalidProtocolBufferException {
        var record = reportRecord();
        var whole = record.getReports().getReports(0);
        refusedReport(record, whole.toBuilder().addAccepted(whole.getAccepted(0)).build(),
                      "a crossing that a report lists twice");
    }

    @Test
    void anEntryOfTheRecordsWithAPartMissingIsRefused() throws InvalidProtocolBufferException {
        var record = NodeMessageRecord.parseFrom(
        OwnershipCodec.encodeMessage(new RegionGiven(7, region(records())), WORLD));
        var whole = record.getGiven().getState().getHandovers();
        var wrong = List.of(
        whole.toBuilder().setOwed(0, whole.getOwed(0).toBuilder().clearTo()),
        whole.toBuilder().setOwed(0, whole.getOwed(0).toBuilder().clearCrossing()),
        whole.toBuilder().setAccepted(0, whole.getAccepted(0).toBuilder().clearFrom()),
        whole.toBuilder().setAccepted(0, whole.getAccepted(0).toBuilder().clearCrossing()),
        whole.toBuilder().setGot(0, whole.getGot(0).toBuilder().clearFrom()),
        whole.toBuilder().setGot(0, whole.getGot(0).toBuilder().clearSlots()),
        whole.toBuilder().setGiven(0, whole.getGiven(0).toBuilder().clearTo()));
        for (var without : wrong) {
            var given = record.getGiven();
            var bytes = record.toBuilder()
                              .setGiven(given.toBuilder().setState(given.getState().toBuilder().setHandovers(without)))
                              .build()
                              .toByteArray();
            refused(() -> OwnershipCodec.decodeMessage(bytes, WORLD));
        }
    }

    @Test
    void aWorldThatMovesEntitiesThroughTheLogHasNoRecordsOfARegionGivenEither() {
        var node = World.digest("A");
        var backup = new Backup(node, 7, new BackupName(3, 11), List.of(), List.of(region(records())), List.of(),
                                Map.of());
        refused(() -> OwnershipCodec.encodeMessage(backup));
    }

    @Test
    void aSummaryWhoseNumbersCannotBeHonestIsRefused() throws InvalidProtocolBufferException {
        var image = new BaseName(World.digest("A"), 7, new BackupName(3, 11));
        var summary = new Summary(image, A, 2, B, 3, new TreeSet<>(Set.of(1L, 3L)),
                                  new TreeSet<>(Set.of(new Crossing("a", 2), new Crossing("b", 1))), null,
                                  new TreeSet<>());
        var record = NodeMessageRecord.parseFrom(
        OwnershipCodec.encodeMessage(new Summaries(List.of(summary), new TreeSet<>()), WORLD));
        var whole = record.getSummaries().getSummaries(0);
        var nothing = whole.toBuilder().clearOwedSlots().clearOwed();
        var wrong = List.of(
        nothing.clone().setGiven(-1),                                        // above what a count can be
        whole.toBuilder().setOwedSlots(0, 0),                                // slots are given from 1 on
        whole.toBuilder().setOwedSlots(1, 4),                                // not given
        whole.toBuilder().setOwedSlots(0, -1),
        whole.toBuilder().addOwedSlots(2),                                   // a slot without a handover
        whole.toBuilder().addOwed(whole.getOwed(0).toBuilder().setNumber(9)), // a handover without a slot
        whole.toBuilder().setOwedSlots(1, 1),                                // a slot twice
        whole.toBuilder().setOwed(1, whole.getOwed(0)),                      // a handover twice
        // Twice, and counted once they would be one for one: only the count of the records tells.
        whole.toBuilder().setOwedSlots(0, 1).setOwedSlots(1, 1).removeOwed(1),
        whole.toBuilder().setOwed(1, whole.getOwed(0)).clearOwedSlots().addOwedSlots(1));
        for (var changed : wrong) {
            var bytes = record.toBuilder()
                              .setSummaries(record.getSummaries().toBuilder().setSummaries(0, changed))
                              .build()
                              .toByteArray();
            refused(() -> OwnershipCodec.decodeMessage(bytes, WORLD));
        }
        var honest = record.toBuilder()
                           .setSummaries(record.getSummaries().toBuilder().setSummaries(0, nothing))
                           .build()
                           .toByteArray();
        OwnershipCodec.decodeMessage(honest, WORLD);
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
                                                                            .addBeyond(run(5, 5))))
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

    private static SlotRunRecord run(long first, long last) {
        return SlotRunRecord.newBuilder().setFirst(first).setLast(last).build();
    }

    /** What is done with is said in one way only: as far as it goes in a row, and then runs with a gap before each. */
    @Test
    void runsOfSlotsThatAreNotApartAreRefused() throws InvalidProtocolBufferException {
        var record = NodeMessageRecord.parseFrom(
        OwnershipCodec.encodeMessage(new RegionGiven(7, region(records())), WORLD));
        var given = record.getGiven();
        var handovers = given.getState().getHandovers();
        var slots = handovers.getGot(0).getSlots(); // up to 2
        var wrong = List.of(List.of(run(3, 3)),                    // next to what is done up to there
                            List.of(run(2, 5)),                    // from within it
                            List.of(run(5, 4)),                    // ends before it starts
                            List.of(run(5, 8), run(9, 12)),        // next to each other
                            List.of(run(5, 9), run(9, 12)),        // overlapping
                            List.of(run(9, 12), run(5, 5)),        // out of order
                            List.of(run(-1, -1)));                 // above what a slot can be
        for (var runs : wrong) {
            var got = handovers.getGot(0).toBuilder().setSlots(slots.toBuilder().clearBeyond().addAllBeyond(runs));
            var bytes = record.toBuilder()
                              .setGiven(given.toBuilder()
                                             .setState(given.getState()
                                                            .toBuilder()
                                                            .setHandovers(handovers.toBuilder().setGot(0, got))))
                              .build()
                              .toByteArray();
            refused(() -> OwnershipCodec.decodeMessage(bytes, WORLD));
        }
        var below = handovers.getGot(0).toBuilder().setSlots(slots.toBuilder().clearBeyond().setUpTo(-1));
        var bytes = record.toBuilder()
                          .setGiven(given.toBuilder()
                                         .setState(given.getState()
                                                        .toBuilder()
                                                        .setHandovers(handovers.toBuilder().setGot(0, below))))
                          .build()
                          .toByteArray();
        refused(() -> OwnershipCodec.decodeMessage(bytes, WORLD));
    }

    private static void refused(Executable what) {
        assertThrows(IllegalArgumentException.class, what);
    }
}
