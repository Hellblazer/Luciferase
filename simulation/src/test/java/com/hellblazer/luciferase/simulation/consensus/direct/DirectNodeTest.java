/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.direct;

import com.hellblazer.luciferase.simulation.consensus.direct.DirectNode.Outcome;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.ComeBack;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.PutOut;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.Stop;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.TakeOver;
import com.hellblazer.luciferase.simulation.consensus.direct.Message.Arrival;
import com.hellblazer.luciferase.simulation.consensus.direct.Message.Handover;
import com.hellblazer.luciferase.simulation.consensus.direct.Message.Report;
import com.hellblazer.luciferase.simulation.consensus.direct.Message.Summary;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Single courses of events, each for one rule. Node n has the regions 2n and 2n + 1, and each region begins with one entity.
 * Every backup names two keepers.
 *
 * @author hal.hildebrand
 */
class DirectNodeTest {

    private static final EntityKey E = new EntityKey(0, 1);

    private DirectWorld world;

    @BeforeEach
    void begin() {
        world = new DirectWorld(4, 2, 2, 1, Set.of());
        world.populate(1);
    }

    private DirectNode<String> node(int n) {
        return world.nodes.get(n);
    }

    private DirectNode<String> hostOf(int region) {
        return node(world.head.host(region));
    }

    private boolean runs(int region, EntityKey entity) {
        return hostOf(region).entities(region).containsKey(entity);
    }

    private Outcome take(Handover<String> h) {
        return hostOf(h.to()).take(h);
    }

    private void cross(int from, int to) {
        assertEquals(Outcome.ACCEPTED, take(hostOf(from).handOver(from, E, to)));
    }

    private void backup(int n) {
        world.backup(n);
        world.deliverBackup(n);
        world.confirm(n);
        world.readAll();
    }

    private void summaries(int from, int to) {
        List.copyOf(node(from).summaries()).forEach(s -> node(to).take(s));
    }

    /** The node fails, and its regions go to these nodes. They run once all have reported. */
    private void fail(int dead, Map<Integer, Integer> to) {
        world.crash(dead);
        world.takeOver(dead, to);
        world.readAll();
    }

    private void recover() {
        world.nodes.keySet().forEach(world::restore);
        world.nodes.values().forEach(n -> n.reports().forEach(r -> hostOf(r.to()).take(r)));
        world.nodes.keySet().forEach(world::startAll);
        world.check();
    }

    private void settle() {
        world.settle();
        world.checkSettled();
    }

    // The wait

    @Test
    void anEntityWaitsForAConfirmedBackupBeforeItGoesOn() {
        cross(0, 2);
        assertFalse(node(1).mayHandOver(2, E, 4));
        assertThrows(IllegalStateException.class, () -> node(1).handOver(2, E, 4));
        world.backup(1);
        world.deliverBackup(1);
        assertFalse(node(1).mayHandOver(2, E, 4), "the keepers have it, but the log does not say so");
        world.confirm(1);
        world.readAll();
        assertTrue(node(1).mayHandOver(2, E, 4));
    }

    @Test
    void itWaitsBetweenRegionsOfOneNodeToo() {
        cross(0, 1);
        assertFalse(node(0).mayHandOver(1, E, 2));
        assertFalse(node(0).mayHandOver(1, E, 0));
        backup(0);
        assertTrue(node(0).mayHandOver(1, E, 2));
        cross(1, 2);
        settle();
    }

    @Test
    void nothingGoesToARegionWhoseHostTheLogHasPutOut() {
        cross(0, 2);
        var other = new EntityKey(1, 1);
        assertTrue(node(0).mayHandOver(1, other, 2));
        assertTrue(world.submit(new PutOut(1, 0)));
        assertTrue(node(0).mayHandOver(1, other, 2), "this node has not come to the entry");
        world.readAll();
        assertFalse(node(0).mayHandOver(1, other, 2));
        assertTrue(node(0).mayHandOver(1, other, 0), "its own other region");
        assertEquals(1, node(0).owed().size(), "what is owed stays owed");
    }

    /** The one that waits first, and for a backup that never comes, goes with its run, or no other could wait. */
    @Test
    void aWaitingSummaryIsDroppedWithItsRun() {
        cross(0, 2);
        var never = new ImageName(0, 0, Long.MAX_VALUE);
        node(1).take(new Summary<>(world.head.world(), never, 0, 0, 2, 0, Set.of(), Set.of(), null, Set.of()));
        fail(0, Map.of(0, 2, 1, 3));
        recover();
        // Node 1 does not read the entry that confirms the new host's backup before the summary of it comes.
        world.backup(2);
        world.deliverBackup(2);
        world.confirm(2);
        var later = world.head.base(4).image();
        node(1).take(new Summary<>(world.head.world(), later, 0, world.head.epoch(0), 2, 0, Set.of(), Set.of(), null,
                                   Set.of()));
        assertEquals(1, node(1).remembered(2));
        world.readAll();
        assertEquals(0, node(1).remembered(2), "the one of the new host could wait");
    }

    @Test
    void aWaitingSummaryGoesWithTheEpochAndTheRunOfItsSender() {
        cross(0, 2);
        backup(1);
        summaries(1, 0);
        node(1).take(ofABackupThatIsNeverConfirmed());
        assertEquals(1, node(1).waiting());
        world.crash(0);
        world.submit(new PutOut(0, 0));
        world.readAll();
        assertEquals(0, node(1).waiting(), "the run is over");
        node(1).take(ofABackupThatIsNeverConfirmed());
        assertEquals(0, node(1).waiting());
        world.submit(new LogEntry.TakeOver(0, 0, Map.of(0, 2, 1, 3)));
        world.readAll();
        recover();
        var later = new ImageName(2, 0, 1000);
        node(1).take(new Summary<>(world.head.world(), later, 0, 0, 2, 0, Set.of(), Set.of(), null, Set.of()));
        assertEquals(0, node(1).waiting(), "the epoch is over, and the run is not");
        node(1).take(new Summary<>(world.head.world(), later, 0, 1, 2, 0, Set.of(), Set.of(), null, Set.of()));
        assertEquals(1, node(1).waiting());
    }

    private Summary<String> ofABackupThatIsNeverConfirmed() {
        return new Summary<>(world.head.world(), new ImageName(0, 0, 1000), 0, 0, 2, 0, Set.of(), Set.of(), null,
                             Set.of());
    }

    /** A takeover is in the log ahead of the receiver: what the new host says of the region waits for the receiver. */
    @Test
    void aSummaryOfALaterEpochWaitsForTheReceiver() {
        cross(0, 2);
        world.crash(1);
        world.takeOver(1, Map.of(2, 2, 3, 2));
        while (world.read(2)) {
            // node 2 has the takeover, node 0 has not
        }
        var later = new Summary<String>(world.head.world(), new ImageName(2, 0, 1000), 2, world.head.epoch(2), 0, 0,
                                        Set.of(), Set.of(), null, Set.of());
        node(0).take(later);
        assertEquals(1, node(0).waiting());
        world.readAll();
        assertEquals(1, node(0).waiting(), "its backup may still be confirmed");
    }

