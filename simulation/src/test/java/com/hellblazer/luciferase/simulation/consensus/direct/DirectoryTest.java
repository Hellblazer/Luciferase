/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.direct;

import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.ComeBack;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.Confirm;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.PutOut;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.StartAgain;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.Stop;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.TakeOver;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which entries the log takes. Node n has region n.
 *
 * @author hal.hildebrand
 */
class DirectoryTest {

    private final Directory directory = new Directory(DirectWorld.WORLD, 2, Set.of(0, 1, 2, 3), Map.of(0, 0, 1, 1, 2, 2, 3, 3));

    private static Confirm confirm(int node, long number, long epoch, Integer... keepers) {
        return new Confirm(new ImageName(node, 0, number), first(keepers), Map.of(node, epoch));
    }

    /** Each in its first run. */
    private static Map<Integer, Long> first(Integer... keepers) {
        return Stream.of(keepers).collect(Collectors.toMap(k -> k, k -> 0L));
    }

    @Test
    void aBackupNamesTwoOtherNodes() {
        assertFalse(directory.apply(confirm(0, 1, 0, 0, 1)), "itself");
        assertFalse(directory.apply(confirm(0, 1, 0, 1)), "only one");
        assertFalse(directory.apply(confirm(0, 1, 0, 1, 9)), "a node that there is not");
        assertTrue(directory.apply(confirm(0, 1, 0, 1, 2)));
        assertEquals(new ImageName(0, 0, 1), directory.base(0).image());
    }

    /** That a node does not hear from another is no reason to name fewer keepers. The log has to put it out first. */
    @Test
    void fewerKeepersOnlyOnceTheLogHasPutNodesOut() {
        assertTrue(directory.apply(new PutOut(3, 0)));
        assertFalse(directory.apply(confirm(0, 1, 0, 1, 3)), "it names a node that is out");
        assertFalse(directory.apply(confirm(0, 1, 0, 1)), "there are two others yet");
        assertTrue(directory.apply(confirm(0, 1, 0, 1, 2)));
        assertTrue(directory.apply(new PutOut(2, 0)));
        assertFalse(directory.apply(confirm(0, 2, 0, 1, 2)), "a confirmation from before the entry");
        assertTrue(directory.apply(confirm(0, 2, 0, 1)));
    }

    /** A node that starts again has nothing of what it kept, whatever it said before. */
    @Test
    void aConfirmationNamesTheRunsOfItsKeepers() {
        assertTrue(directory.apply(confirm(0, 1, 0, 1, 2)));
        assertFalse(directory.apply(new ComeBack(9, 1)), "a node that there is not");
        assertTrue(directory.apply(confirm(3, 1, 0, 1, 2)));
        assertTrue(directory.apply(new TakeOver(3, 0, Map.of(3, 2))));
        assertTrue(directory.apply(new PutOut(3, 0)));
        assertFalse(directory.apply(new ComeBack(3, 2)), "not its next run");
        assertTrue(directory.apply(new ComeBack(3, 1)));
        assertFalse(directory.apply(new ComeBack(3, 1)), "the same entry again");

        assertFalse(directory.apply(confirm(0, 2, 0, 1, 3)), "the earlier run of node 3 said that it has it");
        assertEquals(new ImageName(0, 0, 1), directory.base(0).image());
        assertTrue(directory.apply(new Confirm(new ImageName(0, 0, 2), Map.of(1, 0L, 3, 1L), Map.of(0, 0L))));
        assertEquals(Map.of(1, 0L, 3, 1L), directory.base(0).keepers());
    }

    @Test
    void aNewRunCountsItsBackupsFromOne() {
        assertTrue(directory.apply(confirm(0, 7, 0, 1, 2)));
        assertTrue(directory.apply(confirm(1, 7, 0, 2, 3)));
        assertTrue(directory.apply(new TakeOver(0, 0, Map.of(0, 1))));
        assertTrue(directory.apply(new PutOut(0, 0)));
        assertTrue(directory.apply(new ComeBack(0, 1)));
        assertTrue(directory.apply(new Confirm(new ImageName(1, 0, 8), Map.of(0, 1L, 2, 0L), Map.of(0, 1L, 1, 0L))));
        assertTrue(directory.apply(new TakeOver(1, 0, Map.of(0, 0, 1, 0))));

        var late = new Confirm(new ImageName(0, 0, 8), first(2, 3), Map.of(0, 2L, 1, 1L));
        assertFalse(directory.apply(late), "a backup of the run that is over, although epochs and keepers are in order");
        assertTrue(directory.apply(new Confirm(new ImageName(0, 1, 1), first(2, 3), Map.of(0, 2L, 1, 1L))));
        assertEquals(new ImageName(0, 1, 1), directory.base(0).image());
        assertFalse(directory.apply(late));
    }

