/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.ownership.proto.BackupAnswerRecord;
import com.hellblazer.luciferase.lucien.ownership.proto.BackupKeptRecord;
import com.hellblazer.luciferase.lucien.ownership.proto.BackupRecord;
import com.hellblazer.luciferase.lucien.ownership.proto.NodeMessageRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The backups of a direct world and who keeps them (RDR-027, "B. Reconcile on takeover"; RDR-025, "Direct handover").
 * The pure logic that states the keepers' rules is {@code consensus.direct.DirectNode}. A hosts regions A1 and A2, B
 * hosts B1, C hosts C1; D and E join where a test needs them; P is a padding member. All nodes apply the same log, and
 * every batch and message goes through its bytes.
 */
@Timeout(60)
class DirectKeepersTest {

    private static final long   RUN_A = 10, RUN_B = 20, RUN_C = 30, RUN_D = 50, RUN_E = 60, RUN_P = 40;
    private static final Digest D = World.digest("D"), E = World.digest("E");
    private static final UUID   A1 = new UUID(0, 1), A2 = new UUID(0, 2), B1 = new UUID(0, 3), C1 = new UUID(0, 4);
    private static final UUID   WORLD = new UUID(0x5eed, 1);

    private final TestClock                  clock  = new TestClock(1000);
    private final OwnershipMaps              maps   = new OwnershipMaps(WorldKind.DIRECT);
    private final Map<Digest, Node>          nodes  = new LinkedHashMap<>();
    private final Set<Digest>                view   = new HashSet<>();
    /** Nodes that get no message, and nodes that send none. */
    private final Set<Digest>                deaf   = new HashSet<>();
    private final Set<Digest>                mute   = new HashSet<>();
    private final Set<Digest>                padded = new HashSet<>(Set.of(P));
    private       long                       height;

    private final class Node {
        final Digest        self;
        final DirectBackups backups;
        final RegionStates  states;
        Outbox              outbox;
        long                tick;

        Node(Digest self, long run) {
            this.self = self;
            this.backups = new DirectBackups(self, BackupTimes.DEFAULT, clock);
            this.states = new RegionStates(self);
            this.outbox = Outbox.start(run);
        }

        long run() {
            return outbox.run();
        }
    }

    // The world.

    private static List<PlacementEntry> regions() {
        return List.of(new PlacementEntry(A1, cell(1), A), new PlacementEntry(A2, cell(2), A),
                       new PlacementEntry(B1, cell(3), B), new PlacementEntry(C1, cell(4), C));
    }

    private static long firstRun(Digest node) {
        return node.equals(A) ? RUN_A : node.equals(B) ? RUN_B : node.equals(C) ? RUN_C
        : node.equals(D) ? RUN_D : node.equals(E) ? RUN_E : RUN_P;
    }

    /** A seeds and opens first, then the others that are named. All are in the view. */
    private void start(Digest... others) {
        join(A);
        for (var node : others) {
            join(node);
        }
    }

    private Node join(Digest self) {
        var node = new Node(self, firstRun(self));
        nodes.put(self, node);
        view.add(self);
        open(node);
        return node;
    }

    private void open(Node node) {
        var seed = node.self.equals(A) && !maps.placement().isSeeded() ? regions() : List.<PlacementEntry>of();
        var decision = decide(node, node.backups.confirmed(node.run()), seed, false);
        node.outbox = decision.outbox();
        decision.submit().forEach(this::apply);
    }

    /** The node's process starts again: it holds nothing of what it had, and opens its next run. */
    private Node restart(Digest self) {
        var node = new Node(self, maps.ownership().node(self).orElseThrow().run() + 1);
        nodes.put(self, node);
        open(node);
        return node;
    }

    private Node node(Digest self) {
        return nodes.get(self);
    }

    private ApplyResult apply(Batch batch) {
        var result = maps.apply(OwnershipCodec.decode(OwnershipCodec.encode(batch), WorldKind.DIRECT), ++height);
        var restored = OwnershipMaps.restore(maps.checkpoint(), height, WorldKind.DIRECT);
        assertArrayEquals(maps.checkpoint(), restored.checkpoint(), "a checkpoint holds all of the maps");
        for (var node : nodes.values()) {
            node.states.applied(result, maps, node.run(), r -> List.of(), new HandoverStates(node.self));
            node.backups.applied(maps);
        }
        return result;
    }

