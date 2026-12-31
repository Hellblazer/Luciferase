/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.direct;

import com.hellblazer.luciferase.simulation.consensus.direct.DirectNode.Outcome;
import com.hellblazer.luciferase.simulation.consensus.direct.Message.Arrival;
import com.hellblazer.luciferase.simulation.consensus.direct.Message.Handover;
import com.hellblazer.luciferase.simulation.consensus.direct.Message.Report;
import com.hellblazer.luciferase.simulation.consensus.direct.Message.Summary;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    /** A keeper has a later backup, but no entry of the log confirms it. */
    @Test
    void onlyTheConfirmedBackupIsUsed() {
        var confirmed = world.head.base(0).image();
        world.backup(0);
        world.deliverBackup(0);
        var later = new ImageName(0, confirmed.number() + 1);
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
        node(3).take(new Report<>(DirectWorld.WORLD, 2, 0, 1, List.of(new Arrival<>(crossing, false, null, false)), Set.of(crossing)));
        world.nodes.values().forEach(n -> n.reports().forEach(r -> hostOf(r.to()).take(r)));
        assertTrue(node(3).mayStart(0));
        var contradiction = node(3).start(0).orElseThrow();
        assertEquals(crossing, contradiction.crossing());
        assertEquals(2, contradiction.reporter());
        assertFalse(node(3).runs(0));
        assertEquals(contradiction, node(3).start(0).orElseThrow(), "nothing has changed");
        assertTrue(node(3).start(1).isEmpty());
    }

    // Regions without a backup

    /** Node n has region n alone, and one keeper. Node 0 and its keeper fail together. */
    private void loseRegionZero() {
        world = new DirectWorld(5, 1, 1, 1, Set.of());
        world.populate(1);
        backup(0, 1);
        backup(1, 3);
        backup(2, 4);
        backup(3, 4);
        backup(4, 3);
        world.crash(0);
        world.crash(1);
        world.takeOver(0, Map.of(0, 2));
        world.takeOver(1, Map.of(1, 3));
        world.stopLost();
        world.readAll();
        recover();
    }

    private void backup(int n, int keeper) {
        world.backup(n, Set.of(keeper));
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
        assertTrue(node(3).mayHandOver(3, new EntityKey(3, 1), 0));
        world.stopLost();
        world.readAll();
        assertTrue(world.head.stopped(0));
        assertFalse(node(2).has(0));
        assertFalse(node(3).mayHandOver(3, new EntityKey(3, 1), 0));
        assertTrue(node(2).owed().isEmpty(), "it is kept, but not sent");
        assertEquals(Set.of(1, 3, 4), node(2).summaries().stream().map(Summary::to).collect(Collectors.toSet()));
        assertTrue(node(2).image(Set.of(3)).regions().get(2).owed().containsKey(new Crossing(other, 2)));
    }

    /** The log can't know that the new host runs it, so whoever submits the entry has to. If a node runs the region all the same, it ends there. */
    @Test
    void aStoppedRegionRunsNowhere() {
        fail(0, Map.of(0, 3, 1, 3));
        recover();
        assertTrue(node(3).runs(0));
        world.submit(world.head.stopping(Set.of(0)));
        world.readAll();
        assertFalse(node(3).has(0));
        assertTrue(node(3).runs(1));
    }

    /** The backup of region 1 is from before the stop, so that something may have gone to region 0 that it doesn't know of. */
    @Test
    void aBackupFromBeforeTheStopNeedsTheReportOfTheStoppedRegion() {
        loseRegionZero();
        assertEquals(Set.of(0), world.head.stopped());
        assertTrue(node(3).has(1));
        assertFalse(node(3).runs(1));
        assertFalse(node(3).mayStart(1));
    }

    /** Region 1 waits, but it reports to the others. */
    @Test
    void aBackupFromAfterTheStopDoesWithoutTheReport() {
        loseRegionZero();
        backup(2, 4);
        fail(2, Map.of(2, 4));
        recover();
        assertTrue(node(4).runs(2));
        assertFalse(node(3).runs(1));
    }

    /** Whether it was confirmed after the stop does not matter. */
    @Test
    void aBackupThatWasOnlyConfirmedAfterTheStopIsNotEnough() {
        world = new DirectWorld(5, 1, 1, 1, Set.of());
        world.populate(1);
        backup(0, 1);
        backup(1, 3);
        backup(3, 4);
        world.crash(0);
        world.crash(1);
        world.takeOver(0, Map.of(0, 3));
        world.takeOver(1, Map.of(1, 3));
        world.backup(2, Set.of(4));
        world.deliverBackup(2);
        world.stopLost();
        world.confirm(2);
        fail(2, Map.of(2, 4));
        recover();
        assertTrue(node(4).has(2));
        assertFalse(node(4).mayStart(2));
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
    void anOutdatedSummaryChangesNothing() {
        cross(0, 2);
        backup(1);
        summaries(1, 0);
        backup(0); // it owes the entity no more
        var outdated = node(0).summaries();
        backup(0);
        outdated.forEach(node(1)::take);
        assertEquals(1, node(1).remembered(2));
        summaries(0, 1);
        assertEquals(0, node(1).remembered(2));
        settle();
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
        var image = node(0).kept(new ImageName(0, world.head.base(0).image().number() + 1)).orElseThrow();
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
            n.reports().forEach(r -> node(3).take(new Report<>(world8, r.from(), r.to(), r.epoch(), r.arrivals(), r.all())));
        }
        assertFalse(node(3).mayStart(0));
        recover();
        settle();
    }

    private static NodeImage<String> of(UUID world, NodeImage<String> i) {
        return new NodeImage<>(world, i.name(), i.keepers(), i.regions(), i.stopped());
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
        for (int keeper : first.keepers()) {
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