    /** Two others see that the node is dead. The entries of the second come only after the node is back and has its region again. */
    @Test
    void lateEntriesAgainstAnEarlierRunAreRefused() {
        assertTrue(directory.apply(confirm(0, 1, 0, 1, 2)));
        assertTrue(directory.apply(confirm(1, 1, 0, 2, 3)));
        assertTrue(directory.apply(new TakeOver(0, 0, Map.of(0, 1))));
        assertTrue(directory.apply(new PutOut(0, 0)));
        assertTrue(directory.apply(new ComeBack(0, 1)));
        assertTrue(directory.apply(new TakeOver(1, 0, Map.of(0, 0, 1, 2))));

        assertFalse(directory.apply(new TakeOver(0, 0, Map.of(0, 3))));
        assertFalse(directory.apply(new PutOut(0, 0)));
        assertEquals(Set.of(0), directory.regionsOf(0));
        assertTrue(directory.mayKeep(2, Set.of(0, 3)));
        assertTrue(directory.apply(new TakeOver(0, 1, Map.of(0, 3))));
        assertTrue(directory.apply(new PutOut(0, 1)));
    }

    /** The log still has region 0 with the earlier run. Until it is taken over, it is with nobody. */
    @Test
    void aNodeMayTakeOverItsOwnEarlierRun() {
        assertTrue(directory.apply(confirm(0, 1, 0, 1, 2)));
        assertFalse(directory.apply(new TakeOver(0, 0, Map.of(0, 0))), "that run is open");
        assertTrue(directory.apply(new PutOut(0, 0)));
        assertFalse(directory.apply(new TakeOver(0, 0, Map.of(0, 0))), "it is put out");
        assertTrue(directory.apply(new ComeBack(0, 1)));
        assertEquals(Set.of(), directory.regionsOf(0));
        assertEquals(Set.of(0L), directory.runsToTakeOver(0));
        assertFalse(directory.hostIsOpen(0));
        assertFalse(directory.apply(new Confirm(new ImageName(0, 1, 1), first(1, 2), Map.of(0, 0L))), "the new run does not have it");

        assertFalse(directory.apply(new TakeOver(0, 1, Map.of(0, 1))), "nor can it be taken from there");
        assertTrue(directory.apply(new TakeOver(0, 0, Map.of(0, 0))));
        assertEquals(Set.of(0), directory.regionsOf(0));
        assertEquals(1, directory.epoch(0));
        assertTrue(directory.recovering(0));
        assertTrue(directory.hostIsOpen(0));
        assertTrue(directory.mayKeep(1, Set.of(0, 2)), "its present run goes on");
        assertFalse(directory.apply(new TakeOver(0, 0, Map.of(0, 2))), "the same again");
        assertTrue(directory.apply(new Confirm(new ImageName(0, 1, 1), first(1, 2), Map.of(0, 1L))));
    }

    /** Node 1 has taken region 0 over and has started again. What it had in its earlier run its new one can't have stopped. */
    @Test
    void aNewRunAsksForNoStopOfWhatTheEarlierOneHad() {
        assertTrue(directory.apply(confirm(0, 1, 0, 1, 2)));
        assertTrue(directory.apply(new TakeOver(0, 0, Map.of(0, 1))));
        assertTrue(directory.apply(new ComeBack(1, 1)));
        assertTrue(directory.apply(new ComeBack(2, 1)));
        var answered = Map.of(2, 1L, 3, 0L);
        var base = directory.base(0).image();
        assertTrue(directory.lost(0, answered));
        assertFalse(directory.apply(new Stop(0, 1, base, 1, 1, 1, answered)));
        assertTrue(directory.apply(new TakeOver(1, 0, Map.of(0, 1, 1, 3))));
        assertTrue(directory.apply(new Stop(0, 2, base, 1, 1, 2, answered)));
    }

