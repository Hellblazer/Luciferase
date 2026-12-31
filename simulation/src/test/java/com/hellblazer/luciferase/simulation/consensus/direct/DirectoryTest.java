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
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.GivenUp;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.PutOut;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.Stop;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.TakeOver;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
        assertFalse(directory.apply(new ComeBack(3, 1)), "it still has a region");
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
        assertFalse(two.apply(new TakeOver(0, 0, Map.of(0, 1, 1, 2))), "there is no backup");
        assertTrue(two.apply(new Confirm(new ImageName(0, 0, 1), first(1, 2), Map.of(0, 0L, 1, 0L))));
        assertFalse(two.apply(new TakeOver(0, 0, Map.of(0, 1))), "region 1 is missing");
        assertFalse(two.apply(new TakeOver(0, 0, Map.of(0, 0, 1, 2))), "the dead node itself");
        assertTrue(two.apply(new TakeOver(0, 0, Map.of(0, 1, 1, 2))));
        assertEquals(1, two.host(0));
        assertEquals(2, two.host(1));
        assertTrue(two.recovering(0));
        assertFalse(two.apply(new TakeOver(0, 0, Map.of(0, 1, 1, 2))), "it has none any more");
    }

    @Test
    void onlyARegionWithoutAWorkingHostIsStopped() {
        var two = new Directory(DirectWorld.WORLD, 2, Set.of(0, 1, 2, 3), Map.of(0, 0, 1, 0, 2, 2));
        assertTrue(two.apply(new Confirm(new ImageName(0, 0, 1), first(1, 2), Map.of(1, 0L))));
        assertFalse(two.apply(new Stop(Map.of())), "none");
        assertFalse(two.apply(new Stop(Map.of(7, new GivenUp(0, null)))), "one that there is not");
        assertFalse(two.apply(two.stopping(Set.of(0))), "its host is not out");
        assertTrue(two.apply(new PutOut(0, 0)));
        assertFalse(two.apply(two.stopping(Set.of(0, 2))), "the host of region 2 is not out");
        assertFalse(two.apply(new TakeOver(0, 0, Map.of(0, 1, 1, 1))), "region 0 has no backup");
        assertTrue(two.apply(two.stopping(Set.of(0))));
        assertFalse(two.apply(two.stopping(Set.of(0))), "it is stopped");
        assertTrue(two.apply(new TakeOver(0, 0, Map.of(1, 1))), "without the stopped one");
        assertFalse(two.recovering(0));
        assertTrue(two.apply(two.stopping(Set.of(1))), "its new host has not found the backup");
        assertFalse(two.apply(new Confirm(new ImageName(1, 0, 1), first(2, 3), Map.of(1, 1L))), "it runs nowhere");
        assertEquals(Set.of(0, 1), two.stopped());
        assertEquals(Set.of(2), two.regionsOf(2));
    }

    /** The backup seems lost. Before the entry has its place in the log, a later backup is confirmed or the region taken over. */
    @Test
    void aStopCountsOnlyForWhatItGivesUp() {
        assertTrue(directory.apply(confirm(0, 1, 0, 1, 2)));
        var first = directory.stopping(Set.of(0));
        assertTrue(directory.apply(confirm(0, 2, 0, 1, 2)));
        var second = directory.stopping(Set.of(0));
        assertTrue(directory.apply(new PutOut(0, 0)));
        assertFalse(directory.apply(first), "there is a later backup");
        assertTrue(directory.apply(new TakeOver(0, 0, Map.of(0, 1))));
        assertFalse(directory.apply(second), "there is a new host");
        assertFalse(directory.stopped(0));
        assertTrue(directory.apply(directory.stopping(Set.of(0))));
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