    @Test
    void aSummaryListsOnlyArrivalsFromBeforeTheLastTakeover() {
        cross(0, 2);
        backup(1);
        assertEquals(Set.of(), toRegion0().accepted(), "the slot says it");
        assertTrue(toRegion0().got().covers(1));
        fail(0, Map.of(0, 2, 1, 3));
        assertEquals(Set.of(new Crossing(E, 2)), toRegion0().accepted());
    }

    private Summary<String> toRegion0() {
        return node(1).summaries().stream().filter(s -> s.from() == 2 && s.to() == 0).findFirst().orElseThrow();
    }

    @Test
    void anArrivalNeverReplacesAnotherEntity() {
        var there = node(1).entities(2).keySet().iterator().next();
        var before = node(1).view(2).orElseThrow();
        var epoch = world.head.epoch(0);
        var id = world.head.world();
        assertEquals(Outcome.CONFLICT,
                     node(1).take(new Handover<>(id, 0, epoch, 2, 1, new Crossing(there, 2), "other", false)));
        assertEquals(before, node(1).view(2).orElseThrow());
        cross(0, 2);
        assertEquals(Outcome.CONFLICT,
                     node(1).take(new Handover<>(id, 4, world.head.epoch(4), 2, 1, new Crossing(E, 2), "other", false)),
                     "another region under the same epoch");
        assertEquals(Outcome.CONFLICT,
                     node(1).take(new Handover<>(id, 0, epoch, 2, 2, new Crossing(E, 2), "other", false)),
                     "the same region under the same epoch");
        fail(2, Map.of(4, 3, 5, 0));
        assertEquals(Outcome.CONFLICT,
                     node(1).take(new Handover<>(id, 4, world.head.epoch(4), 2, 1, new Crossing(E, 2), "other", false)),
                     "another region under a later epoch");
    }

    @Test
    void aSummaryOfAnotherNodesOrRunsBackupNeverCounts() {
        cross(0, 2);
        var claim = Set.of(new Crossing(E, 2));
        for (var image : List.of(new ImageName(1, 1, 0), new ImageName(3, 0, 0))) {
            node(0).take(new Summary<>(world.head.world(), image, 2, 0, 0, 0, Set.of(), Set.of(), null, claim));
            assertEquals(1, node(0).owed().size(), image.toString());
        }
        // The same of an earlier backup of the node and run that hold region 2.
        node(0).take(new Summary<>(world.head.world(), new ImageName(1, 0, 0), 2, 0, 0, 0, Set.of(), Set.of(), null,
                                   claim));
        assertEquals(0, node(0).owed().size());
    }

    // What is owed and what was accepted

    @Test
    void whatIsOwedIsKeptUntilTheReceiverHasAConfirmedBackup() {
        cross(0, 2);
        summaries(1, 0);
        assertEquals(1, node(0).owed().size());
        backup(1);
        summaries(1, 0);
        assertEquals(0, node(0).owed().size());
        settle();
    }

    /** The backup of the sender still has the entity, and the receiver knows that it has gone on and died. */
    @Test
    void whatWasAcceptedIsReportedAfterTheEntityHasLeftAndDied() {
        cross(0, 2);
        backup(1);
        cross(2, 4);
        node(2).kill(4, E);
        fail(0, Map.of(0, 3, 1, 3));
        recover();
        assertFalse(runs(0, E));
        world.settle();
        world.check();
        assertFalse(runs(0, E));
    }

    @Test
    void whatWasAcceptedIsForgottenOnceTheSenderCannotBringItBack() {
        cross(0, 2);
        backup(1);
        backup(0); // it still owes the entity
        summaries(0, 1);
        assertEquals(1, node(1).remembered(2));
        summaries(1, 0);
        backup(0);
        summaries(0, 1);
        assertEquals(0, node(1).remembered(2));
    }

    /** It died at the receiver, of which no backup knows. The death takes the place of the entity on the way. */
    @Test
    void aDeathThatIsOwedAgainStaysADeath() {
        cross(0, 2);
        node(1).kill(2, E);
        fail(0, Map.of(0, 3, 1, 3));
        recover();
        assertTrue(node(3).owed().getFirst().dead());
        fail(1, Map.of(2, 2, 3, 2));
        recover();
        assertEquals(Outcome.ACCEPTED, take(node(3).owed().getFirst()));
        assertFalse(runs(2, E));
        world.settle();
        assertFalse(runs(2, E));
    }

    // Takeovers

    @Test
    void aCrossingThatNobodyHasGotIsTakenBack() {
        node(0).handOver(0, E, 2);
        fail(0, Map.of(0, 1, 1, 2));
        recover();
        assertTrue(runs(0, E));
        settle();
    }

    @Test
    void aRegionRunsOnlyOnceAllOthersHaveReported() {
        cross(0, 2);
        fail(0, Map.of(0, 1, 1, 2));
        world.restore(1);
        assertFalse(node(1).mayStart(0));
        for (int n : List.of(2, 3)) {
            node(n).reports().forEach(r -> hostOf(r.to()).take(r));
        }
        assertFalse(node(1).mayStart(0), "node 1 has not reported");
        recover();
        assertFalse(runs(0, E));
        assertTrue(runs(2, E));
        settle();
    }

    /** One copy of a report is late, and comes first after the next takeover of the same region. */
    @Test
    void aReportForAnEarlierTakeoverDoesNotCount() {
        fail(0, Map.of(0, 3, 1, 3));
        world.nodes.keySet().forEach(world::restore);
        var late = node(2).reports().stream().filter(r -> r.from() == 4 && r.to() == 0).findFirst().orElseThrow();
        recover();
        cross(0, 4);
        fail(3, Map.of(0, 1, 1, 1, 6, 1, 7, 1));
        world.nodes.keySet().forEach(world::restore);
        node(1).take(late);
        recover();
        assertFalse(runs(0, E));
        assertTrue(runs(4, E));
        settle();
    }

    /** The reporter's backup comes between the two rounds. What it says first already is enough. */
    @Test
    void aReportIsRepeatedAsItWasFirstMade() {
        cross(0, 2);
        fail(0, Map.of(0, 3, 1, 3));
        var first = List.copyOf(node(1).reports());
        assertTrue(first.stream().anyMatch(r -> r.to() == 0 && r.arrivals().stream().anyMatch(a -> !a.confirmed())));
        hostOf(2).change(2, E, "state of " + E + " later");
        backup(1);
        assertEquals(first, node(1).reports());
        hostOf(2).change(2, E, "state of " + E);
        recover();
        assertTrue(runs(2, E));
        assertFalse(runs(0, E));
        settle();
    }