    /** The entry that puts it out comes later, or not at all. */
    @Test
    void aTakeoverEndsTheRun() {
        assertTrue(directory.apply(confirm(3, 1, 0, 1, 2)));
        assertTrue(directory.apply(confirm(1, 1, 0, 0, 2)));
        assertTrue(directory.apply(new TakeOver(3, 0, Map.of(3, 2))));
        assertFalse(directory.mayKeep(0, Set.of(1, 3)));
        assertFalse(directory.apply(confirm(0, 1, 0, 1, 3)), "node 3 may have started again");
        assertFalse(directory.apply(new TakeOver(1, 0, Map.of(1, 3))), "it gets no region in the run that is over");
        assertTrue(directory.apply(confirm(0, 1, 0, 1, 2)));

        assertTrue(directory.apply(new ComeBack(3, 1)), "it was not put out");
        assertFalse(directory.apply(confirm(0, 2, 0, 1, 3)), "the earlier run said so");
        assertTrue(directory.apply(new Confirm(new ImageName(0, 0, 2), Map.of(1, 0L, 3, 1L), Map.of(0, 0L))));
        assertTrue(directory.apply(new TakeOver(1, 0, Map.of(1, 3))));
    }

    /** With three nodes nothing is confirmed between the takeover and the entry that puts the node out. */
    @Test
    void aNodeThatWasTakenOverCountsUntilItIsPutOut() {
        var three = new Directory(DirectWorld.WORLD, 2, Set.of(0, 1, 2), Map.of(0, 0, 1, 1, 2, 2));
        assertTrue(three.apply(confirm(2, 1, 0, 0, 1)));
        assertTrue(three.apply(new TakeOver(2, 0, Map.of(2, 1))));
        assertFalse(three.apply(confirm(0, 1, 0, 1)), "two other nodes are not put out");
        assertFalse(three.apply(confirm(0, 1, 0, 1, 2)), "one of them was taken over");
        assertTrue(three.apply(new PutOut(2, 0)));
        assertTrue(three.apply(confirm(0, 1, 0, 1)));
    }

    /** A keeper still takes a backup from a run that its own log has not come to. The log confirms none from it. */
    @Test
    void theLogConfirmsOnlyBackupsOfTheRunThatItKnows() {
        var zero = new Directory(DirectWorld.WORLD, 2, Set.of(0, 1, 2, 3), Map.of(1, 1, 2, 2, 3, 3));
        var next = new ImageName(1, 1, 1);
        assertTrue(zero.mayStillBeConfirmed(next));
        assertFalse(zero.apply(new Confirm(next, first(2, 3), Map.of(1, 0L))));

        assertTrue(zero.mayStillBeConfirmed(new ImageName(0, 0, 1)));
        assertTrue(zero.apply(new ComeBack(0, 1)));
        assertFalse(zero.mayStillBeConfirmed(new ImageName(0, 0, 1)), "none was ever confirmed, but its run is over");
    }

    @Test
    void anOlderBackupDoesNotReplaceALaterOne() {
        assertTrue(directory.apply(confirm(0, 2, 0, 1, 2)));
        assertFalse(directory.apply(confirm(0, 1, 0, 1, 3)));
        assertEquals(new ImageName(0, 0, 2), directory.base(0).image());
    }

    @Test
    void aTakeoverNamesAllRegionsOfTheNode() {
        var two = new Directory(DirectWorld.WORLD, 2, Set.of(0, 1, 2, 3), Map.of(0, 0, 1, 0, 2, 2));
        assertTrue(two.apply(new Confirm(new ImageName(0, 0, 1), first(1, 2), Map.of(0, 0L, 1, 0L))));
        assertFalse(two.apply(new TakeOver(0, 0, Map.of(0, 1))), "region 1 is missing");
        assertFalse(two.apply(new TakeOver(0, 0, Map.of(0, 0, 1, 2))), "the dead node itself");
        assertTrue(two.apply(new TakeOver(0, 0, Map.of(0, 1, 1, 2))));
        assertEquals(1, two.host(0));
        assertEquals(2, two.host(1));
        assertTrue(two.recovering(0));
        assertFalse(two.apply(new TakeOver(0, 0, Map.of(0, 1, 1, 2))), "it has none any more");
    }

    private static final ImageName BACKUP = new ImageName(0, 0, 1);