    private SubmitRule.Decision decide(Node node, SubmitRule.Confirmed confirmed, List<PlacementEntry> seed,
                                       boolean beatDue) {
        var reporting = new Outbox(node.outbox.run(), node.outbox.nextSequence(), maps.applications(),
                                   node.outbox.undecided(), node.outbox.heldRemovals());
        var view = new RunRule.NodeView(true, node.self, maps, reporting, new HandoverStates(node.self), node.states,
                                        Set.of(), true);
        var members = Set.of(A, B, C, D);
        var created = new CreatedEntities(new TestClock(1000L)).snapshot();
        return SubmitRule.decide(
        new SubmitRule.Inputs(view, created, Map.of(), padded.contains(node.self), seed, null, node.run(), null,
                              node.tick, List.of(), List.of(), List.of(), confirmed,
                              RegionsToGive.Now.NOTHING, beatDue, Batch.Mark.NONE, List.of(), Set.of(), members,
                              members, 4, 1 << 16, seed.isEmpty() ? null : WORLD, List.of(), List.of()));
    }

    /** What the node would submit now, with what it has of its backups. It is not applied. */
    private Batch next(Digest self) {
        var node = node(self);
        var decision = decide(node, node.backups.confirmed(node.run()), List.of(), false);
        node.outbox = decision.outbox();
        return decision.newBatch();
    }

    /** The node decides, and what it submits is applied. */
    private Batch submit(Digest self) {
        var batch = next(self);
        if (batch != null) {
            apply(batch);
        }
        return batch;
    }

    /** One backup of the node, sent, and its keepers' answers back. */
    private Backup backup(Digest self) {
        var node = node(self);
        node.states.takeUp(maps, node.run());
        var backup = node.states.backup(++node.tick, maps, node.run(), r -> List.of(), new HandoverStates(self));
        deliver(self, node.backups.made(backup, maps, view));
        return backup;
    }

    private void deliver(Digest from, List<Backups.Send> sends) {
        for (var send : sends) {
            if (deaf.contains(send.target())) {
                continue;
            }
            var to = node(send.target());
            var message = OwnershipCodec.decodeMessage(OwnershipCodec.encodeMessage(send.message(), WORLD), WORLD);
            switch (message) {
                case Backup backup -> {
                    var answers = to.backups.keep(from, backup, to.run(), maps);
                    if (!mute.contains(to.self)) {
                        deliver(to.self, answers);
                    }
                }
                case BackupKept kept -> to.backups.kept(from, kept, maps);
                default -> fail("not expected: " + message);
            }
        }
    }

    /** One backup of the node that all its keepers answer, its batch applied. */
    private Backup confirmed(Digest self) {
        var backup = backup(self);
        submit(self);
        return backup;
    }

    private Keepers keepersOf(Digest self) {
        return maps.ownership().confirmation(self, node(self).run()).orElseThrow().keepers();
    }

    /** Whether the keeper holds that backup of the node's run. */
    private boolean holds(Digest keeper, Digest node, long run, long tick) {
        return node(keeper).backups.kept(node, run, tick).isPresent();
    }

    private Set<Digest> targets(List<Backups.Send> sends) {
        return sends.stream().map(Backups.Send::target).collect(Collectors.toSet());
    }

    private Hosting hosting(UUID region) {
        return maps.placement().hosting(region).orElseThrow();
    }

    private Digest hostOf(UUID region) {
        return maps.placement().get(region).orElseThrow().node();
    }

    /** The silent entries of the other members end the node's run. */
    private void evict(Digest dead) {
        var silent = new Silent(dead, node(dead).run(), maps.ownership().node(dead).orElseThrow().beats());
        for (var witness : nodes.values()) {
            if (!witness.self.equals(dead) && !maps.ownership().isEvicted(dead)
                && maps.ownership().isCurrent(witness.self, witness.run())) {
                var reporting = new BatchId(witness.self, witness.run(), 1000 + height);
                apply(new Batch(Batch.DIRECT_FORMAT, reporting, false, List.of(), null, 0, List.of(), List.of(),
                                List.of(), List.of(), List.of(silent), RegionItems.NONE, 0));
            }
        }
        assertTrue(maps.ownership().isEvicted(dead));
        view.remove(dead);
    }

    private long sequence = 500;

    private ApplyResult say(Digest self, RegionItems items) {
        return apply(new Batch(Batch.DIRECT_FORMAT, new BatchId(self, node(self).run(), ++sequence), false, List.of(),
                               null, 0, List.of(), List.of(), List.of(), List.of(), List.of(), items, 0));
    }

    private void takeOver(Digest leader, Digest dead, long run, Digest target) {
        say(leader, new RegionItems(null, Keepers.NONE, List.of(), null,
                                    List.of(Takeovers.of(new Takeovers.Due(dead, run), maps, null, List.of(target)))));
    }

