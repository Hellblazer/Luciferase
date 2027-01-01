/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/** Sending, keeping, confirming and looking for backups. The node whose run ends is A; its one region is {@link #REGION}. */
class BackupsTest {

    private static final long        RUN    = 1;
    private static final UUID        REGION = new UUID(0, 1);
    private static final Digest      D      = DigestAlgorithm.DEFAULT.digest("D");
    private static final Set<Digest> VIEW   = Set.of(A, B, C, D);

    private final TestClock            clock = new TestClock(1000);
    private final Map<Digest, Backups> all   = VIEW.stream().collect(
    Collectors.toMap(Function.identity(), n -> new Backups(n, BackupTimes.DEFAULT, clock)));
    /** Before A's run ends, and after. */
    private final OwnershipMaps        open  = maps(false);
    private final OwnershipMaps        over  = maps(true);
    private final List<Digest>         keepers = Backups.keepers(A, VIEW);
    private final Digest               other = VIEW.stream().filter(n -> !n.equals(A) && !keepers.contains(n)).findFirst()
                                                   .orElseThrow();
    private final Takeovers.Due        due   = new Takeovers.Due(A, RUN);

    private static OwnershipMaps maps(boolean evicted) {
        var maps = new OwnershipMaps();
        long height = 0;
        var seed = List.of(new PlacementEntry(REGION, TetreeKey.create((byte) 2, 0, 0), A));
        for (var node : List.of(A, B, C, D)) {
            maps.apply(new Batch(Batch.FORMAT, new BatchId(node, RUN, 0), false, node.equals(A) ? seed : List.of(), null,
                                 0, List.of(), List.of(), 0), ++height);
        }
        // the operator's word, so that there is one entry in place of two; A had said that its backup of tick 2 is safe
        maps.apply(new Batch(Batch.FORMAT, new BatchId(A, RUN, 1), false, List.of(), null, 0, List.of(), List.of(),
                             List.of(), List.of(), List.of(),
                             new RegionItems(new BackupName(2, 1), List.of(), null, List.of()), 0), ++height);
        if (evicted) {
            maps.apply(new Batch(Batch.FORMAT, new BatchId(B, RUN, 1), false, List.of(), null, 0, List.of(), List.of(),
                                 List.of(), List.of(),
                                 List.of(new Silent(A, RUN, maps.ownership().node(A).orElseThrow().beats(), true)), 0),
                       ++height);
            assertTrue(maps.ownership().isClosed(A, RUN));
        }
        return maps;
    }

    private static Backup backup(long tick) {
        var entity = new RegionState.Resident("e", 0, TestNode.state(tick), false);
        return new Backup(A, RUN, new BackupName(tick, 1), List.of(new RegionState(REGION, 1, List.of(entity))),
                          List.of(), List.of());
    }

    /** A sends it, and those of {@code reached} get it and answer. */
    private void send(long tick, List<Digest> reached) {
        for (var each : all.get(A).made(backup(tick), VIEW)) {
            if (reached.contains(each.target())) {
                all.get(each.target()).keep(A, (Backup) each.message(), open)
                   .forEach(k -> all.get(A).kept(each.target(), (BackupKept) k.message()));
            }
        }
    }

    /** What {@code asker} asks for now reaches these members, by whose maps the run is over, and their answers it. */
    private void ask(Digest asker, Set<Digest> view, Set<Digest> reached) {
        for (var each : all.get(asker).asks(view)) {
            if (reached.contains(each.target())) {
                all.get(each.target()).asked(asker, (BackupAsk) each.message(), over)
                   .forEach(a -> all.get(asker).answered(each.target(), (BackupAnswer) a.message()));
            }
        }
    }

    private Long confirmed() {
        var name = all.get(A).confirmed(RUN).name();
        return name == null ? null : name.tick();
    }

    @Test
    void twoOthersOfTheViewKeepThemAndTheSameWhoeverLooks() {
        assertEquals(2, new HashSet<>(keepers).size());
        assertFalse(keepers.contains(A));
        assertEquals(keepers, Backups.keepers(A, List.of(D, C, B, A)));
        // when one of them goes, the other goes on
        assertEquals(List.of(keepers.get(0), other), Backups.keepers(A, Set.of(A, keepers.get(0), other)));
        assertEquals(List.of(B), Backups.keepers(A, Set.of(A, B)));
        assertEquals(List.of(), Backups.keepers(A, Set.of(A)));
    }