    /** Node 1 has region 0 from node 0, whose only keeper was node 2. */
    private static Directory afterATakeover() {
        var log = new Directory(DirectWorld.WORLD, 1, Set.of(0, 1, 2, 3, 4), Map.of(0, 0, 1, 1));
        assertTrue(log.apply(new Confirm(new ImageName(1, 0, 1), first(3), Map.of(1, 0L))));
        assertTrue(log.apply(new Confirm(BACKUP, first(2), Map.of(0, 0L))));
        assertTrue(log.apply(new TakeOver(0, 0, Map.of(0, 1))));
        return log;
    }

    private static Stop stop(int host, long request, Integer... answered) {
        return new Stop(0, 1, BACKUP, host, 0, request, first(answered));
    }

    @Test
    void aRegionIsStoppedOnlyIfItsBackupCountsAsLost() {
        var log = afterATakeover();
        assertFalse(log.apply(stop(1, 1, 2, 3, 4)), "the run is open in which node 2 confirmed it, whatever it says");
        assertTrue(log.apply(new PutOut(2, 0)));
        assertFalse(log.apply(stop(1, 2, 3)), "node 4 has not answered");
        assertFalse(log.apply(new Stop(0, 1, BACKUP, 1, 0, 3, Map.of(3, 0L, 4, 7L))), "not in this run");
        assertFalse(log.apply(stop(3, 1, 1, 3, 4)), "not the host");
        assertFalse(log.apply(new Stop(0, 1, BACKUP, 1, 7, 10, first(3, 4))), "not the run of the host");
        assertFalse(log.apply(new Stop(0, 0, BACKUP, 1, 0, 4, first(3, 4))), "an old epoch");
        assertFalse(log.apply(new Stop(0, 1, new ImageName(0, 0, 2), 1, 0, 5, first(3, 4))), "another backup");
        assertFalse(log.apply(new Stop(1, 0, new ImageName(1, 0, 1), 1, 0, 6, first(3, 4))), "it runs with this host");
        assertFalse(log.apply(new Stop(9, 1, BACKUP, 1, 0, 7, first(3, 4))), "a region that there is not");
        assertFalse(log.stopped(0));
        assertTrue(log.apply(stop(1, 8, 3, 4)));
        assertEquals(Set.of(0), log.stopped());
        assertFalse(log.apply(stop(1, 9, 3, 4)), "it is stopped");
        assertFalse(log.recovering(0));
        assertTrue(log.inUse(BACKUP));
        assertFalse(log.apply(new Confirm(new ImageName(1, 0, 2), first(3), Map.of(0, 1L))), "it runs nowhere");
    }

    /** Between the two copies of the entry the last reason to refuse it goes away. */
    @Test
    void aRequestIsDecidedOnce() {
        var log = afterATakeover();
        assertFalse(log.apply(stop(1, 1, 3, 4)), "node 2 is there");
        assertTrue(log.apply(new PutOut(2, 0)));
        assertFalse(log.apply(stop(1, 1, 3, 4)));
        assertFalse(log.stopped(0));
        assertTrue(log.apply(stop(1, 2, 3, 4)));
    }

    /** The host has confirmed a backup of its own, or its run is over. */
    @Test
    void aStopComesTooLate() {
        var log = afterATakeover();
        assertTrue(log.apply(new PutOut(2, 0)));
        assertTrue(log.apply(new Confirm(new ImageName(1, 0, 2), first(3), Map.of(0, 1L, 1, 0L))));
        assertFalse(log.apply(stop(1, 1, 3, 4)));
        assertTrue(log.apply(new PutOut(3, 0)));
        assertFalse(log.apply(new Stop(0, 1, new ImageName(1, 0, 2), 1, 0, 2, first(4))), "its own is lost too, but the region runs");

        log = afterATakeover();
        assertTrue(log.apply(new PutOut(2, 0)));
        assertTrue(log.apply(new PutOut(1, 0)));
        assertFalse(log.apply(stop(1, 1, 3, 4)));
        assertTrue(log.apply(new TakeOver(1, 0, Map.of(0, 3, 1, 3))));
        assertTrue(log.apply(new ComeBack(1, 1)));
        assertFalse(log.apply(stop(1, 1, 3, 4)));
        assertFalse(log.stopped(0));
    }