    /** The backup that the region waits for, asked of the keepers, as its host would. */
    private Backup fetch(Digest host, UUID region) {
        var wait = hosting(region).awaited();
        var ask = new BackupAsk(wait.from(), wait.run(), wait.backup());
        for (var keeper : nodes.values()) {
            if (keeper.self.equals(host) || !view.contains(keeper.self)) {
                continue;
            }
            for (var send : keeper.backups.asked(host, ask, keeper.run(), maps)) {
                var answer = (BackupAnswer) OwnershipCodec.decodeMessage(
                OwnershipCodec.encodeMessage(send.message(), WORLD), WORLD);
                if (answer.backup() != null) {
                    return answer.backup();
                }
            }
        }
        return fail("nobody has " + ask);
    }

    // The first backup of a world.

    @Test
    void aRegionThatHasNoBackupYetIsTakenUpEmptyAndGoesIntoTheBackup() {
        start(B, C, D);
        var a = node(A);
        var ready = a.states.takeUp(maps, RUN_A);
        assertEquals(List.of(new RegionState(A1, hosting(A1).epoch(), List.of()),
                             new RegionState(A2, hosting(A2).epoch(), List.of())), ready);
        assertTrue(a.states.has(A1, hosting(A1)));
        assertEquals(List.of(), a.states.takeUp(maps, RUN_A), "once");
        var backup = a.states.backup(1, maps, RUN_A, r -> List.of(), new HandoverStates(A));
        assertEquals(Set.of(A1, A2), backup.regions()
                                           .stream()
                                           .map(RegionState::region)
                                           .collect(Collectors.toSet()));
    }

    @Test
    void oneBatchSaysTheConfirmedBackupWithItsKeepersAndEveryArrival() {
        start(B, C, D);
        backup(A);
        var batch = next(A);
        var items = batch.regions();
        assertEquals(new BackupName(1, height), items.confirmed());
        var named = keepersChosenFor(A, B, C, D);
        assertEquals(runsOf(named), items.keepers().runs());
        assertEquals(Set.of(new RegionArrival(A1, hosting(A1).epoch(), 1),
                            new RegionArrival(A2, hosting(A2).epoch(), 1)), Set.copyOf(items.arrivals()));
        var applied = apply(batch);
        assertEquals(List.of(), applied.regionsSkipped());
        assertNull(hosting(A1).awaited(), "the waits for a first backup are over");
        assertNull(hosting(A2).awaited());
        assertEquals(1, maps.base(A1).orElseThrow().backup().name().tick());
    }

    private static List<Digest> keepersChosenFor(Digest node, Digest... view) {
        return Backups.keepers(node, List.of(view));
    }

    // Who is chosen.

    @Test
    void theKeepersAreTwoOpenNodesThatAreNoPaddingInRendezvousOrder() {
        // a padding member that the rendezvous order would put first
        var padding = IntStream.range(0, 1000)
                               .mapToObj(i -> World.digest("P" + i))
                               .filter(p -> keepersChosenFor(A, B, C, D, p).getFirst().equals(p))
                               .findFirst()
                               .orElseThrow();
        padded.add(padding);
        start(B, C, D, padding);
        assertTrue(maps.ownership().isPadding(padding));
        view.add(E); // in the view, and it has opened no run
        var a = node(A);
        a.states.takeUp(maps, RUN_A);
        var sends = a.backups.made(a.states.backup(1, maps, RUN_A, r -> List.of(), new HandoverStates(A)), maps, view);
        assertEquals(keepersChosenFor(A, B, C, D), sends.stream().map(Backups.Send::target).toList());
    }

    @Test
    void aViewWithFewerNodesThanTheMapsAskForMakesNoBackupAndDoesNotLoop() {
        start(B, C);
        var all = Set.copyOf(view);
        view.remove(C);
        var a = node(A);
        assertTrue(a.backups.due(RUN_A, maps, view));
        backup(A);
        assertNull(a.backups.confirmed(RUN_A).name());
        assertFalse(a.backups.due(RUN_A, maps, view), "not at every tick");
        clock.advance(1000);
        assertTrue(a.backups.due(RUN_A, maps, view), "at the interval it tries again");
        backup(A);
        assertFalse(a.backups.due(RUN_A, maps, view));
        view.addAll(all);
        assertTrue(a.backups.due(RUN_A, maps, view), "and at once when two can be named");
    }

    @Test
    void withOneOtherOpenNodeOneKeeperIsNamedAndItsConfirmationTaken() {
        start(B);
        var backup = confirmed(A);
        assertEquals(Map.of(B, RUN_B), keepersOf(A).runs());
        assertEquals(backup.name(), maps.base(A1).orElseThrow().backup().name());
    }