    @Test
    void oneIsConfirmedOnceBothKeepIt() {
        assertNull(confirmed());
        send(1, keepers.subList(0, 1));
        assertNull(confirmed(), "the other could be the one that is left");
        send(2, keepers);
        assertEquals(2, confirmed());
        assertEquals(Map.of(REGION, 1L), all.get(A).confirmed(RUN).regions());
        all.get(A).kept(keepers.get(1), new BackupKept(RUN, new BackupName(1, 1)));
        assertEquals(2, confirmed(), "a late word on an older one");
        all.get(A).kept(other, new BackupKept(RUN, new BackupName(2, 1)));
        assertNull(all.get(A).confirmed(RUN + 1).name(), "a new run has none");
    }

    @Test
    void oneIsDueEverySecondAndAtOnceInANewRun() {
        var a = all.get(A);
        assertTrue(a.due(RUN));
        send(1, List.of());
        clock.advance(999);
        assertFalse(a.due(RUN));
        clock.advance(1);
        assertTrue(a.due(RUN));
        send(2, List.of());
        assertFalse(a.due(RUN));
        assertTrue(a.due(RUN + 1));
    }

    @Test
    void aNodeThatNobodyHearsIsAloneAfterAWhile() {
        var a = all.get(A);
        clock.advance(10_000);
        assertFalse(a.alone(), "its run is not open yet");
        a.applied(RUN);
        clock.advance(4_000);
        send(1, keepers.subList(0, 1));
        clock.advance(4_999);
        assertFalse(a.alone(), "one member had its backup");
        clock.advance(1);
        assertTrue(a.alone());
        a.applied(RUN);
        assertFalse(a.alone());
    }

    /** What the log may have named by then has to stay as it is. */
    @Test
    void noneIsTakenOnceTheRunIsOverNorAnOlderOneNorOneOfAnother() {
        var b = all.get(B);
        assertEquals(1, b.keep(A, backup(2), open).size());
        assertEquals(1, b.keep(A, backup(2), open).size(), "said again: the first word may be lost");
        assertEquals(List.of(), b.keep(A, backup(1), open));
        assertEquals(List.of(), b.keep(C, backup(3), open), "the certificate says who sent it");
        assertEquals(List.of(), b.keep(A, backup(3), over));
        var answer = (BackupAnswer) b.asked(C, new BackupAsk(A, RUN, null), over).getFirst().message();
        assertEquals(backup(2), answer.backup());
    }

    /** One that has not applied the end of the run may still take a newer backup. */
    @Test
    void aMemberAnswersOnlyOnceTheRunIsOver() {
        assertEquals(List.of(), all.get(B).asked(C, new BackupAsk(A, RUN, null), open));
        var nothing = (BackupAnswer) all.get(B).asked(C, new BackupAsk(A, RUN, null), over).getFirst().message();
        assertNull(nothing.backup());
    }

    @Test
    void theLeaderTakesTheNewestOfAllAnswers() {
        send(2, keepers);
        send(3, keepers.subList(0, 1));
        var leader = all.get(other);
        var view = Set.of(B, C, D);
        assertTrue(leader.forTakeover(due, over, view).isEmpty());
        ask(other, view, Set.of(keepers.get(1)));
        assertTrue(leader.forTakeover(due, over, view).isEmpty(), "the first one could have a newer one");
        assertEquals(List.of(), leader.asks(view), "not again at once");
        clock.advance(250);
        ask(other, view, view);
        assertEquals(backup(3), leader.forTakeover(due, over, view).orElseThrow().backup());
    }

    @Test
    void aMemberThatDoesNotAnswerIsNotWaitedForLong() {
        send(2, keepers);
        var leader = all.get(other);
        var view = Set.of(B, C, D);
        leader.forTakeover(due, over, view);
        ask(other, view, Set.of(keepers.get(1)));
        clock.advance(999);
        assertTrue(leader.forTakeover(due, over, view).isEmpty());
        clock.advance(1);
        assertEquals(backup(2), leader.forTakeover(due, over, view).orElseThrow().backup());
        clock.advance(250);
        assertEquals(List.of(), leader.asks(view), "it has what it asked for");
    }

