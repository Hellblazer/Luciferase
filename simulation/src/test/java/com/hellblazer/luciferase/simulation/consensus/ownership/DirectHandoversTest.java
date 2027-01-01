/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.luciferase.simulation.entity.EntityIdentifiers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.IntStream;

import static com.hellblazer.luciferase.simulation.consensus.ownership.DirectHarness.WORLD;
import static com.hellblazer.luciferase.simulation.consensus.ownership.DirectHarness.region;
import static com.hellblazer.luciferase.simulation.consensus.ownership.DirectHarness.state;
import static com.hellblazer.luciferase.simulation.consensus.ownership.RegionHandovers.Outcome.ACCEPTED;
import static com.hellblazer.luciferase.simulation.consensus.ownership.RegionHandovers.Outcome.CONFLICT;
import static com.hellblazer.luciferase.simulation.consensus.ownership.RegionHandovers.Outcome.KNOWN;
import static com.hellblazer.luciferase.simulation.consensus.ownership.RegionHandovers.Outcome.REFUSED;
import static com.hellblazer.luciferase.simulation.consensus.ownership.RegionHandovers.Refused;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Direct handover between the regions of a direct world, without failures of the nodes that hand over (RDR-027, "Direct
 * handover"). The courses with a takeover, and the reports, are for a later increment.
 */
@Timeout(60)
class DirectHandoversTest {

    /** Three nodes with two regions each: 0 and 1 on node 0, 2 and 3 on node 1, 4 and 5 on node 2. */
    private static final UUID A0 = region(0);
    private static final UUID A1 = region(1);
    private static final UUID B0 = region(2);
    private static final UUID B1 = region(3);
    private static final UUID C0 = region(4);

    private static DirectHarness world() {
        var h = new DirectHarness(3, 2);
        h.backupAll();
        return h;
    }

    private static long epoch(DirectHarness h, UUID region) {
        return h.head().placement().hosting(region).orElseThrow().epoch();
    }

    private static HandoverRecords records(DirectHarness h, UUID region) {
        return h.host(region).handovers().records(region);
    }

    private static int owed(DirectHarness h, UUID region) {
        return records(h, region).owed().size();
    }

    // One message has only so much room.

    /** Three nodes with four regions each, with messages that hold little. */
    private static DirectHarness small(int messageLimit) {
        var h = new DirectHarness(3, 4, RegionHandovers.OWED_BYTES, messageLimit);
        h.backupAll();
        return h;
    }

    private static int length(Backups.Send send) {
        return OwnershipCodec.encodeMessage(send.message(), DirectHarness.WORLD).length;
    }

    /** One entity from each region of node 0 to each region of node 1, accepted and in a backup of node 1's. */
    private static void crossAll(DirectHarness h, String content) {
        for (int from = 0; from < 4; from++) {
            for (int to = 4; to < 8; to++) {
                h.born(region(from), "e" + from + to, content);
                go(h, region(from), "e" + from + to, region(to));
            }
        }
    }

    /**
     * What is owed to one node goes in as many messages as its size asks for, none over the limit. One handover that no
     * message holds is left out, and the others go.
     */
    @Test
    void handoversAreSplitByTheSizeOfAMessage() {
        var h = small(600);
        crossAll(h, "c");
        h.born(A0, "big", "x".repeat(1000));
        go(h, A0, "big", region(4));

        var sends = h.node(0).handovers().handovers(h.node(0).maps());

        assertTrue(sends.size() > 2, "split: " + sends.size());
        assertTrue(sends.stream().allMatch(s -> length(s) <= 600), "each fits");
        sends.forEach(s -> h.deliver(0, s));
        assertEquals(16, IntStream.range(4, 8).mapToObj(DirectHarness::region).mapToInt(r -> h.host(r).store(r).size())
                                  .sum(), "all but the one that is too big");
    }

    /**
     * Summaries are cut only between one summary and the next. What the sender's regions remember goes in one of the
     * messages, which says so, and the others leave alone what the receiver has of it. Delivered in any order, they
     * settle all that is owed.
     */
    @Test
    void summariesAreSplitBetweenSummaries() {
        var h = small(700);
        crossAll(h, "c");
        h.send(0);
        h.confirmed(1);

        var sends = h.node(1)
                     .handovers()
                     .summaries(h.node(1).maps())
                     .stream()
                     .filter(s -> s.target().equals(h.node(0).self()))
                     .toList();

        assertTrue(sends.size() > 2, "split: " + sends.size());
        assertTrue(sends.stream().allMatch(s -> length(s) <= 700), "each fits");
        var messages = sends.stream().map(s -> (Summaries) s.message()).toList();
        assertEquals(16, messages.stream().mapToInt(m -> m.summaries().size()).sum(), "every pair has one");
        assertEquals(1, messages.stream().filter(Summaries::saysRemembered).count());
        assertEquals(4, messages.stream().filter(Summaries::saysRemembered).findFirst().orElseThrow().remembered()
                                .size());
        var remembered = messages.stream().filter(Summaries::saysRemembered).findFirst().orElseThrow().remembered();
        sends.forEach(s -> h.deliver(1, s));
        assertEquals(remembered, h.node(0).handovers().rememberedBy(h.node(1).self()),
                     "the messages that say nothing of it, which come after, change nothing");
        sends.reversed().forEach(s -> h.deliver(1, s));
        assertEquals(remembered, h.node(0).handovers().rememberedBy(h.node(1).self()));
        IntStream.range(0, 4).forEach(r -> assertEquals(0, owed(h, region(r))));
    }

    /** At any limit the message that says what is remembered has room for it, besides its summaries. */
    @Test
    void theMessageThatSaysWhatIsRememberedFitsAtAnyLimit() {
        for (int limit = 600; limit <= 900; limit += 7) {
            var h = small(limit);
            crossAll(h, "c");
            h.send(0);
            h.confirmed(1);
            for (var send : h.node(1).handovers().summaries(h.node(1).maps())) {
                assertTrue(length(send) <= limit, length(send) + " over " + limit);
            }
        }
    }

    /** A summary that no message holds is left out, and the others go; the message that says what is remembered too. */
    @Test
    void aSummaryThatNoMessageHoldsIsLeftOut() {
        var h = small(700);
        // Three of the longest identifiers, all owed to one region: the one summary that names them is too big.
        for (var i : List.of("1", "2", "3")) {
            var longest = i.repeat(EntityIdentifiers.MAX_BYTES);
            h.born(A0, longest, "c");
            go(h, A0, longest, region(4));
        }
        h.born(region(1), "e", "c");
        go(h, region(1), "e", region(5));
        h.send(0);
        h.confirmed(1);
        h.confirmed(0);

        var sends = h.node(0).handovers().summaries(h.node(0).maps()).stream()
                     .filter(s -> s.target().equals(h.node(1).self()))
                     .toList();

        var summaries = sends.stream().flatMap(s -> ((Summaries) s.message()).summaries().stream()).toList();
        assertTrue(summaries.stream().anyMatch(s -> s.from().equals(region(1))));
        assertTrue(summaries.stream().noneMatch(s -> s.from().equals(A0) && s.to().equals(region(4))));
        assertTrue(sends.stream().allMatch(s -> length(s) <= 700));
    }

    /** A message says what is remembered, or says nothing of it. */
    @Test
    void aMessageThatSaysNothingOfWhatIsRememberedComesBackAsThat() {
        var silent = new Summaries(List.of(), new TreeSet<>(), false);

        assertEquals(silent, DirectHarness.wire(silent));
        assertEquals(new Summaries(List.of(), new TreeSet<>(List.of(A0))),
                     DirectHarness.wire(new Summaries(List.of(), new TreeSet<>(List.of(A0)))));
        assertThrows(IllegalArgumentException.class,
                     () -> new Summaries(List.of(), new TreeSet<>(List.of(A0)), false));
    }

    private static int remembered(DirectHarness h, UUID region) {
        return records(h, region).accepted().size();
    }

    private static Handover go(DirectHarness h, UUID from, String id, UUID to) {
        var departure = h.handOver(from, id, to);
        assertEquals(null, departure.refused(), id + " may go");
        return departure.handover();
    }

    private static RegionHandovers.Outcome take(DirectHarness h, Handover handover) {
        return h.take(h.host(handover.from()).self(), handover);
    }

    /** Hand over, take, and settle both sides, with a confirmed backup of each. */
    private static void crossAndSettle(DirectHarness h, UUID from, String id, UUID to) {
        assertEquals(ACCEPTED, take(h, go(h, from, id, to)));
        h.confirmed(h.hostIndex(to));
        h.summaries(h.hostIndex(to), h.hostIndex(from));
        h.confirmed(h.hostIndex(from));
        h.summaries(h.hostIndex(from), h.hostIndex(to));
    }

    private static byte[] bytes(NodeMessage message) {
        return OwnershipCodec.encodeMessage(message, WORLD);
    }

    // When an entity may go

    @Test
    void anEntityWaitsForAConfirmedBackupBeforeItGoesOn() {
        var h = world();
        h.born(A0, "a", "one");
        assertEquals(ACCEPTED, take(h, go(h, A0, "a", B0)));
        assertEquals(state("one"), h.host(B0).store(B0).get("a"), "it is installed as it left");
        assertEquals(Optional.of(Refused.NOT_CONFIRMED), h.mayHandOver(B0, "a", C0));
        var pending = h.backup(1);
        assertEquals(Optional.of(Refused.NOT_CONFIRMED), h.mayHandOver(B0, "a", C0), "a backup that is not confirmed");
        h.confirm(pending);
        h.readAll();
        assertEquals(Optional.empty(), h.mayHandOver(B0, "a", C0));
        assertEquals(2, go(h, B0, "a", C0).crossing().number(), "it has gone twice");
    }

    @Test
    void anEntityThatWasBornHereGoesWithoutWaiting() {
        var h = world();
        h.born(A0, "a", "one");
        assertEquals(OptionalLong.of(0), h.host(A0).handovers().numberOf(A0, "a"));
        assertEquals(Optional.empty(), h.mayHandOver(A0, "a", B0));
        assertEquals(1, go(h, A0, "a", B0).crossing().number());
        assertTrue(h.host(A0).store(A0).isEmpty(), "it stops where it was");
    }

    @Test
    void itWaitsBetweenRegionsOfOneNodeToo() {
        var h = world();
        h.born(A0, "a", "one");
        assertEquals(ACCEPTED, take(h, go(h, A0, "a", A1)));
        assertEquals(Optional.of(Refused.NOT_CONFIRMED), h.mayHandOver(A1, "a", A0));
        h.confirmed(0);
        assertEquals(Optional.empty(), h.mayHandOver(A1, "a", A0));
    }

    @Test
    void anEarlierArrivalInABackupIsNotThisOne() {
        var h = world();
        h.born(A0, "a", "one");
        crossAndSettle(h, A0, "a", B0); // number 1, confirmed in B0
        var pending = h.backup(1);      // has it in B0 under number 1
        assertEquals(ACCEPTED, take(h, go(h, B0, "a", A0)));
        h.confirmed(0);
        assertEquals(ACCEPTED, take(h, go(h, A0, "a", B0))); // number 3 in B0
        h.confirm(pending);
        h.readAll();
        assertEquals(Optional.of(Refused.NOT_CONFIRMED), h.mayHandOver(B0, "a", C0));
    }

    @Test
    void whatCannotGoAndWhy() {
        var h = new DirectHarness(3, 2);
        h.confirmed(0);
        h.born(A0, "a", "one");
        assertEquals(Optional.of(Refused.TARGET_WITHOUT_BACKUP), h.mayHandOver(A0, "a", B0));
        assertEquals(Optional.of(Refused.NOT_HERE), h.mayHandOver(A0, "b", A1));
        assertEquals(Optional.of(Refused.NO_SUCH_TARGET), h.mayHandOver(A0, "a", A0));
        assertEquals(Optional.of(Refused.NO_SUCH_TARGET), h.mayHandOver(A0, "a", new UUID(9, 9)));
        assertEquals(Optional.of(Refused.NOT_RUNNING),
                     Optional.of(h.host(B0).handovers()
                                  .handOver(B0, "a", state("one"), A0, h.host(B0).maps())
                                  .refused()));
        var refused = h.handOver(A0, "a", B0);
        assertEquals(Refused.TARGET_WITHOUT_BACKUP, refused.refused());
        var node = h.host(A0);
        assertEquals(Optional.of(Refused.NOT_HERE),
                     node.handovers().mayHandOver(A0, "a", null, A1, node.maps()), "with no state");
        assertEquals(state("one"), h.host(A0).store(A0).get("a"), "a refused one stays");
        assertEquals(0, owed(h, A0));
    }

    @Test
    void nothingGoesToARegionWhoseHostIsPutOut() {
        var h = world();
        h.born(A0, "a", "one");
        h.born(A0, "b", "one");
        go(h, A0, "a", B0);
        h.evict(1);
        assertEquals(Optional.empty(), h.mayHandOver(A0, "b", B0), "the maps here do not say it yet");
        h.readAll();
        assertEquals(Optional.of(Refused.TARGET_HOST_GONE), h.mayHandOver(A0, "b", B0));
        assertEquals(Refused.TARGET_HOST_GONE, h.handOver(A0, "b", B0).refused());
        assertEquals(state("one"), h.host(A0).store(A0).get("b"), "it stays");
        assertEquals(1, owed(h, A0), "what is owed stays owed");
        var node = h.node(0);
        assertEquals(1, node.handovers().handovers(node.maps()).size(), "and is sent");
    }

    @Test
    void norToOneWhoseHostHasStartedAgain() {
        var h = world();
        h.born(A0, "a", "one");
        h.restart(1);
        h.readAll();
        assertEquals(Optional.of(Refused.TARGET_HOST_GONE), h.mayHandOver(A0, "a", B0));
    }

    // Runs only with a backup

    @Test
    void aRegionWithoutAConfirmedBackupNeitherRunsNorAccepts() {
        var h = new DirectHarness(3, 2);
        h.confirmed(0);
        assertTrue(h.host(A0).handovers().runs(A0, h.host(A0).maps()));
        assertFalse(h.host(B0).handovers().runs(B0, h.host(B0).maps()));
        assertThrows(IllegalStateException.class, () -> h.born(B0, "b", "two"));
        var pending = h.backup(1);
        h.confirmWithoutArrivals(pending);
        h.readAll();
        assertFalse(h.host(B0).handovers().runs(B0, h.host(B0).maps()), "its arrival is not applied");
        assertThrows(IllegalStateException.class, () -> h.born(B0, "b", "two"));
        var handover = new Handover(A0, epoch(h, A0), B0, 1, new Crossing("a", 1), state("one"), false);
        assertEquals(REFUSED, take(h, handover));
        assertTrue(records(h, B0).isEmpty(), "a refusal records nothing");
        h.confirmed(1);
        assertTrue(h.host(B0).handovers().runs(B0, h.host(B0).maps()));
        assertEquals(ACCEPTED, take(h, handover), "the same, repeated");
    }

    // What the source owes

    @Test
    void whatIsOwedIsKeptUntilTheReceiverHasAConfirmedBackup() {
        var h = world();
        h.born(A0, "a", "one");
        var handover = go(h, A0, "a", B0);
        assertEquals(ACCEPTED, take(h, handover));
        assertEquals(KNOWN, take(h, handover));
        h.summaries(1, 0);
        h.confirmed(0);
        h.summaries(1, 0);
        assertEquals(1, owed(h, A0));
        h.backup(1); // not confirmed
        h.summaries(1, 0);
        assertEquals(1, owed(h, A0));
        h.confirmed(1);
        assertEquals(1, owed(h, A0), "the entry alone tells the source nothing");
        h.summaries(1, 0);
        assertEquals(0, owed(h, A0));
    }

    @Test
    void whatIsOwedIsRepeatedUnchanged() {
        var h = world();
        h.born(A0, "a", "one");
        h.born(A0, "b", "two");
        go(h, A0, "a", B0);
        go(h, A0, "b", C0);
        var node = h.node(0);
        var first = node.handovers().handovers(node.maps());
        assertEquals(List.of(h.node(1).self(), h.node(2).self()).stream().sorted(OwnershipMap.NODE_ORDER).toList(),
                     first.stream().map(Backups.Send::target).toList(), "one message for each node");
        h.born(A1, "c", "three");
        h.confirmed(0);
        var second = node.handovers().handovers(node.maps());
        assertEquals(first.size(), second.size());
        for (int i = 0; i < first.size(); i++) {
            assertArrayEquals(bytes(first.get(i).message()), bytes(second.get(i).message()));
        }
    }

    @Test
    void aSummaryWaitsForItsEntryInTheLog() {
        var h = world();
        h.born(A0, "a", "one");
        assertEquals(ACCEPTED, take(h, go(h, A0, "a", B0)));
        h.confirmed(1);
        h.summaries(1, 0);
        var pending = h.backup(0);
        h.confirm(pending);
        while (h.read(0)) {
            // node 1 is behind
        }
        h.summaries(0, 1);
        assertEquals(1, remembered(h, B0));
        h.readAll();
        assertEquals(0, remembered(h, B0));
    }

    /** Node 2 names region A0, which node 0 hosts, and a backup of its own that is never confirmed. */
    @Test
    void aNodeTakesOnlyItsOwnPlaceAmongTheSummariesThatWait() {
        var h = world();
        h.born(A0, "a", "one");
        assertEquals(ACCEPTED, take(h, go(h, A0, "a", B0)));
        h.confirmed(1);
        h.summaries(1, 0);
        var ofNode2 = h.head().base(C0).orElseThrow().backup();
        var never = new BaseName(ofNode2.node(), ofNode2.run(), new BackupName(Long.MAX_VALUE, 0));
        h.node(1)
         .handovers()
         .take(h.node(2).self(), summary(never, A0, epoch(h, A0), B0, null), h.node(1).maps());
        assertEquals(1, h.node(1).handovers().waiting());
        h.confirm(h.backup(0));
        while (h.read(0)) {
            // node 1 is behind
        }
        h.summaries(0, 1);
        h.readAll();
        assertEquals(0, remembered(h, B0), "that of the host could wait too");
    }

    @Test
    void ofTheSummariesThatWaitTheFirstIsKept() {
        var h = world();
        h.born(A0, "a", "one");
        assertEquals(ACCEPTED, take(h, go(h, A0, "a", B0)));
        h.confirmed(1);
        var node = h.node(0);
        h.confirm(h.backup(0)); // still owes it
        while (h.read(0)) {
            // node 1 is behind
        }
        var older = node.handovers().summaries(node.maps());
        h.summaries(1, 0);
        h.confirm(h.backup(0)); // owes nothing
        while (h.read(0)) {
            // node 1 is behind
        }
        var newer = node.handovers().summaries(node.maps());
        older.stream().filter(s -> s.target().equals(h.node(1).self())).forEach(s -> h.deliver(0, s));
        newer.stream().filter(s -> s.target().equals(h.node(1).self())).forEach(s -> h.deliver(0, s));
        h.readAll();
        assertEquals(1, remembered(h, B0), "the first says that it is still owed");
        newer.stream().filter(s -> s.target().equals(h.node(1).self())).forEach(s -> h.deliver(0, s));
        assertEquals(0, remembered(h, B0));
    }

    /** Node 1 is never nearer to the end of the log than two rounds of backups. */
    @Test
    void aNodeThatStaysBehindTheLogSettles() {
        var h = world();
        for (int round = 0; round < 40; round++) {
            h.born(A0, "a" + round, "one");
            assertEquals(ACCEPTED, take(h, go(h, A0, "a" + round, B0)));
            h.born(B0, "b" + round, "one");
            assertEquals(ACCEPTED, take(h, go(h, B0, "b" + round, A0)));
            for (int n = 0; n < 3; n++) {
                h.confirm(h.backup(n));
            }
            for (int n = 0; n < 3; n++) {
                for (int i = 0; i < 3 && (n != 1 || round > 1); i++) {
                    h.read(n);
                }
            }
            h.summaries(0, 1);
            h.summaries(1, 0);
        }
        assertTrue(owed(h, A0) < 10, owed(h, A0) + " owed by the one that it has to do with");
        assertTrue(owed(h, B0) < 10, owed(h, B0) + " owed by the one that is behind");
        assertTrue(remembered(h, A0) < 10);
        assertTrue(remembered(h, B0) < 10);
    }

    @Test
    void aSummaryOfAnEarlierBackupCounts() {
        var h = world();
        h.born(A0, "a", "one");
        go(h, A0, "a", B0);
        h.confirmed(1);
        var earlier = h.node(1).maps().base(B0).orElseThrow().backup();
        h.confirmed(1);
        var latest = h.node(1).maps().base(B0).orElseThrow().backup();
        var claim = new Slots(epoch(h, A0), 1, new TreeMap<>());
        var wrongEpoch = summary(latest, B0, epoch(h, B0) + 1, A0, claim);
        h.node(0).handovers().take(h.node(1).self(), wrongEpoch, h.node(0).maps());
        assertEquals(1, owed(h, A0));
        var ofAnotherEpoch = new Slots(epoch(h, A0) + 1, 1, new TreeMap<>());
        h.node(0)
         .handovers()
         .take(h.node(1).self(), summary(latest, B0, epoch(h, B0), A0, ofAnotherEpoch), h.node(0).maps());
        assertEquals(1, owed(h, A0), "slots of a stream that is over");
        h.node(0).handovers().take(h.node(2).self(), summary(latest, B0, epoch(h, B0), A0, claim), h.node(0).maps());
        assertEquals(1, owed(h, A0), "not from the node that made the backup");
        var another = new BaseName(latest.node(), latest.run() + 1, earlier.name());
        h.node(0).handovers().take(h.node(1).self(), summary(another, B0, epoch(h, B0), A0, claim), h.node(0).maps());
        assertEquals(1, owed(h, A0), "not of the run that made the confirmed backup");
        var elsewhere = new BaseName(h.node(2).self(), latest.run(), earlier.name());
        h.node(0).handovers().take(h.node(2).self(), summary(elsewhere, B0, epoch(h, B0), A0, claim), h.node(0).maps());
        assertEquals(1, owed(h, A0), "not of the node that made it");
        h.node(0).handovers().take(h.node(1).self(), summary(earlier, B0, epoch(h, B0), A0, claim), h.node(0).maps());
        assertEquals(0, owed(h, A0));
    }

    private static Summaries summary(BaseName image, UUID from, long epoch, UUID to, Slots got) {
        return new Summaries(List.of(new Summary(image, from, epoch, to, 0, new TreeSet<>(), new TreeSet<>(), got,
                                                 new TreeSet<>())), new TreeSet<>());
    }

    @Test
    void whatTheReceiverHasAcceptedIsSettledWhateverTheSlot() {
        var h = world();
        h.born(A0, "a", "one");
        go(h, A0, "a", B0);
        var latest = h.node(1).maps().base(B0).orElseThrow().backup();
        var accepted = new Summary(latest, B0, epoch(h, B0), A0, 0, new TreeSet<>(), new TreeSet<>(), null,
                                   new TreeSet<>(Set.of(new Crossing("a", 1))));
        h.node(0)
         .handovers()
         .take(h.node(1).self(), new Summaries(List.of(accepted), new TreeSet<>()), h.node(0).maps());
        assertEquals(0, owed(h, A0));
    }

    // What the receiver remembers

    @Test
    void whatWasAcceptedIsForgottenOnceTheSenderCannotBringItBack() {
        var h = world();
        h.born(A0, "a", "one");
        assertEquals(ACCEPTED, take(h, go(h, A0, "a", B0)));
        h.confirmed(1);
        h.summaries(0, 1);
        assertEquals(1, remembered(h, B0), "the sender's base is from before it went");
        h.confirmed(0);
        h.summaries(0, 1);
        assertEquals(1, remembered(h, B0), "the sender's base still owes it");
        h.summaries(1, 0);
        h.confirmed(0);
        assertEquals(1, remembered(h, B0), "the entry alone tells the receiver nothing");
        h.summaries(0, 1);
        assertEquals(0, remembered(h, B0));
    }

    @Test
    void aDuplicateAfterItWasForgottenIsKnown() {
        var h = world();
        h.born(A0, "a", "one");
        var handover = go(h, A0, "a", B0);
        assertEquals(ACCEPTED, take(h, handover));
        h.confirmed(1);
        h.summaries(1, 0);
        h.confirmed(0);
        h.summaries(0, 1);
        assertEquals(0, remembered(h, B0));
        h.remove(B0, "a");
        assertEquals(KNOWN, take(h, handover));
        assertTrue(h.host(B0).store(B0).isEmpty(), "it does not come back");
    }

    @Test
    void aSlotThatIsOwedStaysOpen() {
        var h = world();
        h.born(A0, "a", "one");
        var handover = go(h, A0, "a", B0);
        h.confirmed(0);
        h.summaries(0, 1);
        assertEquals(ACCEPTED, take(h, handover));
    }

    @Test
    void theSlotsThatTheSenderNoLongerOwesAreClosed() {
        var h = world();
        var base = h.node(1).maps().base(A0).orElseThrow().backup();
        var closing = new Summaries(List.of(new Summary(base, A0, epoch(h, A0), B0, 3, new TreeSet<>(Set.of(2L)),
                                                        new TreeSet<>(Set.of(new Crossing("b", 1))), null,
                                                        new TreeSet<>())), new TreeSet<>());
        h.node(1).handovers().take(h.node(0).self(), closing, h.node(1).maps());
        assertEquals(KNOWN, take(h, new Handover(A0, epoch(h, A0), B0, 1, new Crossing("a", 1), state("one"), false)));
        assertEquals(KNOWN, take(h, new Handover(A0, epoch(h, A0), B0, 3, new Crossing("c", 1), state("one"), false)));
        assertEquals(ACCEPTED, take(h, new Handover(A0, epoch(h, A0), B0, 2, new Crossing("b", 1), state("one"), false)));
        assertEquals(ACCEPTED, take(h, new Handover(A0, epoch(h, A0), B0, 4, new Crossing("d", 1), state("one"), false)));
    }

    @Test
    void anArrivalNeverReplacesAnotherEntity() {
        var h = world();
        h.born(B0, "a", "resident");
        h.born(A0, "a", "other");
        var sent = go(h, A0, "a", B0);
        assertEquals(CONFLICT, take(h, sent));
        assertEquals(CONFLICT, take(h, new Handover(A0, epoch(h, A0), B0, sent.slot(), sent.crossing(), null, true)));
        assertEquals(state("resident"), h.host(B0).store(B0).get("a"));
        assertTrue(records(h, B0).died().isEmpty());
        assertTrue(records(h, B0).got().isEmpty(), "its slot stays open");
        h.confirmed(1);
        h.summaries(1, 0);
        assertEquals(1, owed(h, A0), "the source keeps it");
    }

    @Test
    void theSameCrossingOfAnotherEntityIsNotKnown() {
        var h = world();
        h.born(A0, "a", "one");
        assertEquals(ACCEPTED, take(h, go(h, A0, "a", B0)));
        h.born(C0, "a", "of another region");
        assertEquals(CONFLICT, take(h, go(h, C0, "a", B0)), "another region under the same epoch");
        h.remove(B0, "a");
        var first = records(h, A0).owed().firstKey();
        assertEquals(CONFLICT, take(h, new Handover(A0, epoch(h, A0), B0, 2, first, state("born again"), false)),
                     "the same region under the same epoch");
        h.confirmed(1);
        h.summaries(1, 2);
        assertEquals(1, owed(h, C0), "the source keeps it");
        h.evict(2);
        h.takeOver(2, 0);
        h.readAll();
        assertEquals(CONFLICT, take(h, new Handover(C0, epoch(h, C0), B0, 1, first, state("under a later epoch"), false)),
                     "another region under a later epoch");
    }

    @Test
    void whatIsRememberedOfAnotherEntityDoesNotSettleTheConflict() {
        var h = world();
        h.born(A0, "a", "one");
        assertEquals(ACCEPTED, take(h, go(h, A0, "a", B0)));
        h.confirmed(1);
        h.summaries(1, 0);
        assertEquals(0, owed(h, A0));
        h.remove(B0, "a");
        h.born(A0, "a", "born again"); // against the contract: node 0 has forgotten the first
        assertEquals(CONFLICT, take(h, go(h, A0, "a", B0)));
        for (int i = 0; i < 3; i++) {
            h.confirmed(1);
            h.summaries(1, 0);
            assertEquals(1, owed(h, A0), "the source keeps it");
        }
    }

    @Test
    void aSummaryListsOnlyArrivalsFromBeforeTheLastTakeover() {
        var h = world();
        h.born(A0, "a", "one");
        assertEquals(ACCEPTED, take(h, go(h, A0, "a", B0)));
        h.confirmed(1);
        assertEquals(Set.of(), toA0(h).accepted(), "the slot says it");
        assertTrue(toA0(h).got().covers(1));
        h.evict(0);
        h.takeOver(0, 2);
        h.readAll();
        assertEquals(Set.of(new Crossing("a", 1)), toA0(h).accepted());
    }

    /** What node 1 says of B0 to A0. */
    private static Summary toA0(DirectHarness h) {
        var node = h.node(1);
        return node.handovers()
                   .summaries(node.maps())
                   .stream()
                   .flatMap(send -> ((Summaries) send.message()).summaries().stream())
                   .filter(s -> s.from().equals(B0) && s.to().equals(A0))
                   .findFirst()
                   .orElseThrow();
    }

    /**
     * Node 0 owes a handover, keeps a report that it has made, has a summary that is ahead of the log and remembers what
     * node 3 said of it. All of that is of its run, which ends.
     */
    @Test
    void aNodeWhoseRunIsOverHoldsNothingOfIt() {
        var h = new DirectHarness(5, 1);
        h.backupAll();
        var a = region(0);
        var b = region(1);
        var e = region(4);
        h.born(a, "x", "one");
        h.confirmed(0);
        go(h, a, "x", b);
        h.evict(4);
        h.takeOver(4, 3);
        h.readAll();
        var node = h.node(0);
        node.handovers().reports(node.maps(), (region, id) -> node.store(region).get(id));
        var ofNode2 = h.head().base(region(2)).orElseThrow().backup();
        var never = new BaseName(ofNode2.node(), ofNode2.run(), new BackupName(Long.MAX_VALUE, 0));
        node.handovers().take(h.node(2).self(), summary(never, b, epoch(h, b), a, null), node.maps());
        node.handovers().take(h.node(3).self(), new Summaries(List.of(), new TreeSet<>(Set.of(a))), node.maps());
        assertTrue(node.handovers().owedBytes(node.maps()) > 0);
        assertEquals(Set.of(e), node.handovers().reportsKept(a));
        assertEquals(1, node.handovers().waiting());
        assertEquals(Set.of(a), node.handovers().rememberedBy(h.node(3).self()));

        h.evict(0);
        h.readAll();

        assertEquals(0, node.handovers().owedBytes(node.maps()));
        assertEquals(Set.of(), node.handovers().reportsKept(a));
        assertEquals(0, node.handovers().waiting());
        assertEquals(Set.of(), node.handovers().rememberedBy(h.node(3).self()));
        assertFalse(node.handovers().hasLists(a));
    }

    @Test
    void aWaitingSummaryGoesWithTheEpochAndTheRunOfItsSender() {
        var h = world();
        var node = h.node(1);
        var ofNode0 = h.head().base(A0).orElseThrow().backup();
        var never = new BaseName(ofNode0.node(), ofNode0.run(), new BackupName(1000, 0));
        node.handovers().take(h.node(0).self(), summary(never, A0, epoch(h, A0), B0, null), node.maps());
        assertEquals(1, node.handovers().waiting());
        h.evict(0);
        h.readAll();
        assertEquals(0, node.handovers().waiting(), "the run is over");
        h.takeOver(0, 2);
        h.readAll();
        var ofNode2 = h.head().base(C0).orElseThrow().backup();
        // Node 2's backup is confirmed and is not what A0 starts from, so that a summary of it can never count.
        node.handovers().take(h.node(2).self(), summary(ofNode2, A0, epoch(h, A0), B0, null), node.maps());
        assertEquals(0, node.handovers().waiting(), "of a backup that the run is past, so that it cannot come");
        var later = new BaseName(ofNode2.node(), ofNode2.run(), new BackupName(1000, 0));
        node.handovers().take(h.node(2).self(), summary(later, A0, epoch(h, A0) - 1, B0, null), node.maps());
        assertEquals(0, node.handovers().waiting(), "the epoch is over, and the run is not");
        node.handovers().take(h.node(2).self(), summary(later, A0, epoch(h, A0), B0, null), node.maps());
        assertEquals(1, node.handovers().waiting());
    }

    @Test
    void nothingWaitsOfANodeThatTheMapsDoNotName() {
        var h = world();
        var node = h.node(1);
        var ofAStranger = new BaseName(World.digest("stranger"), 0, new BackupName(1000, 0));
        node.handovers().take(ofAStranger.node(), summary(ofAStranger, A0, epoch(h, A0), B0, null), node.maps());
        assertEquals(0, node.handovers().waiting());
    }

    /** A takeover is in the log ahead of the receiver: what the new host says of the region waits for the receiver. */
    @Test
    void aSummaryOfALaterEpochWaitsForTheReceiver() {
        var h = world();
        h.born(B0, "x", "one");
        assertEquals(ACCEPTED, take(h, go(h, B0, "x", A0)));
        var node = h.node(0);
        var old = epoch(h, B0);
        h.evict(1);
        h.takeOver(1, 2);
        h.readAllBut(2, 0);
        var pending = h.backup(2, List.of(0));
        h.confirmAndArrive(pending, B0);
        var third = h.node(2);
        var image = new BaseName(third.self(), third.run(), pending.backup().name());
        assertEquals(1, records(h, A0).accepted().size());

        node.handovers().take(third.self(), summary(image, B0, old + 1, A0, null), node.maps());
        assertEquals(1, node.handovers().waiting(), "the node has not come to the takeover");
        h.readAll();
        assertEquals(0, node.handovers().waiting());
        assertEquals(0, records(h, A0).accepted().size(), "it counted: the region owes nothing of what came");
    }

    @Test
    void aCrossingThatComesAgainUnderAnotherSlotIsKnown() {
        var h = world();
        h.born(A0, "a", "one");
        var handover = go(h, A0, "a", B0);
        assertEquals(ACCEPTED, take(h, handover));
        h.remove(B0, "a");
        h.evict(0);
        h.takeOver(0, 2); // whose region begins its slots again
        h.readAll();
        var reslotted = new Handover(A0, epoch(h, A0), B0, 5, handover.crossing(), handover.state(), false);
        assertEquals(KNOWN, take(h, reslotted));
        assertTrue(h.host(B0).store(B0).isEmpty());
    }

    /** A0 has x, which came from B0, and node 2 has taken over what node 1 had. */
    private static DirectHarness withTheSendersRegionTakenOver() {
        var h = world();
        h.born(B0, "x", "one");
        assertEquals(ACCEPTED, take(h, go(h, B0, "x", A0)));
        h.evict(1);
        h.takeOver(1, 2);
        h.readAll();
        return h;
    }

    @Test
    void aLaterEpochOfTheSenderForgetsWhatCameUnderAnEarlierOne() {
        var h = withTheSendersRegionTakenOver();
        h.fetch(2, B0);
        h.node(2).states().started(B0, h.node(2).maps());
        h.confirmAndArrive(h.backupWithoutLists(2, List.of(0)), B0); // made up: no node can make it
        h.readAll();
        var node = h.node(0);
        var base = node.maps().base(B0).orElseThrow();
        assertEquals(epoch(h, B0), base.epoch(), "the new host's own");
        assertEquals(1, remembered(h, A0));
        // Crafted: the new host of B0 says nothing of its own yet. Under the new epoch it has given no slot.
        node.handovers().take(h.node(2).self(), summary(base.backup(), B0, base.epoch(), A0, null), node.maps());
        assertEquals(0, remembered(h, A0));
    }

    /**
     * No message is lost and no node fails, but node 0 reads the log five entries behind for good. Each round every node
     * has a backup confirmed, an entity goes each way between A0 and B0, and all that is owed and said arrives.
     */
    @Test
    void withANodeFiveEntriesBehindForGoodEveryDepartureGoes() {
        var h = new DirectHarness(3, 2, 4000);
        h.backupAll();
        var directions = List.of(List.of(A0, B0), List.of(B0, A0));
        var gone = 0;
        for (int round = 0; round < 400; round++) {
            for (int n = 0; n < 3; n++) {
                h.confirm(h.backup(n));
            }
            for (int n = 0; n < 3; n++) {
                h.readAllBut(n, n == 0 ? 5 : 0);
            }
            for (var way : directions) {
                var id = "e" + round + way.getFirst();
                h.born(way.getFirst(), id, "one");
                assertEquals(null, h.handOver(way.getFirst(), id, way.getLast()).refused(), "round " + round);
                gone++;
            }
            for (int n = 0; n < 3; n++) {
                var from = n;
                h.send(from);
                var node = h.node(from);
                node.handovers().summaries(node.maps()).forEach(s -> h.deliver(from, s));
            }
            if (round >= 5) { // so that the backups stay small
                for (var way : directions) {
                    assertTrue(h.remove(way.getLast(), "e" + (round - 5) + way.getFirst()).removed());
                }
            }
        }
        assertEquals(800, gone);
        for (var region : List.of(A0, B0)) {
            assertTrue(owed(h, region) < 20, owed(h, region) + " owed");
            assertTrue(remembered(h, region) < 20, remembered(h, region) + " remembered");
        }
    }

    @Test
    void aHandoverUnderAHugeSlotCostsNothing() {
        var h = world();
        var slots = new long[] { 4_000_000, Long.MAX_VALUE };
        for (var slot : slots) {
            var handover = new Handover(A0, epoch(h, A0), B0, slot, new Crossing("x" + slot, 1), state("one"), false);
            assertEquals(ACCEPTED, take(h, handover));
        }
        var expected = new Slots(epoch(h, A0), 0, new TreeMap<>(Map.of(slots[0], slots[0], slots[1], slots[1])));
        assertEquals(expected, records(h, B0).got().get(A0), "what lies below stays open, and is not written out");
        var size = bytes(h.backup(1).backup()).length;
        assertTrue(size < 2000, "the backup has " + size + " bytes");
    }

    /** The one that waits first, and for a backup that never comes, goes with its run, or no other could wait. */
    @Test
    void aWaitingSummaryIsDroppedWithItsRun() {
        var h = world();
        h.born(B0, "x", "one");
        assertEquals(ACCEPTED, take(h, go(h, B0, "x", A0)));
        var old = epoch(h, B0);
        var before = h.node(0).maps().base(B0).orElseThrow().backup();
        var node = h.node(0);
        var never = new BaseName(before.node(), before.run(),
                                 new BackupName(Long.MAX_VALUE, before.name().height()));
        node.handovers().take(h.node(1).self(), summary(never, B0, old, A0, null), node.maps());
        h.evict(1);
        h.takeOver(1, 2);
        h.readAll();
        var pending = h.backup(2, List.of(0));
        h.confirmAndArrive(pending, B0); // node 0 reads none of that
        var later = new BaseName(h.node(2).self(), h.node(2).run(), pending.backup().name());
        node.handovers().take(h.node(2).self(), summary(later, B0, old + 1, A0, null), node.maps());
        assertEquals(1, remembered(h, A0));
        h.readAll();
        assertEquals(0, remembered(h, A0), "the one of the new host could wait");
    }

    // Refusals

    @Test
    void whatTheReceiverRefusesChangesNothingAndTheRepeatIsAccepted() {
        var h = world();
        h.born(A0, "a", "one");
        var sent = go(h, A0, "a", B0);
        var otherEpoch = new Handover(A0, epoch(h, A0) + 1, B0, sent.slot(), sent.crossing(), sent.state(), false);
        var older = new Handover(A0, epoch(h, A0) - 1, B0, sent.slot(), sent.crossing(), sent.state(), false);
        var toItself = new Handover(B0, epoch(h, B0), B0, sent.slot(), sent.crossing(), sent.state(), false);
        var receiver = h.node(1);
        assertEquals(REFUSED, take(h, otherEpoch), "a later epoch than the receiver knows");
        assertEquals(REFUSED, take(h, older));
        assertEquals(REFUSED, h.take(h.node(2).self(), sent), "not from the host of the region it comes from");
        assertEquals(REFUSED, h.take(receiver.self(), toItself));
        assertTrue(records(h, B0).isEmpty());
        assertTrue(receiver.store(B0).isEmpty());
        assertEquals(1, owed(h, A0));
        assertEquals(ACCEPTED, take(h, sent));
    }

    @Test
    void aMessageOfAnotherWorldIsRefused() {
        var h = world();
        h.born(A0, "a", "one");
        var message = new Handovers(List.of(go(h, A0, "a", B0)));
        var ofAnother = OwnershipCodec.encodeMessage(message, new UUID(8, 8));
        assertThrows(IllegalArgumentException.class, () -> OwnershipCodec.decodeMessage(ofAnother, WORLD));
    }

    // Numbers that a message names

    /**
     * B0 has a summary of A0's that says that A0 has given it {@code given} slots and still owes the first. What that
     * closes costs no more than what stays open, in memory and in the backup.
     */
    private static void closesWithoutCost(long given) {
        var h = world();
        h.born(A0, "a", "one");
        var lost = go(h, A0, "a", B0);
        var base = h.node(1).maps().base(A0).orElseThrow().backup();
        var closing = new Summaries(List.of(new Summary(base, A0, epoch(h, A0), B0, given, new TreeSet<>(Set.of(1L)),
                                                        new TreeSet<>(Set.of(lost.crossing())), null,
                                                        new TreeSet<>())), new TreeSet<>());
        h.node(1).handovers().take(h.node(0).self(), closing, h.node(1).maps());
        assertEquals(KNOWN, take(h, new Handover(A0, epoch(h, A0), B0, 2, new Crossing("b", 1), state("one"), false)));
        assertEquals(KNOWN,
                     take(h, new Handover(A0, epoch(h, A0), B0, given, new Crossing("c", 1), state("one"), false)));
        assertEquals(new Slots(epoch(h, A0), 0, new TreeMap<>(Map.of(2L, given))), records(h, B0).got().get(A0),
                     "all but the first, as one run");
        var size = bytes(h.backup(1).backup()).length;
        assertTrue(size < 2000, "the backup has " + size + " bytes");
        assertEquals(ACCEPTED, take(h, lost), "what is owed stays open");
    }

    @Test
    void closingFourMillionSlotsCostsNothing() {
        closesWithoutCost(4_000_000);
    }

    @Test
    void closingUpToTheHighestSlotCostsNothing() {
        closesWithoutCost(Long.MAX_VALUE);
    }

    @Test
    void aSummaryFromNoPlacedRegionIsNotKept() {
        var h = world();
        var node = h.node(0);
        var ahead = new BaseName(h.node(1).self(), h.node(1).run(), new BackupName(1_000, 1_000));
        var random = new Random(27);
        for (int i = 0; i < 100; i++) {
            var from = new UUID(random.nextLong(), random.nextLong());
            node.handovers().take(h.node(1).self(), summary(ahead, from, 1, A0, null), node.maps());
        }
        assertEquals(0, node.handovers().waiting());
        node.handovers().take(h.node(1).self(), summary(ahead, B0, epoch(h, B0), A0, null), node.maps());
        assertEquals(1, node.handovers().waiting(), "one of a region that is placed waits for its entry");
    }

    // The limit in bytes

    private static long sizeOfOne() {
        var h = world();
        h.born(A0, "a", "one");
        go(h, A0, "a", B0);
        return h.node(0).handovers().owedBytes(h.node(0).maps());
    }

    private static DirectHarness limited(long limit) {
        var h = new DirectHarness(3, 2, (int) limit);
        h.backupAll();
        for (var id : List.of("a", "b", "c", "d")) {
            h.born(A0, id, "one");
        }
        return h;
    }

    @Test
    void whatIsOwedHasALimitInBytes() {
        var one = sizeOfOne();
        assertTrue(one > 20, "the size is that of the record: " + one);
        var h = limited(2 * one);
        go(h, A0, "a", B0);
        go(h, A0, "b", B0);
        assertEquals(2 * one, h.node(0).handovers().owedBytes(h.node(0).maps()));
        assertEquals(Optional.of(Refused.OVER_LIMIT), h.mayHandOver(A0, "c", B0));
        h.born(A1, "e", "one");
        assertEquals(Optional.of(Refused.OVER_LIMIT), h.mayHandOver(A1, "e", B0), "the limit is the node's");
        h.send(0);
        assertEquals(Optional.of(Refused.OVER_LIMIT), h.mayHandOver(A0, "c", B0), "received is not settled");
        h.confirmed(1);
        h.summaries(1, 0);
        assertEquals(0, h.node(0).handovers().owedBytes(h.node(0).maps()));
        assertEquals(Optional.empty(), h.mayHandOver(A0, "c", B0));
    }

    @Test
    void oneByteTooFewIsTooFew() {
        var one = sizeOfOne();
        var h = limited(2 * one - 1);
        go(h, A0, "a", B0);
        assertEquals(Optional.of(Refused.OVER_LIMIT), h.mayHandOver(A0, "b", B0));
    }

    @Test
    void whenNothingIsOwedAnyOneDepartureMayGo() {
        var h = limited(1);
        go(h, A0, "a", B0);
        assertEquals(Optional.of(Refused.OVER_LIMIT), h.mayHandOver(A0, "b", B0));
        h.born(B0, "x", "one");
        h.born(B0, "y", "one");
        go(h, B0, "x", A1);
        assertEquals(List.of(ACCEPTED), h.send(0), "what arrives asks for no room");
        assertEquals(List.of(ACCEPTED), h.send(1));
    }

    @Test
    void theRunningSumIsTheFreshCount() {
        var h = world();
        var maps = h.node(0).maps();
        for (var id : List.of("a", "bb", "ccc")) {
            h.born(A0, id, "state of " + id);
            go(h, A0, id, id.length() == 2 ? C0 : B0);
            assertEquals(fresh(h, A0, A1), h.node(0).handovers().owedBytes(maps));
        }
        h.born(A1, "d", "one");
        go(h, A1, "d", C0);
        assertEquals(fresh(h, A0, A1), h.node(0).handovers().owedBytes(maps));
        h.send(0);
        h.confirmed(1);
        h.summaries(1, 0);
        assertEquals(2, owed(h, A0) + owed(h, A1), "what went to node 1 is settled");
        assertEquals(fresh(h, A0, A1), h.node(0).handovers().owedBytes(maps));
        h.confirmed(2);
        h.summaries(2, 0);
        assertEquals(0, h.node(0).handovers().owedBytes(maps));
    }

    private static long fresh(DirectHarness h, UUID... regions) {
        return Arrays.stream(regions)
                     .flatMap(r -> records(h, r).owed().entrySet().stream())
                     .mapToLong(e -> OwnershipCodec.sizeOf(e.getKey(), e.getValue()))
                     .sum();
    }

    // A stopped target, and a region that was taken over

    /** Five nodes with one region each. Node 2 is gone, node 1 has its region, and nobody has its backup. */
    private static DirectHarness withAStoppedRegion(int limit) {
        var h = new DirectHarness(5, 1, limit);
        h.confirm(h.backup(2, List.of(3, 4)));
        h.readAll();
        for (var i : List.of(0, 1, 3, 4)) {
            h.confirmed(i);
        }
        return h;
    }

    private static void lose(DirectHarness h) {
        h.restart(3);
        h.restart(4);
        h.evict(2);
        h.takeOver(2, 1);
        h.readAll();
    }

    @Test
    void aStoppedTargetGetsNothingAndWhatItIsOwedStays() {
        var h = withAStoppedRegion(1);
        var source = region(0);
        var target = region(2);
        h.born(source, "a", "one");
        h.born(source, "b", "one");
        go(h, source, "a", target);
        h.confirmed(0);
        lose(h);
        var node = h.node(0);
        assertFalse(h.host(target).handovers().runs(target, h.host(target).maps()),
                    "a region that was taken over with a backup does not run yet");
        assertEquals(Optional.of(Refused.OVER_LIMIT), h.mayHandOver(source, "b", region(1)));
        assertEquals(1, node.handovers().handovers(node.maps()).size(), "it goes on being sent to the new host");
        h.stop(target);
        h.readAll();
        assertEquals(List.of(), node.handovers().handovers(node.maps()));
        assertTrue(node.handovers()
                       .summaries(node.maps())
                       .stream()
                       .flatMap(s -> ((Summaries) s.message()).summaries().stream())
                       .noneMatch(s -> s.to().equals(target)), "nothing is said to a stopped region");
        assertEquals(1, owed(h, source), "and stays");
        assertEquals(0, node.handovers().owedBytes(node.maps()), "it does not count");
        assertEquals(Optional.of(Refused.TARGET_STOPPED), h.mayHandOver(source, "b", target));
        assertEquals(Optional.empty(), h.mayHandOver(source, "b", region(1)));
    }

    @Test
    void aRegionThatWasTakenOverDoesNotRunEvenOnceItsArrivalIsApplied() {
        var h = withAStoppedRegion(1 << 20);
        var target = region(2);
        lose(h);
        // With the dead node's backup here, the node code makes no backup that has the region without its records. The
        // one below is as it would be once they are restored.
        h.fetch(1, target);
        h.node(1).states().started(target, h.node(1).maps());
        assertThrows(IllegalStateException.class, () -> h.backup(1, List.of(0, 3)));
        var pending = h.backupWithoutLists(1, List.of(0, 3)); // node 2, a keeper by default, is gone
        assertTrue(pending.backup().region(target, epoch(h, target)).isPresent(), "its backup has the region");
        h.confirmAndArrive(pending, target);
        h.readAll();
        assertEquals(null, h.head().placement().hosting(target).orElseThrow().awaited());
        var node = h.host(target);
        assertFalse(node.handovers().runs(target, node.maps()), "what its backup has is not here");
    }

    @Test
    void whatIsOwedGoesToTheNewHost() {
        var h = withAStoppedRegion(1 << 20);
        var source = region(0);
        var target = region(2);
        h.born(source, "a", "one");
        go(h, source, "a", target);
        lose(h);
        var node = h.node(0);
        var sends = node.handovers().handovers(node.maps());
        assertEquals(List.of(h.node(1).self()), sends.stream().map(Backups.Send::target).toList());
        assertEquals(List.of(REFUSED), h.deliver(0, sends.getFirst()), "which does not run it yet");
    }

    @Test
    void theStateOfARunThatIsOverIsGone() {
        var h = world();
        h.born(A0, "a", "one");
        go(h, A0, "a", B0);
        h.evict(0);
        h.readAll();
        var node = h.node(0);
        assertEquals(List.of(), node.handovers().handovers(node.maps()));
        assertTrue(node.handovers().records(A0).isEmpty());
        assertEquals(0, node.handovers().owedBytes(node.maps()));
    }

    // Removal and death

    @Test
    void onlyAResidentIsRemovedAndTheRefusalNamesWhoIsOwedIt() {
        var h = world();
        h.born(A0, "a", "one");
        assertEquals(new RegionHandovers.Removed(false, Optional.empty()), h.remove(A0, "z"));
        go(h, A0, "a", B0);
        assertEquals(new RegionHandovers.Removed(false, Optional.of(B0)), h.remove(A0, "a"));
        assertEquals(1, owed(h, A0), "what is owed is not touched");
    }

    @Test
    void theLastDepartureIsTheOneThatIsNamed() {
        var h = world();
        h.born(A0, "a", "one");
        assertEquals(ACCEPTED, take(h, go(h, A0, "a", B0)));
        h.confirmed(1);
        assertEquals(ACCEPTED, take(h, go(h, B0, "a", A0))); // number 2, A0 still owes number 1
        h.confirmed(0);
        go(h, A0, "a", C0);                                  // number 3
        assertEquals(2, owed(h, A0));
        assertEquals(new RegionHandovers.Removed(false, Optional.of(C0)), h.remove(A0, "a"));
    }

    @Test
    void anArrivalThatIsNotConfirmedYetCanDieAndItsDeathIsNoted() {
        var h = world();
        h.born(A0, "a", "one");
        h.born(A0, "b", "one");
        assertEquals(ACCEPTED, take(h, go(h, A0, "a", B0)));
        assertEquals(new RegionHandovers.Removed(true, Optional.empty()), h.remove(B0, "a"));
        assertEquals(Set.of("a"), records(h, B0).died());
        assertEquals(1, remembered(h, B0), "that it came stays");
        assertEquals(new RegionHandovers.Removed(true, Optional.empty()), h.remove(A0, "b"));
        assertTrue(records(h, A0).died().isEmpty(), "it never came here");
        h.confirmed(1);
        h.summaries(1, 0);
        h.confirmed(0);
        h.summaries(0, 1);
        assertEquals(0, remembered(h, B0));
        assertTrue(records(h, B0).died().isEmpty(), "and is forgotten with the arrival");
        assertEquals(new RegionHandovers.Removed(false, Optional.empty()), h.remove(B0, "a"));
    }

    @Test
    void oneThatHasDiedSinceComesAsDead() {
        var h = world();
        h.born(A0, "a", "one");
        var sent = go(h, A0, "a", B0);
        var dead = new Handover(A0, epoch(h, A0), B0, sent.slot(), sent.crossing(), null, true);
        assertEquals(ACCEPTED, take(h, dead));
        assertTrue(h.host(B0).store(B0).isEmpty());
        assertEquals(OptionalLong.empty(), h.host(B0).handovers().numberOf(B0, "a"));
        assertEquals(Set.of("a"), records(h, B0).died());
        assertEquals(1, remembered(h, B0));
        assertEquals(KNOWN, take(h, dead));
        h.confirmed(1);
        h.summaries(1, 0);
        assertEquals(0, owed(h, A0), "the source is done with it");
    }

    // Bundles

    @Test
    void aPairWithNothingToSayIsLeftOutUnlessTheReceiverRemembersSomething() {
        var h = world();
        var node = h.node(0);
        assertEquals(List.of(), node.handovers().summaries(node.maps()));
        node.handovers().take(h.node(1).self(), new Summaries(List.of(), new TreeSet<>(Set.of(A0))), node.maps());
        var sends = node.handovers().summaries(node.maps());
        assertEquals(List.of(h.node(1).self()), sends.stream().map(Backups.Send::target).toList());
        var bundle = (Summaries) sends.getFirst().message();
        assertEquals(List.of(List.of(A0, B0), List.of(A0, B1)),
                     bundle.summaries().stream().map(s -> List.of(s.from(), s.to())).toList());
        assertEquals(List.of(), node.handovers().summaries(node.maps()), "once for each time it is said");
    }

    @Test
    void whatANodeSaysItRemembersTakesThePlaceOfWhatItSaidBefore() {
        var h = world();
        var node = h.node(0);
        node.handovers().take(h.node(1).self(), new Summaries(List.of(), new TreeSet<>(Set.of(A0))), node.maps());
        node.handovers().take(h.node(1).self(), new Summaries(List.of(), new TreeSet<>()), node.maps());
        assertEquals(List.of(), node.handovers().summaries(node.maps()));
    }

    @Test
    void theReceiverSaysWhatItRemembers() {
        var h = world();
        h.born(A0, "a", "one");
        assertEquals(ACCEPTED, take(h, go(h, A0, "a", B0)));
        var receiver = h.node(1);
        var sends = receiver.handovers().summaries(receiver.maps());
        assertEquals(List.of(h.node(0).self()), sends.stream().map(Backups.Send::target).toList());
        var bundle = (Summaries) sends.getFirst().message();
        assertEquals(Set.of(A0), bundle.remembered());
        assertEquals(List.of(), bundle.summaries(), "its base is from before the arrival");
        h.confirmed(1);
        bundle = (Summaries) receiver.handovers().summaries(receiver.maps()).getFirst().message();
        assertEquals(List.of(List.of(B0, A0)),
                     bundle.summaries().stream().map(s -> List.of(s.from(), s.to())).toList());
    }

    // Backups

    @Test
    void theBackupHasTheNumbersAndTheLists() {
        var h = world();
        h.born(A0, "a", "one");
        h.born(A0, "b", "two");
        assertEquals(ACCEPTED, take(h, go(h, A0, "a", B0)));
        var ofA = h.confirmed(0);
        var ofB = h.confirmed(1);
        var source = ofA.region(A0, epoch(h, A0)).orElseThrow();
        var target = ofB.region(B0, epoch(h, B0)).orElseThrow();
        assertEquals(List.of(new RegionState.Resident("b", 0, state("two"), false)), source.entities());
        assertEquals(records(h, A0), source.handovers());
        assertEquals(1, source.handovers().owed().size());
        assertEquals(List.of(new RegionState.Resident("a", 1, state("one"), false)), target.entities());
        assertEquals(records(h, B0), target.handovers());
        assertEquals(1, target.handovers().accepted().size());
        assertEquals(HandoverRecords.NONE, ofA.region(A1, epoch(h, A1)).orElseThrow().handovers());
    }

    @Test
    void aStoreThatDoesNotMatchTheListsIsRefused() {
        var h = world();
        h.born(A0, "a", "one");
        h.node(0).store(A0).put("z", state("nobody"));
        assertThrows(IllegalStateException.class, () -> h.backup(0));
        var a = h.node(0).store(A0).remove("a");
        assertThrows(IllegalStateException.class, () -> h.backup(0), "one for another");
        h.node(0).store(A0).remove("z");
        h.node(0).store(A0).put("a", a);
        h.backup(0);
        h.node(0).store(A0).remove("a");
        assertThrows(IllegalStateException.class, () -> h.backup(0));
    }

    @Test
    void aRegionThatWasTakenOverIsNotBackedUpWithoutWhatItOwed() {
        var h = world();
        h.born(A0, "a", "one");
        go(h, A0, "a", B0);
        assertEquals(1, h.confirmed(0).region(A0, epoch(h, A0)).orElseThrow().handovers().owed().size());
        h.evict(0);
        h.takeOver(0, 2);
        h.readAll();
        assertEquals(Optional.empty(), h.backup(2, List.of(1)).backup().region(A0, epoch(h, A0)),
                     "until the backup of the dead node is here, the new host's says nothing of the region");
        h.fetch(2, A0);
        assertEquals(Optional.empty(), h.backup(2, List.of(1)).backup().region(A0, epoch(h, A0)),
                     "nor while the region has not been started");
        h.node(2).states().started(A0, h.node(2).maps()); // as a node would that had started it without its lists
        var refused = assertThrows(IllegalStateException.class, () -> h.backup(2, List.of(1)));
        assertTrue(refused.getMessage().contains(A0.toString()) || refused.getMessage().contains(A1.toString()),
                   refused.getMessage());
    }

    @Test
    void listsOfAnotherEpochAreNotThoseOfTheRegion() {
        var h = world();
        var node = h.node(0);
        var stale = new Backup(node.self(), node.run(), new BackupName(9, 9),
                               List.of(new RegionState(A0, epoch(h, A0) + 1, List.of())), List.of(), List.of(),
                               Map.of());
        assertThrows(IllegalStateException.class, () -> node.handovers().annotate(stale));
    }

    @Test
    void anIdThatAnyRegionOfTheNodeStillHasAnythingOfIsNotBornAgain() {
        var h = world();
        h.born(A0, "resident", "one");
        assertThrows(IllegalStateException.class, () -> h.born(A1, "resident", "two"), "in another region of it");
        h.born(A0, "owed", "one");
        var owed = go(h, A0, "owed", B0);
        assertThrows(IllegalStateException.class, () -> h.born(A0, "owed", "two"), "while it is owed");
        assertThrows(IllegalStateException.class, () -> h.born(A1, "owed", "two"), "by another region of it");
        // Born again it would go under the same number, and what the first one counts as owed would never be taken off.
        assertEquals(ACCEPTED, take(h, owed));
        h.confirm(h.backup(1));
        h.readAll();
        h.summaries(1, 0);
        assertEquals(0, h.node(0).handovers().owedBytes(h.node(0).maps()));
        h.born(B0, "died", "one");
        assertEquals(ACCEPTED, take(h, go(h, B0, "died", A0)));
        assertTrue(h.remove(A0, "died").removed());
        assertEquals(Set.of("died"), records(h, A0).died());
        assertThrows(IllegalStateException.class, () -> h.born(A1, "died", "two"), "while its death is kept");
        assertTrue(h.host(A1).store(A1).isEmpty());
    }

    @Test
    void anEntityIsBornOnce() {
        var h = world();
        h.born(A0, "a", "one");
        assertThrows(IllegalStateException.class, () -> h.born(A0, "a", "two"));
    }

    @Test
    void everyMessageAndBackupGoesThroughItsBytes() {
        var h = world();
        h.born(A0, "a", "one");
        h.born(A0, "b", "two");
        var handover = go(h, A0, "a", B0);
        var message = new Handovers(List.of(handover, new Handover(A1, 3, B0, 7, new Crossing("c", 4), null, true)));
        assertEquals(message, DirectHarness.wire(message));
        take(h, handover);
        go(h, A0, "b", A1);
        h.send(0);
        h.confirmed(0);
        h.confirmed(1);
        var node = h.node(1);
        var sends = new ArrayList<>(node.handovers().summaries(node.maps()));
        sends.addAll(h.node(0).handovers().summaries(h.node(0).maps()));
        assertFalse(sends.isEmpty());
        for (var send : sends) {
            assertEquals(send.message(), DirectHarness.wire(send.message()));
        }
    }
}