    @Test
    void withoutAnyOtherOpenNodeNothingIsSentAndWithOneAgainItGoesOnAtOnce() {
        start();
        var a = node(A);
        backup(A);
        assertNull(a.backups.confirmed(RUN_A).name());
        assertEquals(Optional.empty(), a.backups.age(RUN_A, maps));
        clock.advance(500);
        assertFalse(a.backups.due(RUN_A, maps, view));
        join(B);
        assertTrue(a.backups.due(RUN_A, maps, view));
        confirmed(A);
        assertNull(hosting(A1).awaited());
    }

    // Due at once.

    @Test
    void aNewBackupIsDueAtOnceWhenAKeeperRunEnds() {
        start(B, C, D);
        var a = node(A);
        confirmed(A);
        assertFalse(a.backups.due(RUN_A, maps, view));
        restart(keepersChosenFor(A, B, C, D).getFirst());
        assertTrue(a.backups.due(RUN_A, maps, view));
    }

    @Test
    void aNewBackupIsDueAtOnceWhenASecondKeeperBecomesPossible() {
        start(B);
        var a = node(A);
        confirmed(A);
        assertFalse(a.backups.due(RUN_A, maps, view));
        join(C);
        assertTrue(a.backups.due(RUN_A, maps, view));
    }

    // Answers.

    @Test
    void anAnswerCountsOnlyFromANamedKeeperForThisRunAndAnOpenKeeperRun() {
        start(B, C, D);
        mute.addAll(List.of(B, C, D));
        var backup = backup(A);
        var a = node(A);
        var named = keepersChosenFor(A, B, C, D);
        var one = named.getFirst();
        var two = named.getLast();
        var other = Set.of(B, C, D).stream().filter(n -> !named.contains(n)).findFirst().orElseThrow();
        var run1 = node(one).run();
        var run2 = node(two).run();
        a.backups.kept(other, new BackupKept(RUN_A, backup.name(), node(other).run()), maps);
        a.backups.kept(one, new BackupKept(RUN_A + 1, backup.name(), run1), maps);
        a.backups.kept(two, new BackupKept(RUN_A, new BackupName(1, 99), run2), maps);
        assertNull(a.backups.confirmed(RUN_A).name());
        a.backups.kept(one, new BackupKept(RUN_A, backup.name(), run1), maps);
        a.backups.kept(two, new BackupKept(RUN_A + 1, backup.name(), run2), maps);
        assertNull(a.backups.confirmed(RUN_A).name(), "one of two");
        restart(two);
        a.backups.kept(two, new BackupKept(RUN_A, backup.name(), run2), maps);
        assertNull(a.backups.confirmed(RUN_A).name(), "the run in which it said it is over");
        a.backups.kept(two, new BackupKept(RUN_A, backup.name(), node(two).run()), maps);
        assertEquals(backup.name(), a.backups.confirmed(RUN_A).name());
        assertEquals(new Keepers(Map.of(one, run1, two, node(two).run())), a.backups.confirmed(RUN_A).keepers());
    }

    @Test
    void theNewestBackupThatAllKeepersAnsweredIsTheOneToConfirm() {
        start(B, C, D);
        var a = node(A);
        mute.addAll(List.of(B, C, D));
        var first = backup(A);
        var second = backup(A);
        var named = keepersChosenFor(A, B, C, D);
        for (var keeper : named) {
            a.backups.kept(keeper, new BackupKept(RUN_A, second.name(), node(keeper).run()), maps);
        }
        assertEquals(second.name(), a.backups.confirmed(RUN_A).name());
        for (var keeper : named) {
            a.backups.kept(keeper, new BackupKept(RUN_A, first.name(), node(keeper).run()), maps);
        }
        assertEquals(second.name(), a.backups.confirmed(RUN_A).name(), "an older one does not replace it");
    }

    // What a keeper holds.

    /** Backup n is confirmed; the keeper answered n+1 and then got n+2; n+1 alone is confirmed; then the node dies. */
    @Test
    void aKeeperKeepsEveryBackupThatMayStillBeConfirmed() {
        start(B, C, D);
        var first = confirmed(A);
        var named = keepersChosenFor(A, B, C, D);
        var second = backup(A);
        var third = backup(A);
        for (var keeper : named) {
            assertTrue(holds(keeper, A, RUN_A, first.name().tick()));
            assertTrue(holds(keeper, A, RUN_A, second.name().tick()));
            assertTrue(holds(keeper, A, RUN_A, third.name().tick()));
        }
        // the node's batch has the newest, which the log refuses for none; say the second only
        say(A, new RegionItems(second.name(), new Keepers(runsOf(named)), List.of(), null, List.of()));
        for (var keeper : named) {
            assertFalse(holds(keeper, A, RUN_A, first.name().tick()), "a newer one is confirmed");
            assertTrue(holds(keeper, A, RUN_A, second.name().tick()));
            assertTrue(holds(keeper, A, RUN_A, third.name().tick()), "it may still be confirmed");
        }
        evict(A); // it dies, and what the log confirmed is there
        takeOver(named.getFirst(), A, RUN_A, named.getFirst());
        assertEquals(second.name(), fetch(named.getFirst(), A1).name());
    }

