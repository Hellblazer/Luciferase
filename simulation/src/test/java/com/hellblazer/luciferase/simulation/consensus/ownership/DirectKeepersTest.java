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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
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
import java.util.stream.LongStream;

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
    /** The maps of the nodes that have applied less of the log than the others. */
    private final Map<Digest, OwnershipMaps> behind = new HashMap<>();

    private final class Node {
        final Digest        self;
        final DirectBackups backups;
        final RegionStates  states;
        Outbox              outbox;
        long                tick;

        Node(Digest self, long run) {
            this(self, run, new DirectBackups(self, BackupTimes.DEFAULT, clock));
        }

        Node(Digest self, long run, DirectBackups backups) {
            this.self = self;
            this.backups = backups;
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
        return restart(self, maps.ownership().node(self).orElseThrow().run() + 1);
    }

    /** The same with a run of that number: runs are drawn by chance, and a later one need not be higher. */
    private Node restart(Digest self, long run) {
        var node = new Node(self, run);
        nodes.put(self, node);
        open(node);
        return node;
    }

    /** The node's run ends and it opens another, and its process still holds the backups that it had. */
    private Node reopen(Digest self) {
        var node = new Node(self, maps.ownership().node(self).orElseThrow().run() + 1, node(self).backups);
        nodes.put(self, node);
        open(node);
        return node;
    }

    private Node node(Digest self) {
        return nodes.get(self);
    }

    private OwnershipMaps mapsOf(Digest self) {
        return behind.getOrDefault(self, maps);
    }

    /** From here on the node has the maps as they are now, until it catches up. */
    private void fallBehind(Digest self) {
        behind.put(self, OwnershipMaps.restore(maps.checkpoint(), height, WorldKind.DIRECT));
    }

    private void catchUp(Digest self) {
        behind.remove(self);
        node(self).backups.applied(maps);
    }

    private ApplyResult apply(Batch batch) {
        var result = maps.apply(OwnershipCodec.decode(OwnershipCodec.encode(batch), WorldKind.DIRECT), ++height);
        var restored = OwnershipMaps.restore(maps.checkpoint(), height, WorldKind.DIRECT);
        assertArrayEquals(maps.checkpoint(), restored.checkpoint(), "a checkpoint holds all of the maps");
        for (var node : nodes.values()) {
            node.states.applied(result, maps, node.run(), r -> List.of(), new HandoverStates(node.self));
            node.backups.applied(mapsOf(node.self));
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

    /**
     * The node takes up what it can, and starts every region that waits for a backup that it has fetched, here without
     * the lists of the crossing logic, which these tests are not about.
     *
     * @return the regions that it started
     */
    private List<UUID> startWhatItCan(Digest self) {
        var node = node(self);
        node.states.takeUp(maps, node.run());
        var started = new ArrayList<UUID>();
        for (var region : maps.placement().hostedBy(self, node.run())) {
            var hosting = maps.placement().hosting(region).orElseThrow();
            var wait = hosting.awaited();
            if (wait != null && wait.held() && !wait.isNoBackupYet() && !node.states.has(region, hosting)
                && node.states.fetched(new BaseName(wait.from(), wait.run(), wait.backup()))
                              .flatMap(b -> b.region(region, wait.epoch()))
                              .isPresent()) {
                node.states.started(region, maps);
                started.add(region);
            }
        }
        return started;
    }

    /** One backup of the node, sent, and its keepers' answers back. */
    private Backup backup(Digest self) {
        var node = node(self);
        startWhatItCan(self);
        var backup = node.states.backup(++node.tick, maps, node.run(), r -> List.of(), new HandoverStates(self));
        deliver(self, node.backups.made(backup, mapsOf(self), view));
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
                    var answers = to.backups.keep(from, backup, to.run(), mapsOf(to.self));
                    if (!mute.contains(to.self)) {
                        deliver(to.self, answers);
                    }
                }
                case BackupKept kept -> to.backups.kept(from, kept, mapsOf(to.self));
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
            for (var send : keeper.backups.asked(host, ask, keeper.run(), maps, keeper.states)) {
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
                                    List.of(new RegionStop(A1, hosting(A1).epoch(), base, answered),
                                            new RegionStop(A2, hosting(A2).epoch(), base, answered)), List.of()));
        assertTrue(hosting(A1).isStopped());
        assertTrue(hosting(A2).isStopped(), "both: no region waits on the run any more");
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
        assertEquals(List.of(), held.asked(E, ask, node(keeper).run(), maps, node(keeper).states), "while the run is open");
        evict(A);
        assertEquals(new BackupAnswer(ask, first, node(keeper).run()),
                     held.asked(E, ask, node(keeper).run(), maps, node(keeper).states).getFirst().message());
        var later = new BackupAsk(A, RUN_A, second.name());
        assertEquals(new BackupAnswer(later, second, node(keeper).run()),
                     held.asked(E, later, node(keeper).run(), maps, node(keeper).states).getFirst().message());
        var newest = new BackupAsk(A, RUN_A, null);
        assertEquals(new BackupAnswer(newest, second, node(keeper).run()),
                     held.asked(E, newest, node(keeper).run(), maps, node(keeper).states).getFirst().message());
        var unknown = new BackupAsk(A, RUN_A, new BackupName(1, 99));
        assertEquals(new BackupAnswer(unknown, null, node(keeper).run()),
                     held.asked(E, unknown, node(keeper).run(), maps, node(keeper).states).getFirst().message());
        assertEquals(List.of(), held.asked(E, ask, node(keeper).run() + 1, maps, node(keeper).states), "a keeper without that run");
    }

    @Test
    void aKeeperTakesABackupFromItsOwnNodeOnly() {
        start(B, C, D);
        var a = node(A);
        a.states.takeUp(maps, RUN_A);
        var backup = a.states.backup(1, maps, RUN_A, r -> List.of(), new HandoverStates(A));
        var keeper = node(B);
        assertEquals(List.of(), keeper.backups.keep(C, backup, keeper.run(), maps), "another member sends it");
        assertEquals(0, keeper.backups.held(A, RUN_A));
        assertEquals(List.of(), a.backups.keep(A, backup, RUN_A, maps), "nor does a node keep for itself");
        assertEquals(0, a.backups.held(A, RUN_A));
    }

    /**
     * No entry of the log makes a wait on an older backup of a run that is open, so the base is given by hand: what the
     * maps name as a base is kept whatever is confirmed after it.
     */
    @Test
    void aKeeperHoldsWhatABaseNamesThoughALaterBackupOfTheRunIsConfirmed() {
        start(B, C, D);
        var named = keepersChosenFor(A, B, C, D);
        var keeper = node(named.getFirst()).backups;
        var first = backup(A);
        var second = backup(A);
        maps.apply(new Batch(Batch.DIRECT_FORMAT, new BatchId(A, RUN_A, ++sequence), false, List.of(), null, 0,
                             List.of(), List.of(), List.of(), List.of(), List.of(),
                             new RegionItems(second.name(), new Keepers(runsOf(named)), List.of(), null, List.of()), 0),
                   ++height);
        keeper.applied(maps, List.of(new BaseName(A, RUN_A, first.name())));
        assertTrue(holds(named.getFirst(), A, RUN_A, first.name().tick()));
        keeper.applied(maps);
        assertFalse(holds(named.getFirst(), A, RUN_A, first.name().tick()));
    }

    /**
     * The members other than A's two keepers take over one region of the dead node each.
     *
     * @return the name of the backup that both regions wait for
     */
    private BackupName shareOut(Digest one, Digest two) {
        confirmed(A);
        evict(A);
        var name = maps.ownership().confirmed(A, RUN_A).orElseThrow();
        say(ranked(B, C, D, E).getFirst(), new RegionItems(null, Keepers.NONE, List.of(), null, List.of(
        new Takeover(A, RUN_A, name, List.of(new Takeover.Taken(A1, one, false), new Takeover.Taken(A2, two, false)),
                     List.of(), List.of()))));
        assertEquals(two, hostOf(A2));
        return name;
    }

    /** The backup that the member's answer to the ask holds, or null. */
    private Backup answerOf(Digest member, BackupName name) {
        var keeper = node(member);
        var sends = keeper.backups.asked(E, new BackupAsk(A, RUN_A, name), keeper.run(), maps, keeper.states);
        return ((BackupAnswer) sends.getFirst().message()).backup();
    }

    /**
     * One host fetches the backup, then both keepers start again: the other finds the copy at the first (RDR-025, "When
     * the new host asks for a stop").
     */
    @Test
    void aHostGivesTheCopyThatItFetchedForItsOwnRegions() {
        start(B, C, D, E);
        var k = ranked(B, C, D, E);
        var one = k.get(2);
        var two = k.get(3);
        var name = shareOut(one, two);
        node(one).states.receive(fetch(one, A1));
        restart(k.get(0));
        restart(k.get(1));
        var copy = fetch(two, A2);
        assertEquals(name, copy.name());
        node(two).states.receive(copy);
        assertTrue(startWhatItCan(two).contains(A2));
    }

    /**
     * The first host has its own region confirmed in its own backup, and needs the copy no more. It still holds it, whole,
     * and gives it, for as long as the maps name the run; the copy makes it no keeper.
     */
    @Test
    void aHostHoldsTheCopyThatItFetchedForAsLongAsTheMapsNameTheRun() {
        start(B, C, D, E);
        var k = ranked(B, C, D, E);
        var one = k.get(2);
        var two = k.get(3);
        var name = shareOut(one, two);
        node(one).states.receive(fetch(one, A1));
        confirmed(one);
        assertNull(hosting(A1).awaited(), "its region has arrived on a backup of its own");
        restart(k.get(0));
        restart(k.get(1));
        var copy = fetch(two, A2);
        assertEquals(name, copy.name());
        assertTrue(node(one).backups.kept(A, RUN_A, name.tick()).isEmpty(), "what it fetched is no keeper's copy");
        node(two).states.receive(copy);
        confirmed(two);
        assertFalse(maps.names(A, RUN_A));
        confirmed(one);
        assertNull(answerOf(one, name), "the maps name the run no more");
    }

    @Test
    void aHostHoldsEveryBackupOfARunThatItHasFetched() {
        start(B, C, D, E);
        var k = ranked(B, C, D, E);
        var one = k.get(2);
        var name = shareOut(one, k.get(3));
        var fetched = fetch(one, A1);
        // It has the region too, so that only its name keeps the region from starting from it.
        var region = new RegionState(A1, hosting(A1).awaited().epoch(), List.of());
        var other = new Backup(A, RUN_A, new BackupName(name.tick() + 1, name.height()), List.of(region), List.of(),
                               List.of());
        node(one).states.receive(other);
        assertFalse(startWhatItCan(one).contains(A1),
                   "the region waits for the one that it names, and this is another");
        node(one).states.receive(fetched);
        assertEquals(fetched, answerOf(one, name));
        assertEquals(other, answerOf(one, null), "the newest without a name");
        assertTrue(startWhatItCan(one).contains(A1),
                   "and the region waits for the one that it names");
    }

    /** No base names a backup of a node that hosts nothing: its confirmed one is kept all the same. */
    @Test
    void aKeeperHoldsTheConfirmedBackupOfANodeThatHostsNothing() {
        start(B, C, D);
        var backup = confirmed(D);
        assertEquals(backup.name(), maps.ownership().confirmed(D, RUN_D).orElseThrow());
        for (var keeper : Backups.keepers(D, List.of(A, B, C))) {
            assertTrue(holds(keeper, D, RUN_D, backup.name().tick()));
        }
    }

    @Test
    void aNodeSendsBackupsOfItsOwnOnly() {
        start(B, C, D);
        var other = new Backup(B, RUN_B, new BackupName(1, 1), List.of(), List.of(), List.of());
        assertThrows(IllegalArgumentException.class, () -> node(A).backups.made(other, maps, view));
    }

    @Test
    void aLaterBackupThatOneCallTakesEndsTheReportOfATooLargeOne() {
        start(B, C, D);
        var a = node(A);
        var big = new Backup(A, RUN_A, new BackupName(1, 1), List.of(new RegionState(A1, 0, residents(80_000))),
                             List.of(), List.of());
        a.backups.made(big, maps, view);
        assertEquals(Optional.of(big.name()), a.backups.tooBig());
        clock.advance(BackupTimes.DEFAULT.interval().toMillis());
        var small = new Backup(A, RUN_A, new BackupName(2, 2), List.of(), List.of(), List.of());
        assertEquals(2, a.backups.made(small, maps, view).size());
        assertEquals(Optional.empty(), a.backups.tooBig());
    }

    /** A backup that no call takes was sent to nobody: the keepers that count for what is due are the last ones. */
    @Test
    void aBackupThatNoCallTakesLeavesWhoWasSentToLast() {
        start(B, C, D);
        var a = node(A);
        var all = Set.copyOf(view);
        send(A);
        var big = new Backup(A, RUN_A, new BackupName(2, 2), List.of(new RegionState(A1, 0, residents(80_000))),
                             List.of(), List.of());
        a.backups.made(big, maps, view);
        view.retainAll(Set.of(A));
        var small = new Backup(A, RUN_A, new BackupName(3, 3), List.of(), List.of(), List.of());
        assertEquals(List.of(), a.backups.made(small, maps, view));
        view.addAll(all);
        assertFalse(a.backups.due(RUN_A, maps, view), "the two that have the first one are there");
    }

    /** A node that is given another run drops what it has of the earlier: none of it counts against a keeper. */
    @Test
    void theCopiesOfAnEarlierRunAreDroppedWithTheFirstBackupOfAnother() {
        start(B, C);
        mute.addAll(List.of(B, C));
        send(A);
        for (int i = 0; i < 3; i++) {
            later(A);
        }
        var next = new Backup(A, RUN_A + 1, new BackupName(100, height), List.of(), List.of(), List.of());
        assertEquals(2, node(A).backups.made(next, maps, view).size());
        assertEquals(Optional.empty(), node(A).backups.own(RUN_A + 1, 4));
        assertEquals(1, node(A).backups.outstanding(B, maps));
    }

    /** A copy of the region states has its own fetched backups. */
    @Test
    void aCopyOfTheRegionStatesDoesNotShareWhatIsFetched() {
        start(B, C, D, E);
        var k = ranked(B, C, D, E);
        var one = k.get(2);
        var name = shareOut(one, k.get(3));
        node(one).states.receive(fetch(one, A1));
        var copy = node(one).states.copy();
        node(one).states.receive(new Backup(A, RUN_A, new BackupName(name.tick() + 1, name.height()), List.of(),
                                            List.of(), List.of()));
        assertEquals(2, node(one).states.fetched(A, RUN_A).size());
        assertEquals(1, copy.fetched(A, RUN_A).size());
    }

    @Test
    void aReadWithAnotherRunLeavesTheNodesCopies() {
        start(B, C, D);
        var a = node(A);
        var sends = send(A);
        assertEquals(SubmitRule.Confirmed.NOTHING, a.backups.confirmed(RUN_A + 1));
        assertTrue(a.backups.due(RUN_A + 1, maps, view), "nothing of that run was sent");
        assertTrue(a.backups.own(RUN_A, tickOf(sends)).isPresent());
        assertEquals(tickOf(sends), a.backups.confirmed(RUN_A).name().tick());
    }

    /**
     * A keeper that has not applied the open of a run cannot know what the log confirms of it. It takes so many and no
     * more, and drops none that it took, since the log may have confirmed any of them.
     */
    @Test
    void aKeeperTakesNoMoreThanFiveBackupsOfRunsThatItsMapsDoNotHave() {
        start(B);
        var stranger = World.digest("Z");
        var keeper = node(B);
        for (int tick = 1; tick <= 20; tick++) {
            var backup = new Backup(stranger, 7 + tick % 2, new BackupName(tick, 1), List.of(), List.of(), List.of());
            assertEquals(tick <= 5 ? 1 : 0, keeper.backups.keep(stranger, backup, RUN_B, maps).size(), "tick " + tick);
        }
        assertEquals(5, keeper.backups.held(stranger, 7) + keeper.backups.held(stranger, 8));
        var again = new Backup(stranger, 8, new BackupName(1, 1), List.of(), List.of(), List.of());
        assertEquals(1, keeper.backups.keep(stranger, again, RUN_B, maps).size(), "one that it has is answered again");
        keepEight(keeper, RUN_A + 1);
        assertEquals(5, keeper.backups.held(A, RUN_A + 1), "a run of A that the maps do not have yet");
        keepEight(keeper, RUN_A);
        assertEquals(8, keeper.backups.held(A, RUN_A), "a run that the maps have open is bounded by its sender");
    }

    /** What is held of a run that is over takes no room from one that the maps do not have yet. */
    @Test
    void aClosedRunTakesNoRoomFromARunThatTheMapsDoNotHave() {
        start(B, C, D);
        var keeper = node(B);
        keepEight(keeper, RUN_A);
        evict(A);
        assertEquals(8, keeper.backups.held(A, RUN_A), "its regions are on it still");
        var later = new Backup(A, RUN_A + 1, new BackupName(1, 1), List.of(), List.of(), List.of());
        assertEquals(1, keeper.backups.keep(A, later, RUN_B, maps).size());
    }

    /** The first eight backups of that run of A's come to the keeper. */
    private void keepEight(Node keeper, long run) {
        for (int tick = 1; tick <= 8; tick++) {
            keeper.backups.keep(A, new Backup(A, run, new BackupName(tick, 1), List.of(), List.of(), List.of()),
                                keeper.run(), maps);
        }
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
        assertEquals(2, a.backups.made(small, maps, view).size());
        assertEquals(Optional.empty(), a.backups.tooBig());
        clock.advance(BackupTimes.DEFAULT.interval().toMillis());
        var big = new Backup(A, RUN_A, new BackupName(2, 1), List.of(new RegionState(A1, 0, residents(80_000))),
                             List.of(), List.of());
        assertEquals(List.of(), a.backups.made(big, maps, view), "it is not sent");
        assertEquals(Optional.of(big.name()), a.backups.tooBig());
        assertEquals(Optional.empty(), a.backups.own(RUN_A, 2), "nor held");
        assertFalse(a.backups.due(RUN_A, maps, view));
    }

    @Test
    void aFirstBackupThatNoCallTakesIsNotDueAgainBeforeTheInterval() {
        start(B, C);
        var a = node(A);
        var big = new Backup(A, RUN_A, new BackupName(1, 1), List.of(new RegionState(A1, 0, residents(80_000))),
                             List.of(), List.of());
        assertEquals(List.of(), a.backups.made(big, maps, view));
        assertFalse(a.backups.due(RUN_A, maps, view), "though it was sent to nobody and two could be named");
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
        assertEquals(Set.of(A1, A2), Set.copyOf(startWhatItCan(target)));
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

    // A keeper that does not answer.

    /** Other members in the order of their claim to keep A's backups. */
    private static List<Digest> ranked(Digest... others) {
        return Backups.ranked(A, List.of(others));
    }

    /** One more backup of the node, made and not yet delivered: what is to be sent. */
    private List<Backups.Send> make(Digest self) {
        var node = node(self);
        node.states.takeUp(maps, node.run());
        var backup = node.states.backup(++node.tick, maps, node.run(), r -> List.of(), new HandoverStates(self));
        return node.backups.made(backup, mapsOf(self), view);
    }

    private List<Backups.Send> send(Digest self) {
        var sends = make(self);
        deliver(self, sends);
        return sends;
    }

    /** The same one interval later. */
    private List<Backups.Send> later(Digest self) {
        clock.advance(BackupTimes.DEFAULT.interval().toMillis());
        return send(self);
    }

    private static long tickOf(List<Backups.Send> sends) {
        return ((Backup) sends.getFirst().message()).name().tick();
    }

    private void answer(Digest keeper, List<Backups.Send> sends) {
        var name = ((Backup) sends.getFirst().message()).name();
        node(A).backups.kept(keeper, new BackupKept(RUN_A, name, node(keeper).run()), mapsOf(A));
    }

    @Test
    void aMemberThatTheLogHasPutOutIsNoKeeperThoughTheViewStillHasIt() {
        start(B, C, D);
        var k = ranked(B, C, D);
        evict(k.get(0));
        view.add(k.get(0));
        assertEquals(Set.of(k.get(1), k.get(2)), targets(make(A)));
    }

    @Test
    void aKeeperThatLeftABackupUnansweredForTwoIntervalsIsPassedOver() {
        start(B, C, D);
        var k = ranked(B, C, D);
        mute.add(k.get(1));
        assertEquals(Set.of(k.get(0), k.get(1)), targets(send(A)));
        assertEquals(Set.of(k.get(0), k.get(1)), targets(later(A)), "one interval");
        assertEquals(Set.of(k.get(0), k.get(2)), targets(later(A)), "the answering one and the next");
    }

    @Test
    void aSlowKeeperThatStillAnswersOlderBackupsIsNotPassedOver() {
        start(B, C, D);
        var k = ranked(B, C, D);
        mute.add(k.get(1));
        var first = send(A);
        later(A);
        clock.advance(500);
        answer(k.get(1), first);
        submit(A); // the log takes it, so that the bound is out of the way
        clock.advance(500);
        assertEquals(Set.of(k.get(0), k.get(1)), targets(send(A)));
        assertEquals(Set.of(k.get(0), k.get(1)), targets(later(A)), "one interval after what it has not answered");
        assertEquals(Set.of(k.get(0), k.get(2)), targets(later(A)), "two");
    }

    @Test
    void anyAnswerEndsTheSilenceOfAKeeper() {
        start(B, C, D);
        var k = ranked(B, C, D);
        mute.add(k.get(1));
        var first = send(A);
        later(A);
        assertEquals(Set.of(k.get(0), k.get(2)), targets(later(A)));
        answer(k.get(1), first);
        assertEquals(Set.of(k.get(0), k.get(1)), targets(later(A)));
    }

    @Test
    void aKeeperThatStartedAgainIsNotHeldToWhatItsEarlierRunLeftUnanswered() {
        start(B, C, D);
        var k = ranked(B, C, D);
        mute.add(k.get(1));
        send(A);
        later(A);
        assertEquals(Set.of(k.get(0), k.get(2)), targets(later(A)));
        submit(A); // the log takes it, so that the bound is out of the way
        restart(k.get(1));
        assertEquals(Set.of(k.get(0), k.get(1)), targets(later(A)));
        assertEquals(Set.of(k.get(0), k.get(1)), targets(later(A)), "one interval");
        assertEquals(Set.of(k.get(0), k.get(2)), targets(later(A)), "silent again, in its new run");
    }

    @Test
    void withoutTwoThatAnswerTheSilentOneThatWasSentToLongestAgoIsTriedAgain() {
        start(B, C, D);
        var k = ranked(B, C, D);
        mute.add(k.get(1));
        send(A);
        later(A);
        assertEquals(Set.of(k.get(0), k.get(2)), targets(later(A)));
        submit(A); // the log takes it, so that the bound is out of the way
        mute.addAll(k);
        for (int i = 0; i < 2; i++) {
            later(A);
        }
        assertEquals(Set.of(k.get(0), k.get(1)), targets(later(A)), "all are silent, and the second has waited longest");
        assertEquals(Set.of(k.get(0), k.get(2)), targets(later(A)), "then the third has");
    }

    /**
     * Two pairs in turn until all four keepers have four. The log puts the fourth out. The first two are full and have a
     * backup together, which is sent again. That is the last thing that they were sent, so the third has now waited
     * longer than the second, and the first and the third, which have none together, get a new one.
     */
    @Test
    void aRepeatCountsAsTheLastThingThatAKeeperWasSent() {
        start(B, C, D, E);
        var k = ranked(B, C, D, E);
        fourEachForTwoPairs(k);
        evict(k.get(3));
        var repeated = later(A);
        assertEquals(Set.of(k.get(0), k.get(1)), targets(repeated));
        assertEquals(7, tickOf(repeated), "the newest that names these two");
        var next = later(A);
        assertEquals(Set.of(k.get(0), k.get(2)), targets(next), "the third has waited longer than the second");
        assertTrue(tickOf(next) > 8, "and a new one");
    }

    /**
     * After a repeat it is the pair that it went to that counts, also for what is due at once. Else the last backup that
     * was made would name a keeper that is gone, and the next would go at once to the pair that the repeat made the
     * nearest.
     */
    @Test
    void afterARepeatNothingIsDueBeforeTheInterval() {
        start(B, C, D, E);
        var k = ranked(B, C, D, E);
        fourEachForTwoPairs(k);
        evict(k.get(3));
        assertEquals(Set.of(k.get(0), k.get(1)), targets(later(A)));
        assertFalse(node(A).backups.due(RUN_A, maps, view));
    }

    /** All silent: backups 1, 2, 5, 7 go to the first two, and 3, 4, 6, 8 to the other two. */
    private void fourEachForTwoPairs(List<Digest> k) {
        mute.addAll(k);
        send(A);
        for (int i = 0; i < 7; i++) {
            later(A);
        }
        assertEquals(List.of(4, 4, 4, 4), k.stream().map(m -> node(A).backups.outstanding(m, maps)).toList());
    }

    @Test
    void whoWasSilentIsForgottenWithTheRun() {
        start(B, C, D);
        var k = ranked(B, C, D);
        mute.add(k.get(1));
        send(A);
        later(A);
        assertEquals(Set.of(k.get(0), k.get(2)), targets(later(A)));
        var next = new Backup(A, RUN_A + 1, new BackupName(100, height), List.of(), List.of(), List.of());
        assertEquals(Set.of(k.get(0), k.get(1)), targets(node(A).backups.made(next, maps, view)));
        assertEquals(SubmitRule.Confirmed.NOTHING, node(A).backups.confirmed(RUN_A + 1), "nothing of it is answered");
    }

    // The bound.

    /** The log's own backup of the run is all answered, and there is nothing to wait for. */
    @Test
    void aBackupThatTheLogHasAlreadyIsNotAwaited() {
        start(B, C);
        send(A);
        submit(A);
        mute.addAll(List.of(B, C));
        for (int i = 2; i <= 5; i++) {
            assertEquals(i, tickOf(later(A)));
        }
        var repeated = later(A);
        assertEquals(5, tickOf(repeated));
        assertEquals(Set.of(B, C), targets(repeated));
    }

    @Test
    void whatIsRepeatedIsTheNewestThatCouldStillBeConfirmed() {
        start(B, C);
        evict(C);
        mute.addAll(List.of(B, C));
        for (int i = 1; i <= 4; i++) {
            assertEquals(Set.of(B), targets(later(A)));
        }
        restart(C);
        view.add(C);
        assertEquals(Set.of(B, C), targets(later(A)), "two are asked for, and the four of one do not count");
        evict(C);
        var repeated = later(A);
        assertEquals(4, tickOf(repeated), "the fifth names a run that is over");
        assertEquals(Set.of(B), targets(repeated));
    }

    @Test
    void aKeeperGetsNoMoreThanFourBackupsThatAreNotConfirmed() {
        start(B, C);
        mute.addAll(List.of(B, C));
        var a = node(A);
        assertEquals(Set.of(B, C), targets(send(A)));
        for (int i = 2; i <= 4; i++) {
            assertEquals(i, tickOf(later(A)));
        }
        assertEquals(4, a.backups.outstanding(B, maps));
        assertEquals(4, a.backups.outstanding(C, maps));
        var fifth = later(A);
        assertEquals(Set.of(B, C), targets(fifth));
        assertEquals(4, tickOf(fifth), "the newest again, and no new one");
        assertEquals(Optional.empty(), a.backups.own(RUN_A, 5));
    }

    @Test
    void aFullKeeperIsRepeatedToOnceAnIntervalUntilItAnswersAndTheLogFreesIt() {
        start(B, C);
        var a = node(A);
        mute.add(C);
        send(A);
        for (int i = 0; i < 3; i++) {
            later(A);
        }
        var repeated = later(A);
        assertEquals(Set.of(C), targets(repeated), "not to the one that has answered");
        assertEquals(4, tickOf(repeated));
        assertFalse(a.backups.due(RUN_A, maps, view));
        mute.remove(C);
        assertEquals(4, tickOf(later(A)));
        submit(A);
        assertEquals(4, maps.ownership().confirmed(A, RUN_A).orElseThrow().tick());
        assertEquals(0, a.backups.outstanding(B, maps));
        assertFalse(a.backups.due(RUN_A, maps, view), "sent to is that of the last backup that was sent");
        var next = later(A);
        assertEquals(Set.of(B, C), targets(next));
        assertTrue(tickOf(next) > 4);
    }

    /**
     * With two partners gone silent the answering keeper is full. It stays a keeper, and gets one more with a partner
     * with which it has nothing waiting: that one is confirmed at once.
     */
    @Test
    void aFullKeeperGetsOneMoreWithAPartnerWithWhichItHasNothingWaiting() {
        start(B, C, D, E);
        var k = ranked(B, C, D, E);
        mute.addAll(List.of(k.get(1), k.get(2)));
        send(A);
        later(A);
        assertEquals(Set.of(k.get(0), k.get(2)), targets(later(A)));
        assertEquals(Set.of(k.get(0), k.get(2)), targets(later(A)));
        assertEquals(4, node(A).backups.outstanding(k.get(0), maps));
        var fifth = later(A);
        assertEquals(Set.of(k.get(0), k.get(3)), targets(fifth), "the full one still, and the other that answers");
        assertEquals(5, tickOf(fifth), "a new one");
        submit(A);
        assertEquals(5, maps.ownership().confirmed(A, RUN_A).orElseThrow().tick());
    }

    /**
     * What one keeper holds of a node, with no confirmation in between: four, however many runs of the other keeper end,
     * since the newest that the two have is sent again to its new run.
     */
    @Test
    void aKeeperHoldsNoMoreWhenRunsOfTheOtherKeeperEnd() {
        start(B, C);
        mute.add(C);
        for (int ends = 0; ends < 3; ends++) {
            for (int i = 0; i < 6; i++) {
                later(A);
            }
            assertEquals(4, node(B).backups.held(A, RUN_A));
            assertEquals(4, node(A).backups.outstanding(B, maps));
            restart(C);
            assertEquals(4, node(A).backups.outstanding(C, maps), "what its earlier runs were sent counts too");
        }
    }

    /**
     * A backup that the log would refuse now counts against its keepers like every other, so the keeper that answers
     * stays full. A partnership with which it has nothing that could be confirmed gets a new one all the same.
     */
    @Test
    void aBackupThatTheMapsWouldRefuseCountsAllTheSame() {
        start(B, C);
        var a = node(A);
        mute.add(C);
        send(A);
        for (int i = 0; i < 3; i++) {
            later(A);
        }
        assertEquals(4, a.backups.outstanding(B, maps));
        evict(C); // the log wants one keeper now, and all four name two, one of them in a run that is over
        assertEquals(4, a.backups.outstanding(B, maps));
        var next = later(A);
        assertEquals(Set.of(B), targets(next));
        assertEquals(5, tickOf(next));
        assertEquals(5, a.backups.outstanding(B, maps));
    }

    /** The newest that the two have goes to the new run of one of them too, and is confirmed with that run. */
    @Test
    void theNewestBackupOfThePairServesForANewRunOfAKeeper() {
        start(B, C);
        mute.addAll(List.of(B, C));
        send(A);
        for (int i = 0; i < 3; i++) {
            later(A);
        }
        restart(C);
        mute.clear();
        var next = later(A);
        assertEquals(Set.of(B, C), targets(next));
        assertEquals(4, tickOf(next));
        assertEquals(4, node(A).backups.outstanding(B, maps));
        submit(A);
        assertEquals(4, maps.ownership().confirmed(A, RUN_A).orElseThrow().tick());
    }

    @Test
    void whileOnlyTheLogIsAwaitedNothingIsReplacedAndNothingRepeated() {
        start(B, C, D, E);
        var k = ranked(B, C, D, E);
        var a = node(A);
        send(A);
        for (int i = 0; i < 3; i++) {
            later(A);
        }
        assertEquals(List.of(), later(A), "both have answered: the log has to have it first");
        assertFalse(a.backups.due(RUN_A, maps, view));
        assertEquals(List.of(), later(A));
        submit(A);
        assertFalse(a.backups.due(RUN_A, maps, view), "sent to is that of the last backup that was sent");
        assertEquals(Set.of(k.get(0), k.get(1)), targets(later(A)));
    }

    /** A complete backup that only waits for the log: a full keeper gets nothing, also with a new partner. */
    @Test
    void whileABackupOnlyWaitsForTheLogAFullKeeperGetsNoneWithANewPartnerEither() {
        start(B, C, D);
        var k = ranked(B, C, D);
        send(A);
        for (int i = 0; i < 3; i++) {
            later(A);
        }
        view.remove(k.get(1));
        assertFalse(node(A).backups.due(RUN_A, maps, view));
        assertEquals(List.of(), later(A));
        submit(A);
        assertEquals(Set.of(k.get(0), k.get(2)), targets(later(A)));
    }

    @Test
    void whileAKeeperIsFullTheEndOfAKeeperRunMakesNothingDueAtOnce() {
        start(B, C);
        var a = node(A);
        mute.addAll(List.of(B, C));
        send(A);
        for (int i = 0; i < 4; i++) {
            later(A); // the last of these sends nothing new
        }
        assertFalse(a.backups.due(RUN_A, maps, view));
        restart(C);
        assertFalse(a.backups.due(RUN_A, maps, view), "what goes is the one that they have, after the interval");
        assertEquals(4, tickOf(later(A)));
    }

    @Test
    void aKeeperThatLeavesTheViewIsReplacedAtOnce() {
        start(B, C, D);
        var k = ranked(B, C, D);
        var a = node(A);
        send(A);
        assertFalse(a.backups.due(RUN_A, maps, view));
        view.remove(k.get(1));
        assertTrue(a.backups.due(RUN_A, maps, view));
        assertEquals(Set.of(k.get(0), k.get(2)), targets(send(A)));
        assertFalse(a.backups.due(RUN_A, maps, view));
    }

    @Test
    void nothingIsDueAtOnceWhileNothingCanBeSent() {
        start(B, C);
        var a = node(A);
        send(A);
        restart(C);
        view.remove(C);
        assertFalse(a.backups.due(RUN_A, maps, view));
    }

    /** The newest that all keepers answered names a run that ends: an older one that the log would take is said. */
    @Test
    void aCandidateThatTheMapsWouldRefuseGivesWayToAnOlderOneThatTheyWouldTake() {
        start(B, C, D);
        var k = ranked(B, C, D);
        var older = send(A);
        view.remove(k.get(1));
        var newer = later(A);
        assertEquals(Set.of(k.get(0), k.get(2)), targets(newer));
        restart(k.get(2));
        view.add(k.get(1));
        assertEquals(tickOf(older), node(A).backups.confirmed(RUN_A).name().tick());
        assertEquals(tickOf(older), next(A).regions().confirmed().tick());
    }

    @Test
    void anAnswerFromAKeeperRunThatIsOverChangesNothing() {
        start(B, C);
        mute.addAll(List.of(B, C));
        var old = node(C).run();
        restart(C);
        send(A);
        for (int i = 0; i < 2; i++) {
            later(A);
        }
        var name = ((Backup) later(A).getFirst().message()).name();
        node(A).backups.kept(C, new BackupKept(RUN_A, name, old), maps);
        var repeated = later(A);
        assertEquals(4, tickOf(repeated), "the fourth can still be confirmed");
        assertEquals(Set.of(B, C), targets(repeated), "and C has not answered it");
    }

    /** With none left that all answered and that the log would take, what the log has is what is said. */
    @Test
    void theLogsOwnBackupIsSaidWhenNoOtherCouldBeTaken() {
        start(B, C, D);
        var k = ranked(B, C, D);
        var older = send(A);
        submit(A);
        view.remove(k.get(1));
        later(A);
        restart(k.get(1));
        restart(k.get(2));
        assertEquals(tickOf(older), node(A).backups.confirmed(RUN_A).name().tick());
    }

    @Test
    void aBackupThatTheLogWouldRefuseIsNotAwaited() {
        start(B, C);
        send(A);
        mute.addAll(List.of(B, C));
        restart(C); // the log takes nothing that names its earlier run
        for (int i = 2; i <= 4; i++) {
            assertEquals(i, tickOf(later(A)));
        }
        var repeated = later(A);
        assertEquals(4, tickOf(repeated), "with the one that names the earlier run, the other has four");
        assertEquals(Set.of(B, C), targets(repeated));
    }

    @Test
    void whileTheLogIsAwaitedForAnOlderBackupNothingIsRepeated() {
        start(B, C);
        send(A);
        mute.add(C);
        for (int i = 0; i < 3; i++) {
            later(A);
        }
        assertEquals(List.of(), later(A));
    }

    /**
     * All are silent and each is tried in turn. Where one of the two that are chosen is full, the newest backup that
     * names exactly those two is sent again: not a newer one that names another pair, and no new one. A repeat is not
     * due before the interval, also when a keeper of the last backup has left the view.
     */
    @Test
    void aFullKeeperIsSentAgainTheNewestThatNamesItAndThisPartner() {
        start(B, C, D);
        var k = ranked(B, C, D);
        var a = node(A);
        mute.addAll(k);
        send(A);
        for (int i = 0; i < 4; i++) {
            later(A); // the third is in the third backup, and the first two are in the fifth
        }
        assertEquals(List.of(4, 4, 2), k.stream().map(m -> a.backups.outstanding(m, maps)).toList());
        view.remove(k.get(1));
        assertFalse(a.backups.due(RUN_A, maps, view), "what would go is a repeat");
        view.add(k.get(1));
        var next = later(A);
        assertEquals(Set.of(k.get(0), k.get(2)), targets(next), "the one that was sent something longest ago");
        assertEquals(3, tickOf(next), "the newest that names these two");
        assertEquals(Optional.empty(), a.backups.own(RUN_A, 6));
    }

    @Test
    void aKeeperThatLeavesARepeatUnansweredIsSilentToo() {
        start(B, C);
        var a = node(A);
        mute.addAll(List.of(B, C));
        var first = send(A);
        for (int i = 0; i < 3; i++) {
            later(A);
        }
        answer(C, first);
        assertFalse(a.backups.silent(C, maps));
        for (int i = 0; i < 3; i++) {
            assertEquals(4, tickOf(later(A)), "a repeat");
        }
        assertTrue(a.backups.silent(C, maps));
    }

    /** A keeper that joins once the one that answers is full makes a pair that has no backup yet, and it gets one. */
    @Test
    void aThirdMemberThatJoinsWhenTheAnsweringKeeperIsFullGetsTheNextBackupWithIt() {
        start(B, C);
        mute.add(C);
        send(A);
        for (int i = 0; i < 5; i++) {
            later(A);
        }
        join(D);
        var next = later(A);
        assertEquals(Set.of(B, D), targets(next));
        assertTrue(tickOf(next) > 4);
        submit(A);
        assertEquals(tickOf(next), maps.ownership().confirmed(A, RUN_A).orElseThrow().tick());
    }

    /** The same with a third that was out of view for a while. */
    @Test
    void aThirdMemberThatIsSeenAgainWhenTheAnsweringKeeperIsFullGetsTheNextBackupWithIt() {
        start(B, C, D);
        view.remove(D);
        mute.add(C);
        send(A);
        for (int i = 0; i < 5; i++) {
            later(A); // out of view for six intervals
        }
        view.add(D);
        var next = later(A);
        assertEquals(Set.of(B, D), targets(next));
        assertTrue(tickOf(next) > 4);
        submit(A);
        assertEquals(tickOf(next), maps.ownership().confirmed(A, RUN_A).orElseThrow().tick());
    }

    // Keeper runs: a run that ends, one that keeps its memory, and a sender that is behind the log.

    private long ownCopies(Digest self) {
        var node = node(self);
        return LongStream.rangeClosed(1, node.tick)
                         .filter(t -> node.backups.own(node.run(), t).isPresent())
                         .count();
    }

    /** Four backups of A's, none of which C answered, then the fourth again, which it does answer. */
    private void aFullPairWhoseFourthIsAnsweredByBoth() {
        start(B, C);
        mute.add(C);
        send(A);
        for (int i = 0; i < 3; i++) {
            later(A);
        }
        mute.remove(C);
        assertEquals(4, tickOf(later(A)));
    }

    /**
     * The end of a keeper's run ends what it has said, not the copy of the node: the same backup goes to the new run,
     * which holds it and says so afresh, and the log takes that.
     */
    @Test
    void aRunThatEndsVoidsWhatTheKeeperSaidAndNotTheBackup() {
        aFullPairWhoseFourthIsAnsweredByBoth();
        restart(C); // before the log has it: it names a run of C's that is over
        assertNull(next(A), "nothing to say");
        var again = later(A);
        assertEquals(Set.of(C), targets(again), "what B said still holds");
        assertEquals(4, tickOf(again));
        assertTrue(holds(C, A, RUN_A, 4), "its new run holds it");
        submit(A);
        assertEquals(4, maps.ownership().confirmed(A, RUN_A).orElseThrow().tick());
        assertEquals(RUN_C + 1, keepersOf(A).runs().get(C));
    }

    /**
     * What the log has confirmed stays, on the node and on its keepers, until the log has taken a newer one: a
     * confirmation that names a run that is over is none.
     */
    @Test
    void theLastConfirmedBackupStaysUntilAConfirmationIsApplied() {
        start(B, C);
        confirmed(A);
        var stale = new Keepers(runsOf(List.of(B, C)));
        var second = backup(A);
        restart(C);
        assertFalse(say(A, new RegionItems(second.name(), stale, List.of(), null, List.of())).regionsSkipped()
                                                                                            .isEmpty());
        assertEquals(1, maps.ownership().confirmed(A, RUN_A).orElseThrow().tick());
        assertTrue(holds(B, A, RUN_A, 1));
        assertTrue(node(A).backups.own(RUN_A, 1).isPresent());
        later(A);
        submit(A);
        assertEquals(3, maps.ownership().confirmed(A, RUN_A).orElseThrow().tick());
        assertFalse(holds(B, A, RUN_A, 1));
        assertEquals(Optional.empty(), node(A).backups.own(RUN_A, 1));
    }

    /**
     * A keeper that has started again answers in a run that the sender, which is behind the log, does not have. It has
     * answered all the same: nothing goes to it, and neither it nor the sender holds more however long that lasts.
     */
    @Test
    void whileTheSenderIsBehindARestartedKeeperNothingMoreIsHeld() {
        start(B, C);
        send(A);
        submit(A);
        fallBehind(A);
        restart(B);
        for (int i = 0; i < 60; i++) {
            later(A);
        }
        assertTrue(node(B).backups.held(A, RUN_A) <= 5, () -> "held " + node(B).backups.held(A, RUN_A));
        assertTrue(node(C).backups.held(A, RUN_A) <= 5, () -> "held " + node(C).backups.held(A, RUN_A));
        assertTrue(ownCopies(A) <= 5, () -> "own " + ownCopies(A));
        assertEquals(List.of(), later(A), "both have answered, one in a run that the sender has not seen");
        catchUp(A);
        var again = later(A);
        submit(A);
        assertTrue(maps.ownership().confirmed(A, RUN_A).orElseThrow().tick() > 1, () -> "sent " + targets(again));
    }

    /**
     * The sender is behind a keeper's new run, and answers of both runs reach it. Runs are random values, so the later
     * one may have the lower number. The answer in the later run stays, whichever of the two comes last.
     */
    @ParameterizedTest
    @CsvSource({ "7, true", "101, true", "7, false", "101, false" })
    void anAnswerInARunThatTheSenderHasNotSeenStays(long later, boolean earlierComesLast) {
        start(B, C);
        mute.add(C);
        var name = ((Backup) send(A).getFirst().message()).name();
        fallBehind(A);
        restart(C, later);
        var answers = new ArrayList<>(List.of(RUN_C, later));
        if (earlierComesLast) {
            Collections.reverse(answers);
        }
        answers.forEach(run -> node(A).backups.kept(C, new BackupKept(RUN_A, name, run), mapsOf(A)));
        catchUp(A);
        var batch = next(A);
        assertNotNull(batch, "no second round is needed");
        assertEquals(later, batch.regions().keepers().runs().get(C));
    }

    /**
     * Two runs of a keeper's, one after the other, that the sender has not seen, and their answers come in reverse order:
     * it cannot tell which is the later, and the answer that came last stays, that of the earlier run. Once the sender
     * has caught up the log's maps refuse it, and one round heals it: where the keeper is full the same backup goes to it
     * again, and else the next backup does what it always does.
     */
    @ParameterizedTest
    @CsvSource({ "7, 5, true", "5, 7, true", "7, 5, false", "5, 7, false" })
    void answersOfTwoRunsThatTheSenderHasNotSeenInReverseOrderCostOneRound(long first, long second, boolean full) {
        start(B, C);
        mute.add(C);
        send(A);
        for (int i = 0; i < (full ? 3 : 0); i++) {
            later(A);
        }
        var name = ((Backup) later(A).getFirst().message()).name();
        fallBehind(A);
        restart(C, first);
        restart(C, second);
        node(A).backups.kept(C, new BackupKept(RUN_A, name, second), mapsOf(A));
        node(A).backups.kept(C, new BackupKept(RUN_A, name, first), mapsOf(A));
        catchUp(A);
        assertNull(next(A), "it names a run that is over");
        mute.clear();
        var again = later(A);
        if (full) {
            assertEquals(Set.of(C), targets(again), "what B said still holds");
            assertEquals(name.tick(), tickOf(again));
        } else {
            assertTrue(tickOf(again) > name.tick());
        }
        var batch = submit(A);
        assertEquals(tickOf(again), batch.regions().confirmed().tick(), "one round");
        assertEquals(second, batch.regions().keepers().runs().get(C));
        var next = later(A);
        submit(A);
        assertEquals(tickOf(next), maps.ownership().confirmed(A, RUN_A).orElseThrow().tick(), "and they go on");
    }

    /**
     * An answer in a run that is over by the maps gives way to one of the keeper's new run, before any repeat has taken
     * it out. The keeper is one keeper of the two that the log asks for, however many of its runs have answered.
     */
    @Test
    void anAnswerInARunThatIsOverGivesWayToOneInTheOpenRun() {
        start(B, C);
        mute.addAll(List.of(B, C));
        var sends = send(A);
        answer(C, sends);
        restart(C);
        answer(C, sends);
        assertNull(node(A).backups.confirmed(RUN_A).name(), "one keeper, in two of its runs");
        answer(B, sends);
        assertEquals(RUN_C + 1, node(A).backups.confirmed(RUN_A).keepers().runs().get(C));
    }

    /** A late answer counts for nothing, and it is an answer: the keeper that gives it is not silent. */
    @Test
    void anAnswerThatComesTooLateToCountStillEndsTheSilence() {
        start(B, C);
        mute.add(C);
        var name = ((Backup) send(A).getFirst().message()).name();
        fallBehind(A);
        restart(C, 7);
        node(A).backups.kept(C, new BackupKept(RUN_A, name, 7), mapsOf(A));
        for (int i = 0; i < 3; i++) {
            later(A);
        }
        assertTrue(node(A).backups.silent(C, mapsOf(A)));
        node(A).backups.kept(C, new BackupKept(RUN_A, name, RUN_C), mapsOf(A));
        assertFalse(node(A).backups.silent(C, mapsOf(A)));
    }

    /**
     * The bound is on what a sender has sent and has no confirmation of. A keeper drops a copy only when its own maps
     * show a newer one confirmed, so one that is behind the log, while the sender goes on confirming, holds one more for
     * each backup. It does not refuse any of them, which would leave the node longer without a confirmed backup, and
     * none is lost: once it has the log, it holds the one that is confirmed.
     */
    @ParameterizedTest
    @ValueSource(ints = { 10, 60, 300 })
    void aKeeperThatIsBehindTheLogHoldsOneMoreForEachConfirmedSinceAndRefusesNone(int intervals) {
        start(B, C);
        confirmed(A);
        fallBehind(B);
        for (int i = 0; i < intervals; i++) {
            later(A);
            submit(A);
        }
        long last = intervals + 1;
        assertEquals(last, maps.ownership().confirmed(A, RUN_A).orElseThrow().tick(), "every one was confirmed");
        assertTrue(keepersOf(A).runs().containsKey(B), "with the keeper that is behind");
        assertTrue(LongStream.rangeClosed(1, last).allMatch(t -> holds(B, A, RUN_A, t)), "it refused none");
        assertEquals(last, node(B).backups.held(A, RUN_A));
        assertEquals(1, node(C).backups.held(A, RUN_A), "the keeper that has the log");
        assertEquals(1, ownCopies(A));
        catchUp(B);
        assertEquals(1, node(B).backups.held(A, RUN_A));
        assertTrue(holds(B, A, RUN_A, last), "the confirmed one");
    }

    /**
     * An answer from a run that is over, which comes after one from the run that is open, does not take its place: the
     * backup is confirmed with the open run as soon as the other keeper has answered.
     */
    @Test
    void aDelayedAnswerFromARunThatIsOverDisplacesNone() {
        start(B, C);
        mute.addAll(List.of(B, C));
        restart(C);
        var sends = send(A);
        var name = ((Backup) sends.getFirst().message()).name();
        answer(C, sends);
        node(A).backups.kept(C, new BackupKept(RUN_A, name, RUN_C), maps);
        answer(B, sends);
        var batch = next(A);
        assertNotNull(batch);
        assertEquals(RUN_C + 1, batch.regions().keepers().runs().get(C));
    }

    /** What goes again to a keeper's new run is waited for in that run. */
    @Test
    void aKeeperThatLeavesARepeatToItsNewRunUnansweredIsSilent() {
        start(B, C);
        mute.add(C);
        send(A);
        for (int i = 0; i < 3; i++) {
            later(A);
        }
        restart(C);
        assertFalse(node(A).backups.silent(C, maps), "its new run has been sent nothing");
        for (int i = 0; i < 3; i++) {
            assertEquals(Set.of(C), targets(later(A)));
        }
        assertTrue(node(A).backups.silent(C, maps));
    }

    /**
     * A keeper that is put out and opens run after run, with what it held still there, holds no more for it: it is the
     * only one that the node reaches.
     */
    @Test
    void aKeeperThatReopensWithItsMemoryHoldsNoMoreForIt() {
        start(B, C);
        deaf.add(C);
        for (int reopenings = 0; reopenings <= 5; reopenings++) {
            for (int i = 0; i < 22; i++) {
                later(A);
            }
            assertTrue(node(B).backups.held(A, RUN_A) <= 5,
                       reopenings + " reopenings: held " + node(B).backups.held(A, RUN_A));
            reopen(B);
        }
    }

    /** A new backup that no call takes does not stop the repeat of one that a call took. */
    @Test
    void aFullKeeperIsRepeatedToWhileTheNewBackupIsTooLarge() {
        start(B, C);
        mute.addAll(List.of(B, C));
        send(A);
        for (int i = 0; i < 3; i++) {
            later(A);
        }
        clock.advance(BackupTimes.DEFAULT.interval().toMillis());
        var big = new Backup(A, RUN_A, new BackupName(100, height),
                             List.of(new RegionState(A1, 0, residents(80_000))), List.of(), List.of());
        var sends = node(A).backups.made(big, maps, view);
        assertEquals(Set.of(B, C), targets(sends));
        assertEquals(4, tickOf(sends));
        assertEquals(Optional.of(big.name()), node(A).backups.tooBig());
    }

    /**
     * After a repeat that went to a new run of a keeper, the log takes the backup and neither keeper is full. Nothing is
     * due at once: what was sent last went to the runs that are open.
     */
    @Test
    void afterARepeatToANewRunNothingIsDueBeforeTheInterval() {
        start(B, C);
        mute.addAll(List.of(B, C));
        send(A);
        for (int i = 0; i < 3; i++) {
            later(A);
        }
        restart(C);
        mute.clear();
        later(A);
        submit(A);
        assertEquals(0, node(A).backups.outstanding(B, maps));
        assertFalse(node(A).backups.due(RUN_A, maps, view));
    }

    /** What goes again goes to those that have not answered, and only they are waited for. */
    @Test
    void aKeeperThatHasAnsweredIsNotSilentForWhatIsRepeatedToTheOther() {
        start(B, C);
        mute.add(C);
        send(A);
        for (int i = 0; i < 8; i++) {
            later(A);
        }
        assertTrue(node(A).backups.silent(C, maps));
        assertFalse(node(A).backups.silent(B, maps));
    }

    // Messages.

    @Test
    void aDirectAnswerWithoutTheRunOfItsSenderIsNoMessage() {
        var kept = OwnershipCodec.encodeMessage(new BackupKept(RUN_A, new BackupName(1, 2)), WORLD);
        assertThrows(IllegalArgumentException.class, () -> OwnershipCodec.decodeMessage(kept, WORLD));
        var answer = OwnershipCodec.encodeMessage(new BackupAnswer(new BackupAsk(A, RUN_A, null), null), WORLD);
        assertThrows(IllegalArgumentException.class, () -> OwnershipCodec.decodeMessage(answer, WORLD));
        var logged = new BackupKept(RUN_A, new BackupName(1, 2));
        assertEquals(logged, OwnershipCodec.decodeMessage(OwnershipCodec.encodeMessage(logged)),
                     "the logged world's carry none");
    }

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
        var all = IntStream.range(0, 12).mapToObj(i -> RUN_B + i).collect(Collectors.toSet());
        assertEquals(all, Set.copyOf(closed));
        var restored = OwnershipMaps.restore(maps.checkpoint(), height, WorldKind.DIRECT);
        assertEquals(all, Set.copyOf(restored.ownership().node(B).orElseThrow().closed()), "nor by a checkpoint");
    }
}