    /** Node 1 reports and fails. Its successor reports from the backup, which has nothing of the arrival. */
    @Test
    void aReportCountsOnlyUnderThePresentEpochOfItsRegion() {
        cross(0, 2);
        fail(0, Map.of(0, 3, 1, 3));
        world.nodes.keySet().forEach(world::restore);
        var late = node(1).reports().stream().filter(r -> r.from() == 2 && r.to() == 0).findFirst().orElseThrow();
        fail(1, Map.of(2, 2, 3, 2));
        node(3).take(late);
        node(3).reports().forEach(r -> hostOf(r.to()).take(r));
        world.restore(2);
        node(2).reports().stream().filter(r -> r.from() != 2).forEach(r -> hostOf(r.to()).take(r));
        assertFalse(node(3).mayStart(0), "the host that region 2 has now has not reported");
        recover();
        assertTrue(runs(0, E));
        settle();
    }

    /** A node is back before anybody took its regions over, and starts them from its backup like any other. */
    @Test
    void aNodeTakesOverItsOwnEarlierRun() {
        cross(0, 2);
        world.crash(0);
        world.comeBack(0);
        world.readAll();
        assertFalse(node(0).has(0));
        assertFalse(node(1).mayHandOver(2, E, 0));
        assertFalse(node(1).mayHandOver(2, bornIn(2), 0), "nobody has region 0");
        assertTrue(world.submit(new TakeOver(0, 0, Map.of(0, 0, 1, 0))));
        world.readAll();
        assertFalse(node(0).runs(0));
        world.restore(0);
        assertFalse(node(0).mayStart(0), "the others have not reported");
        recover();
        assertTrue(node(0).runs(0));
        assertFalse(runs(0, E));
        assertTrue(runs(2, E));
        settle();
    }

    /** A keeper has a later backup, but no entry of the log confirms it. */
    @Test
    void onlyTheConfirmedBackupIsUsed() {
        var confirmed = world.head.base(0).image();
        world.backup(0);
        world.deliverBackup(0);
        var later = new ImageName(0, 0, confirmed.number() + 1);
        var image = world.nodes.values().stream().filter(n -> n != node(0)).flatMap(n -> n.kept(later).stream()).findFirst().orElseThrow();
        fail(0, Map.of(0, 3, 1, 3));
        node(3).restore(image);
        assertEquals(Set.of(confirmed), node(3).wanted().keySet());
        assertFalse(node(3).has(0));
        recover();
        settle();
    }

    @Test
    void slotsBeginAtOneAfterATakeover() {
        cross(0, 2);
        backup(1);
        summaries(1, 0);
        backup(0); // it has given slot 1, and owes nothing
        assertEquals(2, node(0).handOver(0, bornIn(0), 2).slot());
        fail(0, Map.of(0, 3, 1, 3));
        recover();
        assertEquals(1, node(3).handOver(0, bornIn(0), 2).slot());
        settle();
    }

    private EntityKey bornIn(int region) {
        var entity = hostOf(region).expect(region);
        hostOf(region).bear(region, entity, "state of " + entity);
        return entity;
    }

    /** That an entity went on unconfirmed must not happen. If it does, the region stays as it was, and says why. */
    @Test
    void aRegionDoesNotStartOnAContradiction() {
        fail(0, Map.of(0, 3, 1, 3));
        world.nodes.keySet().forEach(world::restore);
        var crossing = new Crossing(E, 2);
        node(3).take(new Report<>(DirectWorld.WORLD, 2, 0, 0, 1, List.of(new Arrival<>(crossing, false, null, false)), Set.of(crossing)));
        world.nodes.values().forEach(n -> n.reports().forEach(r -> hostOf(r.to()).take(r)));
        assertTrue(node(3).mayStart(0));
        var contradiction = node(3).start(0).orElseThrow();
        assertEquals(crossing, contradiction.crossing());
        assertEquals(2, contradiction.reporter());
        assertFalse(node(3).runs(0));
        assertEquals(contradiction, node(3).start(0).orElseThrow(), "nothing has changed");
        assertTrue(node(3).start(1).isEmpty());
    }

    // Keepers that start again

    /**
     * Node n has region n alone. The entity goes from node 0 to node 1, whose next backup names the nodes 2 and 3, or only 2.
     * Both say that they have it. Its confirmed backup, without the entity, is with nodes that don't fail.
     */
    private ImageName crossAndOfferABackup(int keep) {
        world = new DirectWorld(5, 1, keep, 1, Set.of());
        world.populate(1);
        backup(2, firstOf(keep, 0, 4));
        backup(3, firstOf(keep, 0, 4));
        backup(1, firstOf(keep, 0, 4));
        var before = world.head.base(1).image();
        cross(0, 1);
        world.backup(1, firstOf(keep, 2, 3));
        world.deliverBackup(1);
        return before;
    }

    private static Set<Integer> firstOf(int keep, int one, int other) {
        return keep == 1 ? Set.of(one) : Set.of(one, other);
    }

    /** One after the other the keepers fail and come back with nothing, so that there are as many nodes as before. */
    private void keepersStartAgain(int keep) {
        for (int keeper : List.of(2, 3).subList(0, keep)) {
            fail(keeper, Map.of(keeper, 4));
            recover();
            assertTrue(node(4).runs(keeper));
            world.comeBack(keeper);
            world.readAll();
        }
        assertEquals(5, world.nodes.size());
        assertTrue(node(0).mayName(firstOf(keep, 2, 3)));
    }

    /** The log knows that the keepers have started again, so what they said before counts no more. */
    @ParameterizedTest
    @ValueSource(ints = { 1, 2 })
    void aBackupIsNotConfirmedOnceItsKeepersHaveStartedAgain(int keep) {
        var before = crossAndOfferABackup(keep);
        keepersStartAgain(keep);
        world.confirm(1);
        world.readAll();
        assertEquals(1, world.refused);
        assertEquals(before, world.head.base(1).image());
        summaries(1, 0);
        assertEquals(List.of(E), node(0).owed().stream().map(h -> h.crossing().entity()).toList(), "the source still owes it");

        fail(1, Map.of(1, 4));
        assertEquals(Set.of(before), node(4).wanted().keySet());
        recover();
        assertFalse(runs(1, E));
        node(0).owed().forEach(this::take);
        assertTrue(runs(1, E));
        settle();
    }

    /** The confirmation was in order, and the source owes nothing any more. Then all who have the backup fail before a newer one is confirmed. */
    @ParameterizedTest
    @ValueSource(ints = { 1, 2 })
    void aBackupThatWasConfirmedBeforeItsKeepersStartAgainStaysTheBase(int keep) {
        crossAndOfferABackup(keep);
        world.confirm(1);
        world.readAll();
        assertEquals(0, world.refused);
        var with = world.head.base(1).image();
        summaries(1, 0);
        assertTrue(node(0).owed().isEmpty());

        keepersStartAgain(keep);
        assertEquals(with, world.head.base(1).image());
        fail(1, Map.of(1, 4));
        assertEquals(Set.of(with), node(4).wanted().keySet());
        recover();
        assertFalse(node(4).has(1), "nobody has the backup");
        world.stopLost();
        world.readAll();
        assertEquals(Set.of(1), world.head.stopped());
    }