    /** The map says that there was one of tick 2: it is worth some seconds. */
    @Test
    void theLeaderWaitsLongerForOneThatIsKnown() {
        send(1, keepers);
        var leader = all.get(other);
        var view = Set.of(B, C, D);
        leader.forTakeover(due, over, view);
        ask(other, view, Set.of(keepers.get(1)));
        clock.advance(4_999);
        assertTrue(leader.forTakeover(due, over, view).isEmpty());
        clock.advance(1);
        var found = leader.forTakeover(due, over, view).orElseThrow();
        assertEquals(backup(1), found.backup());
        assertNull(Takeovers.of(due, over, found.backup(), List.of(B)).backup(), "it is too old to be named");
    }

    @Test
    void ifNobodyHasOneTheTakeoverGoesOnWithout() {
        var leader = all.get(other);
        var view = Set.of(B, C, D);
        assertTrue(leader.forTakeover(due, over, view).isEmpty());
        ask(other, view, view);
        assertNull(leader.forTakeover(due, over, view).orElseThrow().backup());
        assertNull(all.get(B).forTakeover(due, over, Set.of(B)).orElseThrow().backup(), "nobody to ask");
    }

    /** The others need the one that the takeover names, also where they keep another; then they have it for the next. */
    @Test
    void aNewHostGetsTheOneThatIsNamed() {
        send(2, keepers);
        send(3, keepers.subList(0, 1));
        var host = keepers.get(1);
        var wait = new Hosting.Wait(A, RUN, 1, 1, true, new BackupName(3, 1));
        assertNull(all.get(host).forRegion(wait));
        ask(host, VIEW, Set.of(other));
        assertNull(all.get(host).forRegion(wait), "that one has none");
        clock.advance(250);
        ask(host, VIEW, Set.of(keepers.get(0)));
        assertEquals(backup(3), all.get(host).forRegion(wait));
        clock.advance(250);
        assertEquals(List.of(), all.get(host).asks(VIEW));
        clock.advance(250);
        assertNull(all.get(other).forRegion(wait));
        ask(other, VIEW, Set.of(host));
        assertEquals(backup(3), all.get(other).forRegion(wait), "from the one that got it");
    }

    /** All that could be asked said no, and one of them has it now. */
    @Test
    void whoSaidThatItHasNotTheNamedOneIsAskedAgain() {
        var wait = new Hosting.Wait(A, RUN, 1, 1, true, new BackupName(3, 1));
        var view = Set.of(B, C);
        assertNull(all.get(B).forRegion(wait));
        ask(B, view, view);
        assertNull(all.get(B).forRegion(wait));
        all.get(C).keep(A, backup(3), open);
        clock.advance(250);
        ask(B, view, view);
        assertEquals(backup(3), all.get(B).forRegion(wait));
    }

    @Test
    void theyAreKeptForAsLongAsTheMapsNameTheRun() {
        all.get(B).keep(A, backup(2), open);
        all.get(B).applied(over);
        var asked = new BackupAsk(A, RUN, null);
        assertNotNull(((BackupAnswer) all.get(B).asked(C, asked, over).getFirst().message()).backup());
        over.apply(new Batch(Batch.FORMAT, new BatchId(B, RUN, 2), false, List.of(), null, 0, List.of(), List.of(),
                             List.of(), List.of(), List.of(),
                             new RegionItems(null, List.of(), null, List.of(Takeovers.of(due, over, null, List.of(B)))), 0),
                   over.height() + 1);
        var region = over.placement().hosting(REGION).orElseThrow();
        assertTrue(over.names(A, RUN), "until B reports the region");
        over.apply(new Batch(Batch.FORMAT, new BatchId(B, RUN, 3), false, List.of(), null, 0, List.of(), List.of(),
                             List.of(), List.of(), List.of(),
                             new RegionItems(null, List.of(new RegionArrival(REGION, region.epoch())), null, List.of()),
                             0), over.height() + 1);
        all.get(B).applied(over);
        assertNull(((BackupAnswer) all.get(B).asked(C, asked, over).getFirst().message()).backup());
    }