    @Test
    void aTakeoverLeavesAStoppedRegionOut() {
        var log = afterATakeover();
        assertTrue(log.apply(new PutOut(2, 0)));
        assertTrue(log.apply(stop(1, 1, 3, 4)));
        assertEquals(Set.of(1), log.regionsOf(1));
        assertFalse(log.apply(new TakeOver(1, 0, Map.of(0, 3, 1, 3))));
        assertTrue(log.apply(new TakeOver(1, 0, Map.of(1, 3))));
        assertTrue(log.stopped(0));
    }

    @Test
    void anOperatorStartsAStoppedRegionOnce() {
        var log = afterATakeover();
        var again = new StartAgain(0, 1, BACKUP, 3);
        assertFalse(log.apply(again), "it is not stopped");
        assertTrue(log.apply(new PutOut(2, 0)));
        assertTrue(log.apply(stop(1, 1, 3, 4)));
        assertFalse(log.apply(new StartAgain(0, 0, BACKUP, 3)), "an old epoch");
        assertFalse(log.apply(new StartAgain(0, 1, new ImageName(0, 0, 2), 3)), "another backup");
        assertFalse(log.apply(new StartAgain(0, 1, BACKUP, 2)), "a node that is out");
        assertFalse(log.apply(new StartAgain(9, 1, BACKUP, 3)), "a region that there is not");
        assertTrue(log.apply(again));
        assertFalse(log.apply(again), "twice");
        assertEquals(3, log.host(0));
        assertEquals(2, log.epoch(0));
        assertEquals(BACKUP, log.base(0).image());
        assertTrue(log.recovering(0));

        assertTrue(log.apply(new Stop(0, 2, BACKUP, 3, 0, 1, first(1, 4))), "nobody had it after all");
        assertFalse(log.apply(again), "for an earlier stop");
        assertTrue(log.apply(new StartAgain(0, 2, BACKUP, 4)));
    }

    /** Region 2 had no backup when region 0 was taken over, but has one when an operator starts region 0 again. */
    @Test
    void aRestartLooksAnewAtWhoHasABackup() {
        var log = new Directory(DirectWorld.WORLD, 1, Set.of(0, 1, 2, 3, 4), Map.of(0, 0, 2, 3));
        assertTrue(log.apply(new Confirm(BACKUP, first(2), Map.of(0, 0L))));
        assertTrue(log.apply(new TakeOver(0, 0, Map.of(0, 1))));
        assertTrue(log.apply(new Confirm(new ImageName(3, 0, 1), first(4), Map.of(2, 0L))));
        assertTrue(log.hadNoBackup(0, 2));
        assertTrue(log.apply(new PutOut(2, 0)));
        assertTrue(log.apply(stop(1, 1, 3, 4)));
        assertTrue(log.apply(new StartAgain(0, 1, BACKUP, 1)));
        assertFalse(log.hadNoBackup(0, 2), "it may have accepted something by now");
    }

    /** Regions 0 and 2 have no backup. What counts is the entry that gives a region to its host. */
    @Test
    void aRegionWithoutABackupIsTakenOver() {
        assertTrue(directory.apply(confirm(1, 1, 0, 2, 3)));
        assertTrue(directory.apply(new TakeOver(0, 0, Map.of(0, 1))));
        assertNull(directory.base(0));
        assertFalse(directory.recovering(0), "it needs no reports");
        assertTrue(directory.apply(new PutOut(0, 0)));
        assertTrue(directory.apply(new TakeOver(1, 0, Map.of(0, 3, 1, 3))));
        assertTrue(directory.recovering(1));
        assertTrue(directory.apply(new PutOut(1, 0)));
        assertTrue(directory.apply(confirm(2, 1, 0, 3)));
        assertTrue(directory.hadNoBackup(1, 2));
        assertTrue(directory.hadNoBackup(1, 0));
        assertFalse(directory.hadNoBackup(1, 1));
    }

    @Test
    void aBackupFromBeforeATakeoverIsRefused() {
        assertTrue(directory.apply(confirm(0, 1, 0, 1, 2)));
        assertTrue(directory.apply(new TakeOver(0, 0, Map.of(0, 1))));
        assertFalse(directory.apply(confirm(0, 2, 0, 1, 2)));
        assertEquals(new ImageName(0, 0, 1), directory.base(0).image());
        assertTrue(directory.apply(new Confirm(new ImageName(1, 0, 1), first(2, 3), Map.of(0, 1L, 1, 0L))));
        assertFalse(directory.recovering(0));
        assertFalse(directory.inUse(new ImageName(0, 0, 1)));
    }
}