    /** The same, but the node makes a newer backup in time. */
    @ParameterizedTest
    @ValueSource(ints = { 1, 2 })
    void aNewerBackupTakesThePlaceOfOneWhoseKeepersHaveStartedAgain(int keep) {
        crossAndOfferABackup(keep);
        world.confirm(1);
        world.readAll();
        summaries(1, 0);
        keepersStartAgain(keep);
        backup(1, firstOf(keep, 2, 3));
        var newer = world.head.base(1).image();
        fail(1, Map.of(1, 4));
        assertEquals(Set.of(newer), node(4).wanted().keySet());
        recover();
        assertTrue(runs(1, E));
        settle();
    }

    /** Node 1 submits the confirmation, but the log has it only once node 1 has failed and come back. */
    @ParameterizedTest
    @ValueSource(ints = { 1, 2 })
    void aLateConfirmationOfAnOwnersEarlierRunIsRefused(int keep) {
        var before = crossAndOfferABackup(keep);
        var answers = firstOf(keep, 2, 3).stream().collect(Collectors.toMap(k -> k, k -> 0L));
        var late = DirectNode.confirmation(node(2).kept(new ImageName(1, 0, before.number() + 1)).orElseThrow(), answers);
        fail(1, Map.of(1, 4));
        assertEquals(Set.of(before), node(4).wanted().keySet());
        recover();
        world.comeBack(1);
        world.submit(late);
        world.readAll();
        assertEquals(1, world.refused);
        assertEquals(before, world.head.base(1).image());
        node(0).owed().forEach(this::take);
        assertTrue(runs(1, E));

        // It gets the region back. Its backups count from 1 again, and the log and the keepers tell them from the earlier ones.
        backup(4, firstOf(keep, 0, 2));
        fail(4, Map.of(1, 1, 4, 0));
        recover();
        assertTrue(node(1).runs(1));
        backup(1, firstOf(keep, 2, 3));
        assertEquals(new ImageName(1, 1, 1), world.head.base(1).image());
        world.submit(late);
        world.readAll();
        assertEquals(2, world.refused);
        fail(1, Map.of(1, 0));
        assertEquals(Set.of(new ImageName(1, 1, 1)), node(0).wanted().keySet());
        recover();
        assertTrue(runs(1, E));
        settle();
    }

    /** A keeper holds the confirmed backup and two later ones. The log confirms the one in the middle, and the node fails. */
    @Test
    void aKeeperKeepsEveryBackupThatMayStillBeConfirmed() {
        crossAndOfferABackup(1);
        world.confirm(1);
        world.readAll();
        var keeper = node(2);
        var confirmed = world.head.base(1).image();
        var next = world.image(1, Set.of(2));
        var last = world.image(1, Set.of(2));
        assertTrue(keeper.keep(next));
        assertTrue(keeper.keep(last));
        assertTrue(keeper.kept(confirmed).isPresent());
        assertTrue(keeper.kept(next.name()).isPresent());

        world.submit(DirectNode.confirmation(next, Map.of(2, 0L)));
        world.readAll();
        assertTrue(keeper.kept(confirmed).isEmpty());
        assertTrue(keeper.kept(last.name()).isPresent());
        fail(1, Map.of(1, 4));
        assertEquals(Set.of(next.name()), node(4).wanted().keySet());
        recover();
        assertTrue(runs(1, E));
        settle();
    }

    /** The log refuses only what it knows. Here the keepers have failed, and no entry says so yet. Then the node fails as well. */
    @ParameterizedTest
    @ValueSource(ints = { 1, 2 })
    void aConfirmationIsTakenAsLongAsTheLogKnowsNothingOfItsKeepersFailure(int keep) {
        crossAndOfferABackup(keep);
        firstOf(keep, 2, 3).forEach(world::crash);
        world.confirm(1);
        world.readAll();
        assertEquals(0, world.refused);
        assertEquals(firstOf(keep, 2, 3), world.head.base(1).keepers().keySet());
        summaries(1, 0);
        assertTrue(node(0).owed().isEmpty());

        fail(1, Map.of(1, 4));
        recover();
        assertFalse(node(4).has(1), "nobody has the backup");
        world.stopLost();
        assertEquals(Set.of(), world.head.stopped(), "by the log the keepers have it yet");
        firstOf(keep, 2, 3).forEach(world::takeOver);
        world.stopLost();
        assertEquals(Set.of(1), world.head.stopped());
    }

    /** One of the two keepers is enough. */
    @Test
    void theOtherKeeperHasTheWholeBackup() {
        crossAndOfferABackup(2);
        world.crash(2);
        world.confirm(1);
        world.readAll();
        summaries(1, 0);
        assertTrue(node(0).owed().isEmpty());
        world.takeOver(2, Map.of(2, 4));
        fail(1, Map.of(1, 4));
        recover();
        assertTrue(runs(1, E));
        settle();
    }

    /** Node 0 is back and has its region again, on a backup of its earlier run. It has made one with the same number that is not confirmed. */
    @ParameterizedTest
    @ValueSource(ints = { 1, 2 })
    void aTakeoverTakesNoBackupOfAnotherRun(int keep) {
        world = new DirectWorld(5, 1, keep, 1, Set.of());
        world.populate(1);
        for (int n : List.of(1, 0)) {
            backup(n, firstOf(keep, 3, 2));
        }
        var base = world.head.base(0).image();
        fail(0, Map.of(0, 1));
        recover();
        world.comeBack(0);
        world.readAll();
        fail(1, Map.of(0, 0, 1, 2));
        recover();
        NodeImage<String> other = null;
        for (long i = 0; i < base.number(); i++) {
            other = world.image(0, firstOf(keep, 3, 2));
        }
        assertEquals(new ImageName(0, 1, base.number()), other.name());
        fail(0, Map.of(0, 4));
        assertEquals(Set.of(base), node(4).wanted().keySet());
        node(4).restore(other);
        assertFalse(node(4).has(0), "that is another backup");
        recover();
        assertTrue(node(4).runs(0));
    }

    /** The confirmed backup has a higher number than the node has come to, but it is from its earlier run. */
    @Test
    void aRegionDoesNotLeaveWithABackupOfAnEarlierRun() {
        world = new DirectWorld(5, 1, 1, 1, Set.of());
        world.populate(1);
        backup(1, 3);
        for (int i = 0; i < 3; i++) {
            backup(0, 3);
        }
        fail(0, Map.of(0, 1));
        recover();
        world.comeBack(0);
        world.readAll();
        fail(1, Map.of(0, 0, 1, 2));
        recover();
        assertEquals(0, world.head.base(0).image().run());
        node(0).closeBorder(0);
        assertFalse(node(0).mayLeave(0));
        backup(0, 3);
        assertTrue(node(0).mayLeave(0));
    }

    @Test
    void aConfirmationHasTheAnswersOfAllKeepersThatTheBackupNames() {
        var image = node(0).image(Set.of(1, 2));
        assertThrows(IllegalArgumentException.class, () -> DirectNode.confirmation(image, Map.of(1, 0L)));
        assertThrows(IllegalArgumentException.class, () -> DirectNode.confirmation(image, Map.of(1, 0L, 3, 0L)));
    }