    private Map<Digest, Long> runsOf(List<Digest> of) {
        var runs = new HashMap<Digest, Long>();
        of.forEach(n -> runs.put(n, node(n).run()));
        return runs;
    }

    @Test
    void aBackupThatComesLateIsKeptWhileItMayStillBeConfirmed() {
        start(B, C, D);
        var keeper = keepersChosenFor(A, B, C, D).getFirst();
        var a = node(A);
        a.states.takeUp(maps, RUN_A);
        var one = a.states.backup(1, maps, RUN_A, r -> List.of(), new HandoverStates(A));
        var two = a.states.backup(2, maps, RUN_A, r -> List.of(), new HandoverStates(A));
        var held = node(keeper).backups;
        assertEquals(1, held.keep(A, two, node(keeper).run(), maps).size());
        assertEquals(1, held.keep(A, one, node(keeper).run(), maps).size(), "late, and not yet behind a confirmed one");
        assertTrue(holds(keeper, A, RUN_A, 1));
        say(A, new RegionItems(two.name(), new Keepers(runsOf(keepersChosenFor(A, B, C, D))), List.of(), null,
                               List.of()));
        assertFalse(holds(keeper, A, RUN_A, 1));
        assertEquals(List.of(), held.keep(A, one, node(keeper).run(), maps), "behind the confirmed one");
        assertEquals(1, held.keep(A, two, node(keeper).run(), maps).size(), "the confirmed one again, and answered");
    }

    @Test
    void aKeeperWithoutAnOpenRunKeepsAndDoesNotAnswer() {
        start(B, C, D);
        var a = node(A);
        a.states.takeUp(maps, RUN_A);
        var backup = a.states.backup(1, maps, RUN_A, r -> List.of(), new HandoverStates(A));
        var stranger = new DirectBackups(E, BackupTimes.DEFAULT, clock);
        assertEquals(List.of(), stranger.keep(A, backup, RUN_E, maps));
        assertTrue(stranger.kept(A, RUN_A, 1).isPresent());
    }

    @Test
    void aKeeperTakesNothingOfAClosedRunAndKeepsWhatTheMapsName() {
        start(B, C, D);
        var first = confirmed(A);
        var keeper = keepersChosenFor(A, B, C, D).getFirst();
        var second = backup(A); // not confirmed
        var late = node(A).states.backup(9, maps, RUN_A, r -> List.of(), new HandoverStates(A));
        evict(A);
        assertEquals(List.of(), node(keeper).backups.keep(A, late, node(keeper).run(), maps));
        assertFalse(holds(keeper, A, RUN_A, 9));
        assertTrue(holds(keeper, A, RUN_A, first.name().tick()), "the regions wait for it");
        assertTrue(holds(keeper, A, RUN_A, second.name().tick()), "dropped only when a newer one is confirmed");
        var target = Set.of(B, C, D).stream().filter(n -> !n.equals(keeper)).findFirst().orElseThrow();
        takeOver(keeper, A, RUN_A, target);
        assertTrue(holds(keeper, A, RUN_A, first.name().tick()));
        node(target).states.receive(fetch(target, A1));
        confirmed(target); // the target's own backup has them: nothing is based on A's run any more
        assertNull(hosting(A1).awaited());
        assertNull(hosting(A2).awaited());
        assertFalse(holds(keeper, A, RUN_A, first.name().tick()));
        assertFalse(holds(keeper, A, RUN_A, second.name().tick()));
    }

    /** The base of a stopped region is a backup of a run that no later backup replaces. */
    @Test
    void theBaseOfAStoppedRegionStaysThroughManyBackupsOfOthers() {
        start(B, C, D, E);
        var first = confirmed(A);
        var named = keepersChosenFor(A, B, C, D, E);
        var target = Set.of(B, C, D, E).stream().filter(n -> !named.contains(n)).findFirst().orElseThrow();
        var cutOff = node(named.getFirst());
        evict(A);
        takeOver(target, A, RUN_A, target);
        var base = maps.base(A1).orElseThrow().backup();
        named.forEach(this::evict);
        var answered = new HashMap<Digest, Long>();
        nodes.values()
             .stream()
             .filter(n -> !n.self.equals(target) && maps.ownership().isCurrent(n.self, n.run()))
             .forEach(n -> answered.put(n.self, n.run()));
        say(target, new RegionItems(null, Keepers.NONE, List.of(), null, List.of(),
                                    List.of(new RegionStop(A1, hosting(A1).epoch(), base, answered)), List.of()));
        assertTrue(hosting(A1).isStopped());
        for (int i = 0; i < 20; i++) {
            confirmed(target);
        }
        assertTrue(cutOff.backups.kept(A, RUN_A, first.name().tick()).isPresent(), "its process has it still");
    }

