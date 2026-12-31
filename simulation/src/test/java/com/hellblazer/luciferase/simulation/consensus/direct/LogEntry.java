/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.direct;

import java.util.Map;

/**
 * What the log decides. No entry is written for a crossing.
 *
 * @author hal.hildebrand
 */
sealed interface LogEntry {

    /**
     * All keepers that the backup names have it.
     *
     * @param keepers each with its run when it said that it has the backup. The entry is refused if the log knows of a later
     *                run of one of them, because a node that starts again has nothing
     * @param epochs the regions in it, each with the epoch that it was made under
     */
    record Confirm(ImageName image, Map<Integer, Long> keepers, Map<Integer, Long> epochs) implements LogEntry {
    }

    /**
     * The lease of a node has ended, and its regions go to others. One entry names all of them, so that everybody refuses
     * all late messages from the dead node from the same entry on. It ends the run: from here on nothing counts that the node says
     * it keeps.
     *
     * @param run the one that has ended, so that a late entry does nothing to a node that has come back
     */
    record TakeOver(int dead, long run, Map<Integer, Integer> hosts) implements LogEntry {
    }

    /**
     * Nobody has a usable backup of these regions any more. They run nowhere, nobody sends to them, and a later takeover of
     * another region can do without their reports, see {@link DirectNode#mayStart}. There is no way back yet.
     * <p>
     * Each region comes with the epoch and the backup that are given up. If either has changed before the entry has its place in
     * the log, it is refused. The log can't know who still has a backup, nor that a new host has started a region that it has
     * not confirmed a backup of yet. So only the host that has looked for the backup and not found it may submit this for its
     * region, or an operator who knows that the region runs nowhere.
     */
    record Stop(Map<Integer, GivenUp> regions) implements LogEntry {
    }

    /** {@code base}: null if the region never had a confirmed backup. */
    record GivenUp(long epoch, ImageName base) {
    }

    /** The node is out. Only from here on may a backup name fewer keepers than usual because of it. It names the run, as a takeover does. */
    record PutOut(int node, long run) implements LogEntry {
    }

    /**
     * The node has started again under its old name, with nothing, and its earlier runs are over. It is refused as long as the
     * node has regions by the log: they have to be taken over first.
     *
     * @param run the next one of this node, so that an entry that comes twice counts once
     */
    record ComeBack(int node, long run) implements LogEntry {
    }
}