    // Regions without a backup

    /** Node n has region n alone, and the backups are made and confirmed in this order, each with one keeper. */
    private void five(int[]... backups) {
        world = new DirectWorld(5, 1, 1, 1, Set.of());
        world.populate(1);
        for (var b : backups) {
            backup(b[0], b[1]);
        }
    }

    private static int[] at(int n, int keeper) {
        return new int[] { n, keeper };
    }

    /** Node 0 and its keeper, node 1, fail together. Region 0 is stopped, and region 1 is on node 3. */
    private void loseRegionZero() {
        world.crash(0);
        world.crash(1);
        world.takeOver(0, Map.of(0, 2));
        world.takeOver(1, Map.of(1, 3));
        world.stopLost();
        assertEquals(Set.of(0), world.head.stopped());
        recover();
    }

    private void backup(int n, int keeper) {
        backup(n, Set.of(keeper));
    }

    private void backup(int n, Set<Integer> keepers) {
        world.backup(n, keepers);
        world.deliverBackup(n);
        world.confirm(n);
        world.readAll();
    }

    @Test
    void nobodySendsToAStoppedRegion() {
        world = new DirectWorld(5, 1, 1, 1, Set.of());
        world.populate(1);
        backup(0, 1);
        var other = new EntityKey(2, 1);
        node(2).handOver(2, other, 0);
        world.crash(0);
        world.crash(1);
        world.takeOver(0, Map.of(0, 2));
        world.takeOver(1, Map.of(1, 4));
        assertTrue(node(3).mayHandOver(3, new EntityKey(3, 1), 0));
        world.stopLost();
        assertTrue(world.head.stopped(0));
        assertFalse(node(2).has(0));
        assertFalse(node(3).mayHandOver(3, new EntityKey(3, 1), 0));
        assertTrue(node(2).owed().isEmpty(), "it is kept, but not sent");
        assertEquals(Set.of(1, 3, 4), node(2).summaries().stream().map(Summary::to).collect(Collectors.toSet()));
        assertTrue(node(2).image(Set.of(3)).regions().get(2).owed().containsKey(new Crossing(other, 2)));
    }

    /** Region 0 is stopped. The node that had made the backup of region 1 had read by then which backup of region 0 is the last. */
    @Test
    void aRegionDoesWithoutTheReportOfAStoppedOneWhoseLastBackupWasKnown() {
        five(at(0, 1), at(1, 3));
        loseRegionZero();
        assertTrue(node(3).runs(1));
        assertFalse(node(2).has(0));
    }

    /** The same with a backup from after the stop. The last one of the stopped region is still on record. */
    @Test
    void aBackupFromAfterTheStopDoesWithoutTheReport() {
        five(at(0, 1), at(1, 3), at(0, 1), at(2, 3));
        world.crash(0);
        world.crash(1);
        world.takeOver(0, Map.of(0, 2));
        world.takeOver(1, Map.of(1, 4));
        world.stopLost();
        assertEquals(Set.of(0), world.head.stopped());
        backup(2, 3);
        fail(2, Map.of(2, 4));
        recover();
        assertTrue(node(4).runs(2));
    }

    /**
     * Region 0 had no backup yet when that of region 1 was made. Since then an entity has gone from region 1 by way of it to
     * region 2, where nobody remembers any more that it came. The backup of region 1 still has it.
     */
    @Test
    void aBackupThatNamesNoneOfTheStoppedRegionIsNotEnough() {
        world = new DirectWorld(5, 1, 1, 1, Set.of());
        backup(1, 3);
        var entity = node(1).expect(1);
        node(1).bear(1, entity, "state of " + entity);
        backup(1, 3);
        backup(2, 4);
        backup(0, 4);
        assertEquals(Outcome.ACCEPTED, take(node(1).handOver(1, entity, 0)));
        backup(0, 4);
        assertEquals(Outcome.ACCEPTED, take(node(0).handOver(0, entity, 2)));
        backup(2, 4);
        for (int round = 0; round < 2; round++) {
            node(2).summaries().forEach(s -> hostOf(s.to()).take(s));
            backup(0, 4);
            node(0).summaries().forEach(s -> hostOf(s.to()).take(s));
        }
        assertEquals(0, node(2).remembered(2));
        for (int n : List.of(0, 4, 1)) {
            world.crash(n);
        }
        world.takeOver(0, Map.of(0, 2));
        world.takeOver(4, Map.of(4, 3));
        world.takeOver(1, Map.of(1, 3));
        world.stopLost();
        assertEquals(Set.of(0), world.head.stopped());
        recover();
        assertTrue(node(3).has(1));
        assertFalse(node(3).runs(1), "it waits");
        assertTrue(runs(2, entity));
    }

    /** Region 0 confirmed another backup after that of region 1 was made. Something may have gone on by way of it since. */
    @Test
    void aLaterBackupOfTheStoppedRegionMakesTheOtherWait() {
        five(at(0, 1), at(1, 3), at(0, 1));
        loseRegionZero();
        assertTrue(node(3).has(1));
        assertFalse(node(3).runs(1), "it waits");
        fail(2, Map.of(2, 4));
        assertTrue(node(3).reports().stream().anyMatch(r -> r.from() == 1 && r.to() == 2), "it waits, but it reports to others");
    }

    /** What counts is what the node had read when it made the backup, not when that was confirmed. */
    @Test
    void aBackupThatWasOnlyConfirmedAfterwardsIsNotEnough() {
        five(at(1, 3));
        world.backup(1, Set.of(3));
        world.deliverBackup(1);
        backup(0, 1);
        world.confirm(1);
        world.readAll();
        loseRegionZero();
        assertTrue(node(3).has(1));
        assertFalse(node(3).runs(1), "it waits");
    }

    /** Two regions of one new host come from different backups. What one may do without, the other may not. */
    @Test
    void eachRegionLooksAtItsOwnBackup() {
        five(at(2, 3), at(0, 1), at(1, 3));
        world.crash(0);
        world.crash(1);
        world.takeOver(0, Map.of(0, 4));
        world.takeOver(1, Map.of(1, 3));
        world.stopLost();
        fail(2, Map.of(2, 3));
        recover();
        assertTrue(node(3).runs(1));
        assertTrue(node(3).has(2));
        assertFalse(node(3).runs(2), "it waits");
    }

    /** Region 1 goes to node 3 and on to node 4 before node 3 has confirmed a backup of it. Its base stays that of node 1. */
    @Test
    void aBackupOfAnEarlierHostCountsAsItWasMade() {
        five(at(0, 2), at(1, 4), at(3, 4));
        fail(1, Map.of(1, 3));
        fail(3, Map.of(1, 4, 3, 4));
        world.crash(0);
        world.crash(2);
        world.takeOver(0, Map.of(0, 4));
        world.takeOver(2, Map.of(2, 4));
        assertEquals(1, world.head.base(1).image().node());
        world.stopLost();
        assertTrue(world.head.stopped().contains(0));
        recover();
        assertTrue(node(4).runs(1));
    }