    // Asking a keeper.

    @Test
    void aKeeperGivesAnyBackupThatItHoldsByNameOnceTheRunIsOver() {
        start(B, C, D);
        var first = confirmed(A);
        var second = backup(A);
        var keeper = keepersChosenFor(A, B, C, D).getFirst();
        var held = node(keeper).backups;
        var ask = new BackupAsk(A, RUN_A, first.name());
        assertEquals(List.of(), held.asked(E, ask, node(keeper).run(), maps), "while the run is open");
        evict(A);
        assertEquals(new BackupAnswer(ask, first, node(keeper).run()),
                     held.asked(E, ask, node(keeper).run(), maps).getFirst().message());
        var later = new BackupAsk(A, RUN_A, second.name());
        assertEquals(new BackupAnswer(later, second, node(keeper).run()),
                     held.asked(E, later, node(keeper).run(), maps).getFirst().message());
        var newest = new BackupAsk(A, RUN_A, null);
        assertEquals(new BackupAnswer(newest, second, node(keeper).run()),
                     held.asked(E, newest, node(keeper).run(), maps).getFirst().message());
        var unknown = new BackupAsk(A, RUN_A, new BackupName(1, 99));
        assertEquals(new BackupAnswer(unknown, null, node(keeper).run()),
                     held.asked(E, unknown, node(keeper).run(), maps).getFirst().message());
        assertEquals(List.of(), held.asked(E, ask, node(keeper).run() + 1, maps), "a keeper without that run");
    }

    // The node's own copies.

    @Test
    void theNodeKeepsItsOwnCopiesUntilANewerOneIsConfirmed() {
        start(B, C, D);
        var a = node(A);
        mute.addAll(List.of(B, C, D));
        var first = backup(A);
        var second = backup(A);
        assertEquals(Optional.of(first), a.backups.own(RUN_A, 1));
        assertEquals(Optional.of(second), a.backups.own(RUN_A, 2));
        say(A, new RegionItems(second.name(), new Keepers(runsOf(keepersChosenFor(A, B, C, D))), List.of(), null,
                               List.of()));
        assertEquals(Optional.empty(), a.backups.own(RUN_A, 1));
        assertEquals(Optional.of(second), a.backups.own(RUN_A, 2), "the confirmed one is still needed");
    }

    @Test
    void whatTheNodeHasOfItsBackupsGoesWithItsRun() {
        start(B, C, D);
        var a = node(A);
        var backup = backup(A);
        assertEquals(backup.name(), a.backups.confirmed(RUN_A).name());
        assertNull(a.backups.confirmed(RUN_A + 1).name());
        assertEquals(Optional.empty(), a.backups.own(RUN_A + 1, backup.name().tick()));
        assertTrue(a.backups.due(RUN_A + 1, maps, view));
    }

    // The age.

    @Test
    void theAgeIsThatOfTheLastConfirmedBackupAndGrowsWhileNothingElseIsConfirmed() {
        start(B, C, D);
        var a = node(A);
        assertEquals(Optional.empty(), a.backups.age(RUN_A, maps));
        backup(A);
        clock.advance(300);
        assertEquals(Optional.empty(), a.backups.age(RUN_A, maps), "the log has not confirmed it");
        submit(A);
        assertEquals(Optional.of(Duration.ofMillis(300)), a.backups.age(RUN_A, maps));
        var named = keepersChosenFor(A, B, C, D);
        backup(A);
        restart(named.getFirst());
        submit(A); // the log refuses it: a keeper of it has started again
        assertEquals(1, maps.ownership().confirmed(A, RUN_A).orElseThrow().tick());
        clock.advance(2000);
        assertEquals(Optional.of(Duration.ofMillis(2300)), a.backups.age(RUN_A, maps));
        evict(A);
        assertEquals(Optional.empty(), restart(A).backups.age(RUN_A + 1, maps));
    }

