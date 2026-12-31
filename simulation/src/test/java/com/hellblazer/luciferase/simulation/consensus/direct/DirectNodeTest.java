/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.direct;

import com.hellblazer.luciferase.simulation.consensus.direct.DirectNode.Outcome;
import com.hellblazer.luciferase.simulation.consensus.direct.Message.Handover;
import com.hellblazer.luciferase.simulation.consensus.direct.Message.Summary;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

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
        backup(0);
        var owing = node(0).summaries();
        summaries(1, 0);
        backup(0);
        var done = node(0).summaries();
        done.forEach(node(1)::take);
        assertEquals(0, node(1).remembered(2));
        owing.forEach(node(1)::take);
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
        assertFalse(node(0).mayHandOver(0, E, 1), "to its own node");
        assertTrue(node(0).mayHandOver(0, E, 2), "to another");
        world.confirm(0);
        world.readAll();
        assertFalse(node(0).mayLeave(0), "that backup is from before");
        backup(0);
        assertTrue(node(0).mayLeave(0));
        node(0).openBorder(0);
        assertFalse(node(0).mayLeave(0));
        assertTrue(node(0).mayHandOver(0, E, 1));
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