    // The request for a stop

    /** Node 0 fails. The one keeper of its region, node 1, is put out, but it lives and still has the backup. */
    private Stop askForTheStopOfRegionZero() {
        five(at(0, 1), at(1, 3));
        world.crash(0);
        world.takeOver(0, Map.of(0, 2));
        world.takeOver(1, Map.of(1, 3));
        world.readAll();
        assertTrue(node(2).askToStop(0).isEmpty(), "nobody was asked");
        node(2).hasNoCopy(world.head.base(0).image(), 3, 0);
        assertTrue(node(2).askToStop(0).isEmpty(), "node 4 has not answered");
        node(2).hasNoCopy(world.head.base(0).image(), 4, 0);
        var stop = node(2).askToStop(0).orElseThrow();
        assertTrue(node(2).askToStop(0).isEmpty(), "one at a time");
        return stop;
    }

    @Test
    void aHostThatHasAskedForAStopDoesNotStartTheRegion() {
        var stop = askForTheStopOfRegionZero();
        world.restore(2);
        assertFalse(node(2).has(0), "node 1 answers now");
        assertTrue(node(2).kept(stop.base()).isPresent(), "it keeps the backup, for others or for after a refusal");
        assertTrue(world.submit(stop));
        world.readAll();
        assertEquals(Set.of(0), world.head.stopped());
        recover();
        assertFalse(node(2).has(0));
    }

    /** A copy of the entry comes when the host has read the refusal and has started the region. */
    @Test
    void aRefusedStopDoesNotCountLater() {
        var stop = askForTheStopOfRegionZero();
        assertTrue(world.submit(new ComeBack(1, 1)));
        assertFalse(world.submit(stop), "node 1 has another run, and did not answer in it");
        assertTrue(world.submit(new PutOut(1, 1)));
        world.readAll();
        world.restore(2);
        assertTrue(node(2).has(0));
        recover();
        assertTrue(node(2).runs(0));
        assertFalse(world.submit(stop), "as the log stands now it would take it");
        world.readAll();
        assertTrue(node(2).runs(0));
    }

    /** The copy that came while the request was open is there after the refusal, also if nobody else has one any more. */
    @Test
    void aCopyThatCameBeforeTheRefusalStartsTheRegion() {
        var stop = askForTheStopOfRegionZero();
        world.restore(2);
        assertTrue(world.submit(new ComeBack(1, 1)));
        assertFalse(world.submit(stop));
        world.crash(1);
        world.readAll();
        for (int n : List.of(3, 4)) {
            node(2).hasNoCopy(stop.base(), n, 0);
        }
        node(2).hasNoCopy(stop.base(), 1, 1);
        assertTrue(node(2).askToStop(0).isEmpty(), "it has the backup itself");
        recover();
        assertTrue(node(2).runs(0));
    }

    /** The same if the stop is taken. Then the copy is there for the operator. */
    @Test
    void aCopyThatCameBeforeTheStopServesTheOperator() {
        var stop = askForTheStopOfRegionZero();
        world.restore(2);
        world.crash(1);
        assertTrue(world.submit(stop));
        world.readAll();
        assertTrue(world.submit(world.startingAgain(0, 4)));
        world.readAll();
        recover();
        assertTrue(node(4).runs(0));
    }

    /** After a refusal all are asked again, and the new request has a number of its own. */
    @Test
    void aRefusedStopIsAskedForAgain() {
        var stop = askForTheStopOfRegionZero();
        assertTrue(world.submit(new ComeBack(1, 1)));
        assertFalse(world.submit(stop));
        world.crash(1);
        world.readAll();
        assertTrue(node(2).askToStop(0).isEmpty());
        node(2).hasNoCopy(stop.base(), 1, 1);
        assertTrue(node(2).askToStop(0).isEmpty(), "what the others said before no longer counts");
        node(2).hasNoCopy(stop.base(), 3, 0);
        node(2).hasNoCopy(stop.base(), 4, 0);
        var again = node(2).askToStop(0).orElseThrow();
        assertNotEquals(stop.request(), again.request());
        assertTrue(world.submit(again));
    }

    /** Node 3 has no copy, says so, and gets one later from the keeper, for another region. The stop is taken, and nothing is lost by it. */
    @Test
    void aCopyThatComesAfterTheAnswerServesTheOperator() {
        world = new DirectWorld(5, 2, 1, 1, Set.of());
        world.populate(1);
        backup(0, 1);
        backup(1, 3);
        world.crash(0);
        world.takeOver(0, Map.of(0, 2, 1, 3));
        world.takeOver(1, Map.of(2, 4, 3, 4));
        world.readAll();
        var image = world.head.base(0).image();
        node(2).hasNoCopy(image, 3, 0);
        node(2).hasNoCopy(image, 4, 0);
        var stop = node(2).askToStop(0).orElseThrow();
        world.restore(3);
        world.crash(1);
        assertTrue(node(3).kept(image).isPresent());
        assertTrue(world.submit(stop));
        world.readAll();
        recover();
        assertFalse(node(2).has(0));

        assertTrue(world.submit(world.startingAgain(0, 4)));
        world.readAll();
        recover();
        assertTrue(node(4).runs(0));
        assertTrue(runs(0, E));
        settle();
    }

    // The operator

    /** Region 1 ran on without the report of region 0. The entity that had gone there is sent again, and what it had given is known. */
    @Test
    void aStoppedRegionStartsAgainFromItsLastBackup() {
        five(at(0, 1), at(1, 3));
        var other = new EntityKey(2, 1);
        assertEquals(Outcome.ACCEPTED, take(node(2).handOver(2, other, 0)));
        world.crash(0);
        world.takeOver(0, Map.of(0, 2));
        world.takeOver(1, Map.of(1, 3));
        world.readAll();
        for (int n : List.of(3, 4)) {
            node(2).hasNoCopy(world.head.base(0).image(), n, 0);
        }
        assertTrue(world.submit(node(2).askToStop(0).orElseThrow()));
        world.readAll();
        recover();
        assertTrue(node(3).runs(1), "without the report");
        assertFalse(world.head.regionsOf(2).contains(0));

        var again = world.startingAgain(0, 4);
        assertTrue(world.submit(again));
        assertFalse(world.submit(again), "it comes twice");
        world.readAll();
        assertFalse(node(4).mayStart(0));
        recover();
        assertTrue(node(4).runs(0));
        assertTrue(runs(0, E));
        settle();
        assertTrue(runs(0, other));
    }

    /** Two regions are stopped, and neither can do without the other. Once both are to start again, each reports from its backup. */
    @Test
    void stoppedRegionsDoNotWaitForEachOther() {
        five(at(0, 1), at(1, 2), at(0, 1));
        for (int n : List.of(0, 1, 2)) {
            world.takeOver(n, Map.of(n, 3 + n % 2));
        }
        world.readAll();
        world.ask(3);
        world.ask(4);
        for (int n : List.of(3, 4)) {
            world.stopping(n).forEach(stop -> assertTrue(world.submit(stop)));
        }
        world.readAll();
        assertTrue(world.head.stopped().containsAll(Set.of(0, 1)), world.head.stopped().toString());
        for (var region : List.copyOf(world.head.stopped())) {
            assertTrue(world.submit(world.startingAgain(region, 4)));
        }
        world.readAll();
        recover();
        assertTrue(node(4).runs(0));
        assertTrue(node(4).runs(1));
        settle();
    }

