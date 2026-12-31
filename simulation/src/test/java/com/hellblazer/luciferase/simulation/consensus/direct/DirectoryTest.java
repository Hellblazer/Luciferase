/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.direct;

import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.Confirm;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.GivenUp;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.PutOut;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.Stop;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.TakeOver;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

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
        return new Confirm(new ImageName(node, number), Set.of(keepers), Map.of(node, epoch));
    }

    @Test
    void aBackupNamesTwoOtherNodes() {
        assertFalse(directory.apply(confirm(0, 1, 0, 0, 1)), "itself");
        assertFalse(directory.apply(confirm(0, 1, 0, 1)), "only one");
        assertFalse(directory.apply(confirm(0, 1, 0, 1, 9)), "a node that there is not");
        assertTrue(directory.apply(confirm(0, 1, 0, 1, 2)));
        assertEquals(new ImageName(0, 1), directory.base(0).image());
    }

    /** That a node does not hear from another is no reason to name fewer keepers. The log has to put it out first. */
    @Test
    void fewerKeepersOnlyOnceTheLogHasPutNodesOut() {
        assertTrue(directory.apply(new PutOut(3)));
        assertFalse(directory.apply(confirm(0, 1, 0, 1, 3)), "it names a node that is out");
        assertFalse(directory.apply(confirm(0, 1, 0, 1)), "there are two others yet");
        assertTrue(directory.apply(confirm(0, 1, 0, 1, 2)));
        assertTrue(directory.apply(new PutOut(2)));
        assertFalse(directory.apply(confirm(0, 2, 0, 1, 2)), "a confirmation from before the entry");
        assertTrue(directory.apply(confirm(0, 2, 0, 1)));
    }

    @Test
    void anOlderBackupDoesNotReplaceALaterOne() {
        assertTrue(directory.apply(confirm(0, 2, 0, 1, 2)));
        assertFalse(directory.apply(confirm(0, 1, 0, 1, 3)));
        assertEquals(new ImageName(0, 2), directory.base(0).image());
    }

    @Test
    void aTakeoverNamesAllRegionsOfTheNode() {
        var two = new Directory(DirectWorld.WORLD, 2, Set.of(0, 1, 2, 3), Map.of(0, 0, 1, 0, 2, 2));
        assertFalse(two.apply(new TakeOver(0, Map.of(0, 1, 1, 2))), "there is no backup");
        assertTrue(two.apply(new Confirm(new ImageName(0, 1), Set.of(1, 2), Map.of(0, 0L, 1, 0L))));
        assertFalse(two.apply(new TakeOver(0, Map.of(0, 1))), "region 1 is missing");
        assertFalse(two.apply(new TakeOver(0, Map.of(0, 0, 1, 2))), "the dead node itself");
        assertTrue(two.apply(new TakeOver(0, Map.of(0, 1, 1, 2))));
        assertEquals(1, two.host(0));
        assertEquals(2, two.host(1));
        assertTrue(two.recovering(0));
        assertFalse(two.apply(new TakeOver(0, Map.of(0, 1, 1, 2))), "it has none any more");
    }

    @Test
    void onlyARegionWithoutAWorkingHostIsStopped() {
        var two = new Directory(DirectWorld.WORLD, 2, Set.of(0, 1, 2, 3), Map.of(0, 0, 1, 0, 2, 2));
        assertTrue(two.apply(new Confirm(new ImageName(0, 1), Set.of(1, 2), Map.of(1, 0L))));
        assertFalse(two.apply(new Stop(Map.of())), "none");
        assertFalse(two.apply(new Stop(Map.of(7, new GivenUp(0, null)))), "one that there is not");
        assertFalse(two.apply(two.stopping(Set.of(0))), "its host is not out");
        assertTrue(two.apply(new PutOut(0)));
        assertFalse(two.apply(two.stopping(Set.of(0, 2))), "the host of region 2 is not out");
        assertFalse(two.apply(new TakeOver(0, Map.of(0, 1, 1, 1))), "region 0 has no backup");
        assertTrue(two.apply(two.stopping(Set.of(0))));
        assertFalse(two.apply(two.stopping(Set.of(0))), "it is stopped");
        assertTrue(two.apply(new TakeOver(0, Map.of(1, 1))), "without the stopped one");
        assertFalse(two.recovering(0));
        assertTrue(two.apply(two.stopping(Set.of(1))), "its new host has not found the backup");
        assertFalse(two.apply(new Confirm(new ImageName(1, 1), Set.of(2, 3), Map.of(1, 1L))), "it runs nowhere");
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
        assertTrue(directory.apply(new PutOut(0)));
        assertFalse(directory.apply(first), "there is a later backup");
        assertTrue(directory.apply(new TakeOver(0, Map.of(0, 1))));
        assertFalse(directory.apply(second), "there is a new host");
        assertFalse(directory.stopped(0));
        assertTrue(directory.apply(directory.stopping(Set.of(0))));
    }

    @Test
    void aBackupFromBeforeATakeoverIsRefused() {
        assertTrue(directory.apply(confirm(0, 1, 0, 1, 2)));
        assertTrue(directory.apply(new TakeOver(0, Map.of(0, 1))));
        assertFalse(directory.apply(confirm(0, 2, 0, 1, 2)));
        assertEquals(new ImageName(0, 1), directory.base(0).image());
        assertTrue(directory.apply(new Confirm(new ImageName(1, 1), Set.of(2, 3), Map.of(0, 1L, 1, 0L))));
        assertFalse(directory.recovering(0));
        assertFalse(directory.inUse(new ImageName(0, 1)));
    }
}