    /** The maps name a closed run while an entity still waits for its state, also once it hosts no region. */
    @Test
    void theyAreKeptWhileAnEntityWaitsForTheRun() {
        var beside = new UUID(0, 2);
        var maps = new OwnershipMaps();
        var seed = List.of(new PlacementEntry(REGION, TetreeKey.create((byte) 2, 0, 0), A),
                           new PlacementEntry(beside, TetreeKey.create((byte) 2, 1, 0), B));
        for (var node : List.of(A, B, C, D)) {
            maps.apply(new Batch(Batch.FORMAT, new BatchId(node, RUN, 0), false, node.equals(A) ? seed : List.of(), null,
                                 0, List.of(), List.of(), 0), maps.height() + 1);
        }
        all.get(B).keep(A, backup(2), maps);
        // an entity goes to B's region, and B waits for its state; then A gives its region to C
        var move = new Move("e", 0, REGION, 1, beside, TestNode.state(1));
        maps.apply(new Batch(Batch.FORMAT, new BatchId(A, RUN, 1), false, List.of(), null, 0, List.of(move), List.of(),
                             0), maps.height() + 1);
        var give = new RegionMove(C, List.of(new RegionMove.Given(REGION, 1)), List.of());
        maps.apply(new Batch(Batch.FORMAT, new BatchId(A, RUN, 2), false, List.of(), null, 0, List.of(), List.of(),
                             List.of(), List.of(), List.of(), new RegionItems(null, List.of(), give, List.of()), 0),
                   maps.height() + 1);
        var region = maps.placement().hosting(REGION).orElseThrow();
        maps.apply(new Batch(Batch.FORMAT, new BatchId(C, RUN, 1), false, List.of(), null, 0, List.of(), List.of(),
                             List.of(), List.of(), List.of(),
                             new RegionItems(null, List.of(new RegionArrival(REGION, region.epoch())), null, List.of()),
                             0), maps.height() + 1);
        maps.apply(new Batch(Batch.FORMAT, new BatchId(B, RUN, 1), false, List.of(), null, 0, List.of(), List.of(),
                             List.of(), List.of(),
                             List.of(new Silent(A, RUN, maps.ownership().node(A).orElseThrow().beats(), true)), 0),
                   maps.height() + 1);
        assertTrue(maps.ownership().isClosed(A, RUN));
        assertTrue(maps.placement().hostedBy(A, RUN).isEmpty() && maps.placement().awaitedFrom(A, RUN).isEmpty()
                   && maps.placement().stoppedFrom(A, RUN).isEmpty(), "no region of the run is left");
        all.get(B).applied(maps);
        var asked = new BackupAsk(A, RUN, null);
        assertNotNull(((BackupAnswer) all.get(B).asked(C, asked, maps).getFirst().message()).backup(),
                      "B waits for the entity's state");
        maps.apply(new Batch(Batch.FORMAT, new BatchId(B, RUN, 2), false, List.of(), null, 0, List.of(), List.of(),
                             List.of(new Arrival("e", 1)), List.of(), 0), maps.height() + 1);
        all.get(B).applied(maps);
        assertNull(((BackupAnswer) all.get(B).asked(C, asked, maps).getFirst().message()).backup());
    }

    @Test
    void theMessagesComeBackFromTheirBytes() {
        var full = new Backup(A, RUN, new BackupName(4, 9),
                              List.of(new RegionState(REGION, 3, List.of(new RegionState.Resident("e", 2, TestNode.state(1),
                                                                                                 true)))),
                              List.of(new RegionState(new UUID(1, 2), 1, List.of())),
                              List.of(new HandoverState("f", 1, TestNode.state(2)), new HandoverState("g", 2, null)));
        var newest = new BackupAsk(A, RUN, null);
        var named = new BackupAsk(A, RUN, full.name());
        Stream.of(new HandoverState("f", 1, TestNode.state(2)), full, new BackupKept(RUN, full.name()), newest, named,
                  new BackupAnswer(newest, null), new BackupAnswer(newest, full), new BackupAnswer(named, full))
              .forEach(m -> assertEquals(m, OwnershipCodec.decodeMessage(OwnershipCodec.encodeMessage(m))));
        assertThrows(IllegalArgumentException.class, () -> OwnershipCodec.decodeMessage(new byte[] { 1, 2, 3 }));
        assertThrows(UnknownBatchFormatException.class, () -> OwnershipCodec.decodeMessage(new byte[0]));
        assertThrows(IllegalArgumentException.class,
                     () -> new BackupAnswer(new BackupAsk(A, RUN, new BackupName(5, 9)), full));
    }
}