    // Regions without a first backup

    @Test
    void nothingRunsInARegionWithoutABackup() {
        world = new DirectWorld(4, 1, 1, 1, Set.of());
        backup(1, 2);
        assertFalse(node(0).runs(0));
        assertThrows(IllegalStateException.class, () -> node(0).expect(0));
        var entity = node(1).expect(1);
        node(1).bear(1, entity, "state of " + entity);
        assertFalse(node(1).mayHandOver(1, entity, 0));
        world.backup(0, Set.of(2));
        world.deliverBackup(0);
        world.confirm(0);
        while (world.read(1)) {
            // node 0 has not read it yet
        }
        var h = node(1).handOver(1, entity, 0);
        assertEquals(Outcome.REFUSED, node(0).take(h));
        world.readAll();
        assertTrue(node(0).runs(0));
        assertEquals(Outcome.ACCEPTED, node(0).take(h));
    }

    /** Its new host waits for nobody, but for its own first backup. */
    @Test
    void aRegionThatNeverHadABackupBeginsEmptyWithItsNewHost() {
        world = new DirectWorld(4, 1, 1, 1, Set.of());
        for (int n : List.of(1, 2, 3)) {
            backup(n, 1 + n % 3);
        }
        fail(0, Map.of(0, 1));
        assertTrue(node(1).wanted().isEmpty());
        assertTrue(node(1).has(0));
        assertFalse(node(1).runs(0));
        backup(1, 2);
        assertTrue(node(1).runs(0));
        var entity = node(1).expect(0);
        assertEquals(new EntityKey(0, 1), entity, "nobody has given this number before");
        settle();
    }

    /** Node 0 never confirmed a backup and says nothing. Region 1 doesn't wait for it, also if it gets one in the meantime. */
    @Test
    void aRegionWithoutABackupOwesNoReport() {
        world = new DirectWorld(5, 1, 1, 1, Set.of());
        for (int n : List.of(1, 2, 3)) {
            backup(n, 4);
        }
        fail(1, Map.of(1, 2));
        world.restore(2);
        assertFalse(node(2).mayStart(1));
        for (int n : List.of(2, 3)) {
            node(n).reports().forEach(r -> hostOf(r.to()).take(r));
        }
        assertTrue(node(2).mayStart(1), "region 4 has none either");
        backup(0, 4);
        assertTrue(node(2).mayStart(1), "it accepts something only now, after the takeover");
    }

    // Again after a takeover

    /** The receiver reports the entity and fails before any backup has it. The new host of the sender owes it again. */
    @Test
    void theNewHostOwesWhatAReporterLosesLater() {
        cross(0, 2);
        fail(0, Map.of(0, 3, 1, 3));
        recover();
        assertEquals(1, node(3).owed().size());
        fail(1, Map.of(2, 2, 3, 2));
        recover();
        assertFalse(runs(2, E));
        node(3).owed().forEach(this::take);
        assertTrue(runs(2, E));
        settle();
    }

    @Test
    void oneEntryRefusesAllLateMessagesOfADeadNode() {
        var fromZero = node(0).handOver(0, E, 2);
        var other = new EntityKey(1, 1);
        var fromOne = node(0).handOver(1, other, 4);
        fail(0, Map.of(0, 1, 1, 3));
        assertEquals(Outcome.REFUSED, take(fromZero));
        assertEquals(Outcome.REFUSED, take(fromOne));
        recover();
        assertTrue(runs(0, E));
        assertTrue(runs(1, other));
        settle();
    }

    /** The entity gets the same number twice, for different regions. The first message comes last. */
    @Test
    void aNumberThatIsUsedAgainAfterATakeoverIsNoOther() {
        var first = node(0).handOver(0, E, 2);
        fail(0, Map.of(0, 3, 1, 3));
        recover();
        var second = node(3).handOver(0, E, 4);
        assertEquals(first.crossing(), second.crossing());
        assertEquals(Outcome.ACCEPTED, take(second));
        assertEquals(Outcome.REFUSED, take(first));
        settle();
    }

    /**
     * The regions of a dead node go to two nodes. One of these has a confirmed backup without the entity, and the other
     * fails before it has any, so that the first backup is used once more.
     */
    @Test
    void theSameBackupUsedTwiceBringsNothingBack() {
        cross(0, 1);
        backup(0);
        // the confirmed backup has it in region 1 and owes it from region 0
        cross(1, 2);
        backup(1);
        fail(0, Map.of(0, 3, 1, 2));
        recover();
        backup(3);
        world.nodes.keySet().forEach(n -> summaries(3, n));
        fail(2, Map.of(1, 3, 4, 1, 5, 1));
        recover();
        assertTrue(runs(2, E));
        assertFalse(runs(1, E));
        settle();
    }

    @Test
    void aBirthThatOthersKnowOfDoesNotHappenAgain() {
        var child = node(0).expect(0);
        backup(0);
        node(0).bear(0, child, "state of " + child);
        assertEquals(Outcome.ACCEPTED, take(node(0).handOver(0, child, 2)));
        fail(0, Map.of(0, 1, 1, 1));
        recover();
        assertFalse(node(1).expected(0).contains(child));
        assertTrue(node(1).expect(0).ordinal() > child.ordinal());
        settle();
    }

    // Closing slots

    /**
     * Before a takeover the entity comes under one slot, and after it again under another that is delayed. Meanwhile both
     * sides have forgotten the crossing.
     */
    private Handover<String> forgottenRetry() {
        cross(0, 2);
        fail(0, Map.of(0, 3, 1, 3));
        recover();
        var late = node(3).owed().getFirst();
        backup(1);
        summaries(1, 3);
        assertTrue(node(3).owed().isEmpty());
        backup(3);
        summaries(3, 1);
        assertEquals(0, node(1).remembered(2));
        return late;
    }

    @Test
    void aLateRetryIsKnownAfterItsCrossingIsForgotten() {
        var late = forgottenRetry();
        node(1).kill(2, E);
        assertEquals(Outcome.KNOWN, take(late));
        assertFalse(runs(2, E));
    }

    /** The receiver fails before a backup has the closed slot. Then the backup has the crossing itself. */
    @Test
    void theReceiverFailsBeforeAClosedSlotIsSaved() {
        var late = forgottenRetry();
        fail(1, Map.of(2, 2, 3, 2));
        recover();
        assertTrue(runs(2, E));
        assertEquals(Outcome.KNOWN, take(late));
        settle();
    }

    @Test
    void aSummaryOfAnEarlierBackupCounts() {
        cross(0, 2);
        backup(1);
        summaries(1, 0);
        backup(0); // it owes the entity no more
        var earlier = node(0).summaries();
        backup(0);
        earlier.forEach(node(1)::take);
        assertEquals(0, node(1).remembered(2));
        settle();
    }