    @Test
    void aBackupThatNoCallTakesIsReportedByName() {
        start(B, C, D);
        var a = node(A);
        var small = new Backup(A, RUN_A, new BackupName(1, 1), List.of(new RegionState(A1, 0, residents(1))), List.of(),
                               List.of());
        a.backups.made(small, maps, view);
        assertEquals(Optional.empty(), a.backups.tooBig());
        var big = new Backup(A, RUN_A, new BackupName(2, 1), List.of(new RegionState(A1, 0, residents(80_000))),
                             List.of(), List.of());
        a.backups.made(big, maps, view);
        assertEquals(Optional.of(big.name()), a.backups.tooBig());
    }

    private static List<RegionState.Resident> residents(int count) {
        return IntStream.range(0, count)
                        .mapToObj(i -> new RegionState.Resident("e" + i, 0, TestNode.state(i), false))
                        .toList();
    }

    // The confirmation makes a batch.

    @Test
    void aConfirmationMakesABatchByItselfOnce() {
        start(B, C, D);
        backup(A);
        var batch = next(A);
        assertNotNull(batch, "no beat is due and nothing else waits");
        assertNull(next(A), "not again while it is undecided");
        apply(batch);
        assertNull(next(A), "and not after");
        var newer = backup(A); // no region waits: the confirmation is all that there is to say
        var alone = next(A).regions();
        assertEquals(newer.name(), alone.confirmed());
        assertEquals(List.of(), alone.arrivals());
    }

    @Test
    void aConfirmationThatTheMapsWouldRefuseMakesNoBatchAndTakesNoArrival() {
        start(B, C, D);
        backup(A);
        restart(keepersChosenFor(A, B, C, D).getFirst());
        assertNull(next(A));
        var beat = decide(node(A), node(A).backups.confirmed(RUN_A), List.of(), true).newBatch();
        assertEquals(RegionItems.NONE, beat.regions());
    }

    /** The arrival goes with the backup that has the region: one that is not in it, at that epoch, is not said. */
    @Test
    void anArrivalIsSaidOnlyForARegionThatTheBackupHasAtItsEpoch() {
        start(B, C, D);
        var a = node(A);
        a.states.takeUp(maps, RUN_A);
        var without = new Backup(A, RUN_A, new BackupName(++a.tick, height),
                                 List.of(new RegionState(A1, hosting(A1).epoch(), List.of()),
                                         new RegionState(A2, hosting(A2).epoch() + 1, List.of())), List.of(),
                                 List.of());
        deliver(A, a.backups.made(without, maps, view));
        assertEquals(List.of(new RegionArrival(A1, hosting(A1).epoch(), 1)), next(A).regions().arrivals());
    }

    @Test
    void aRefusedArrivalIsSaidAgainUntilTheWaitEnds() {
        start(B, C, D);
        backup(A);
        var batch = next(A);
        var keeper = keepersChosenFor(A, B, C, D).getFirst();
        restart(keeper);
        var applied = apply(batch);
        assertEquals(3, applied.regionsSkipped().size(), "the confirmation and both arrivals");
        assertNotNull(hosting(A1).awaited());
        confirmed(A);
        assertNull(hosting(A1).awaited());
        assertNull(hosting(A2).awaited());
    }

    /**
     * A second batch does not repeat the arrivals of the first while that is undecided. If the log then refuses the
     * first and takes the second, the arrivals are said on the backup that the log has now, without waiting for another.
     */
    @Test
    void anArrivalThatFellWithAnEarlierBatchIsSaidOnTheBackupThatTheLogHasNow() {
        start(B, C, D);
        backup(A);
        var first = next(A);
        restart(keepersChosenFor(A, B, C, D).getFirst());
        var newer = backup(A);
        var second = next(A);
        assertEquals(newer.name(), second.regions().confirmed());
        assertEquals(List.of(), second.regions().arrivals(), "the first batch says them, and is undecided");
        apply(first);
        apply(second);
        assertNotNull(hosting(A1).awaited());
        var third = next(A).regions();
        assertNull(third.confirmed(), "the log has it");
        assertEquals(Set.of(new RegionArrival(A1, hosting(A1).epoch(), newer.name().tick()),
                            new RegionArrival(A2, hosting(A2).epoch(), newer.name().tick())),
                     Set.copyOf(third.arrivals()));
    }

    // A region that still waits.

    @Test
    void aHeldRegionThatStillWaitsGoesIntoTheBackupAndThenEndsItsWait() {
        start(B, C, D);
        confirmed(A);
        confirmed(B); // their own regions wait for nothing any more
        confirmed(C);
        var keeper = keepersChosenFor(A, B, C, D).getFirst();
        var target = Set.of(B, C, D).stream().filter(n -> !n.equals(keeper)).findFirst().orElseThrow();
        evict(A);
        takeOver(keeper, A, RUN_A, target);
        var t = node(target);
        t.states.receive(fetch(target, A1));
        var ready = t.states.takeUp(maps, t.run());
        assertEquals(Set.of(A1, A2), ready.stream().map(RegionState::region).collect(Collectors.toSet()));
        assertNotNull(hosting(A1).awaited(), "it still waits");
        var backup = backup(target);
        assertTrue(backup.region(A1, hosting(A1).epoch()).isPresent());
        assertEquals(maps.bases(), backup.bases(), "the bases of the maps as they are now");
        assertEquals(A, backup.bases().get(A1).node(), "that of the region that waits is the one that it waits for");
        submit(target);
        assertNull(hosting(A1).awaited());
        assertEquals(target, maps.base(A1).orElseThrow().backup().node());
    }

    @Test
    void theBasesInABackupAreThoseOfTheMapsStoppedRegionsIncluded() {
        start(B, C, D, E);
        confirmed(A);
        var named = keepersChosenFor(A, B, C, D, E);
        var target = Set.of(B, C, D, E).stream().filter(n -> !named.contains(n)).findFirst().orElseThrow();
        evict(A);
        takeOver(target, A, RUN_A, target);
        var base = maps.base(A1).orElseThrow().backup();
        named.forEach(this::evict);
        var answered = new HashMap<Digest, Long>();
        nodes.values()
             .stream()
             .filter(n -> !n.self.equals(target) && maps.ownership().isCurrent(n.self, n.run()))
             .forEach(n -> answered.put(n.self, n.run()));
        say(target, new RegionItems(null, Keepers.NONE, List.of(), null, List.of(),
                                    List.of(new RegionStop(A1, hosting(A1).epoch(), base, answered)), List.of()));
        var backup = node(target).states.backup(1, maps, node(target).run(), r -> List.of(),
                                                new HandoverStates(target));
        assertEquals(base, backup.bases().get(A1));
        assertEquals(maps.bases(), backup.bases());
    }

    // Messages.

    @Test
    void aMessageOfADirectWorldIsOfItsFormatAndWorld() {
        var message = new BackupKept(RUN_A, new BackupName(1, 2), RUN_B);
        var bytes = OwnershipCodec.encodeMessage(message, WORLD);
        assertEquals(message, OwnershipCodec.decodeMessage(bytes, WORLD));
        assertThrows(IllegalArgumentException.class, () -> OwnershipCodec.decodeMessage(bytes, new UUID(1, 1)));
        assertThrows(UnknownBatchFormatException.class, () -> OwnershipCodec.decodeMessage(bytes));
        var logged = OwnershipCodec.encodeMessage(new BackupKept(RUN_A, new BackupName(1, 2)));
        assertThrows(UnknownBatchFormatException.class, () -> OwnershipCodec.decodeMessage(logged, WORLD));
    }

    @Test
    void anAnswerSaysTheRunOfTheNodeThatGivesIt() throws com.google.protobuf.InvalidProtocolBufferException {
        var ask = new BackupAsk(A, RUN_A, new BackupName(1, 2));
        var answer = new BackupAnswer(ask, null, RUN_C);
        assertEquals(answer, OwnershipCodec.decodeMessage(OwnershipCodec.encodeMessage(answer, WORLD), WORLD));
        // A message of a world whose log names no keepers says none, and its bytes are as they were.
        var logged = OwnershipCodec.encodeMessage(new BackupKept(RUN_A, new BackupName(1, 2)));
        var expected = NodeMessageRecord.newBuilder()
                                        .setFormat(Batch.FORMAT)
                                        .setKept(BackupKeptRecord.newBuilder()
                                                                 .setRun(RUN_A)
                                                                 .setName(BackupRecord.newBuilder()
                                                                                      .setTick(1)
                                                                                      .setHeight(2)))
                                        .build();
        assertArrayEquals(expected.toByteArray(), logged);
        var plain = BackupAnswerRecord.parseFrom(
        NodeMessageRecord.parseFrom(OwnershipCodec.encodeMessage(new BackupAnswer(ask, null))).getAnswer()
                         .toByteArray());
        assertEquals(0, plain.getKeeperRun());
    }

    // The log.

    /** A run that a confirmation or a wait may name stays known, however often its node starts again. */
    @Test
    void aClosedRunIsNeverPruned() {
        start(B, C, D);
        var node = node(B);
        for (int i = 0; i < 12; i++) {
            node = restart(B);
        }
        var closed = maps.ownership().node(B).orElseThrow().closed();
        assertEquals(IntStream.range(0, 12).mapToObj(i -> RUN_B + i).collect(Collectors.toSet()),
                     Set.copyOf(closed));
    }
}