    @Test
    void aSummaryFromBeforeATakeoverChangesNothing() {
        cross(0, 2);
        backup(1);
        summaries(1, 0);
        backup(0); // it owes the entity no more
        var earlier = node(0).summaries();
        fail(0, Map.of(0, 2, 1, 3));
        recover();
        var child = node(2).expect(0);
        node(2).bear(0, child, "child");
        assertEquals(Outcome.ACCEPTED, take(node(2).handOver(0, child, 2)));
        var before = node(1).view(2).orElseThrow();
        assertEquals(1, before.got().get(0).epoch());
        earlier.forEach(node(1)::take); // the last confirmed backup of region 0 is still that one
        assertEquals(before, node(1).view(2).orElseThrow());
    }

    /** Node 1 is never nearer to the end of the log than two rounds of backups. */
    @Test
    void aNodeThatStaysBehindTheLogSettles() {
        for (int round = 0; round < 40; round++) {
            for (var pair : List.of(List.of(0, 2), List.of(2, 0))) {
                var from = pair.getFirst();
                var child = hostOf(from).expect(from);
                hostOf(from).bear(from, child, "child");
                assertEquals(Outcome.ACCEPTED, take(hostOf(from).handOver(from, child, pair.getLast())));
            }
            for (int n = 0; n < 4; n++) {
                world.backup(n);
                world.deliverBackup(n);
                world.confirm(n);
            }
            for (int n = 0; n < 4; n++) {
                for (int i = 0; i < 4 && (n != 1 || round > 1); i++) {
                    world.read(n);
                }
            }
            summaries(0, 1);
            summaries(1, 0);
        }
        assertTrue(node(0).owed().size() < 10, node(0).owed().size() + " owed by the one that it has to do with");
        assertTrue(node(1).owed().size() < 10, node(1).owed().size() + " owed by the one that is behind");
        assertTrue(node(0).remembered(0) < 10);
        assertTrue(node(1).remembered(2) < 10);
    }

    @Test
    void aSummaryWaitsForItsEntryInTheLog() {
        cross(0, 2);
        backup(1);
        summaries(1, 0);
        world.backup(0);
        world.deliverBackup(0);
        world.confirm(0);
        while (world.read(0)) {
            // node 1 is behind
        }
        summaries(0, 1);
        assertEquals(1, node(1).remembered(2));
        world.readAll();
        assertEquals(0, node(1).remembered(2));
    }

    /** Node 3 names region 0, which node 0 hosts, and a backup of its own that is never confirmed. */
    @Test
    void aNodeTakesOnlyItsOwnPlaceAmongTheSummariesThatWait() {
        cross(0, 2);
        backup(1);
        summaries(1, 0);
        var never = new ImageName(3, 0, Long.MAX_VALUE);
        node(1).take(new Summary<>(world.head.world(), never, 0, 0, 2, 0, Set.of(), Set.of(), null, Set.of()));
        assertEquals(1, node(1).waiting());
        world.backup(0);
        world.deliverBackup(0);
        world.confirm(0);
        while (world.read(0)) {
            // node 1 is behind
        }
        summaries(0, 1);
        world.readAll();
        assertEquals(0, node(1).remembered(2), "that of the host could wait too");
    }

    // Others

    @Test
    void messagesOfAnotherLoadAreRefused() {
        var h = node(0).handOver(0, E, 2);
        var other = new Handover<>(new UUID(8, 8), h.from(), h.epoch(), h.to(), h.slot(), h.crossing(), h.state(), h.dead());
        assertEquals(Outcome.REFUSED, take(other));
        assertEquals(Outcome.ACCEPTED, take(h));
        assertEquals(Outcome.KNOWN, take(h));
    }

    @Test
    void summariesReportsAndBackupsOfAnotherLoadAreRefusedToo() {
        var world8 = new UUID(8, 8);
        cross(0, 2);
        backup(1);
        summaries(1, 0);
        backup(0);
        for (var s : node(0).summaries()) {
            node(1).take(new Summary<>(world8, s.image(), s.from(), s.epoch(), s.to(), s.given(), s.owedSlots(), s.owed(), s.got(), s.accepted()));
        }
        assertEquals(1, node(1).remembered(2));
        world.backup(0);
        world.deliverBackup(0);
        var image = node(0).kept(new ImageName(0, 0, world.head.base(0).image().number() + 1)).orElseThrow();
        assertTrue(node(1).keep(image));
        assertFalse(node(1).keep(of(world8, image)));
        world.confirm(0);
        fail(0, Map.of(0, 3, 1, 3));
        node(3).restore(of(world8, image));
        assertFalse(node(3).has(0));
        node(3).restore(image);
        assertTrue(node(3).has(0));
        node(3).reports().forEach(node(3)::take);
        for (var n : List.of(node(1), node(2))) {
            n.reports().forEach(r -> node(3).take(new Report<>(world8, r.from(), r.fromEpoch(), r.to(), r.epoch(), r.arrivals(), r.all())));
        }
        assertFalse(node(3).mayStart(0));
        recover();
        settle();
    }

    private static NodeImage<String> of(UUID world, NodeImage<String> i) {
        return new NodeImage<>(world, i.name(), i.keepers(), i.regions(), i.bases());
    }

    @Test
    void anEntityThatIsNotHereCannotChange() {
        assertThrows(IllegalStateException.class, () -> node(0).change(1, E, "other"));
        node(0).change(0, E, "other");
        assertEquals("other", node(0).entities(0).get(E));
    }

    @Test
    void aKeeperHasTheConfirmedBackupUntilTheNextIsConfirmed() {
        var first = world.head.base(0);
        world.backup(0);
        world.deliverBackup(0);
        for (int keeper : first.keepers().keySet()) {
            assertTrue(node(keeper).kept(first.image()).isPresent());
        }
        world.confirm(0);
        world.readAll();
        for (var node : world.nodes.values()) {
            assertTrue(node.kept(first.image()).isEmpty());
        }
    }

    @Test
    void aRegionMayLeaveOnlyWithABackupFromAfterItsBorderClosed() {
        world.backup(0);
        world.deliverBackup(0);
        node(0).closeBorder(0);
        assertTrue(node(0).mayHandOver(0, E, 1), "with the wait, as to another node");
        world.confirm(0);
        world.readAll();
        assertFalse(node(0).mayLeave(0), "that backup is from before");
        backup(0);
        assertTrue(node(0).mayLeave(0));
        node(0).openBorder(0);
        assertFalse(node(0).mayLeave(0));
    }

    /** A summary without the slots that are still owed would close them. */
    @Test
    void aSlotThatIsOwedStaysOpen() {
        var h = node(0).handOver(0, E, 2);
        backup(0);
        for (Summary<String> s : node(0).summaries()) {
            node(1).take(s);
        }
        assertEquals(Outcome.ACCEPTED, take(h));
        settle();
    }
}
