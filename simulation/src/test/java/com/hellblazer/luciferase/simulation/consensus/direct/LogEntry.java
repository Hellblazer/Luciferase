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
     * @param run the one that has ended, so that a late entry does nothing to what a node has that has come back. What the named run
     *            still has can be taken over after the return too, also by the node itself
     */
    record TakeOver(int dead, long run, Map<Integer, Integer> hosts) implements LogEntry {
    }

    /**
     * The new host of a region has not found its confirmed backup and asks for the region to be stopped. It then runs nowhere,
     * nobody sends to it, and another region can do without its report, see {@link DirectNode#mayStart}.
     * <p>
     * The log takes it only from the host, in its present run, while the region has just this epoch and this backup and the
     * host has confirmed none of its own. And it refuses it unless each run is over in which a keeper confirmed the backup,
     * and each other node whose run is open has said in that run that it has no copy. That is no proof that there is none: a
     * node can get one after it has answered, and one that is put out may still have one. No safety rests on it. It is there so
     * that no region is stopped without need.
     *
     * @param host     who asks
     * @param run      its run
     * @param request  the number of the request in this run. The log decides each once, and what it has refused stays refused
     * @param answered the nodes that have no copy, each with the run in which it said so
     */
    record Stop(int region, long epoch, ImageName base, int host, long run, long request, Map<Integer, Long> answered) implements LogEntry {
    }

    /**
     * An operator has decided that a stopped region starts again. It gets a new epoch and this host, which looks for the
     * backup and waits for reports as after a takeover. Refused unless the region is stopped with just this epoch and this
     * backup. So it counts once, and never for a later stop. One that comes before the stop is refused, and can be submitted again.
     */
    record StartAgain(int region, long epoch, ImageName base, int host) implements LogEntry {
    }

    /** The node is out. Only from here on may a backup name fewer keepers than usual because of it. It names the run, as a takeover does. */
    record PutOut(int node, long run) implements LogEntry {
    }

    /**
     * The node has started again under its old name, with nothing, and its earlier runs are over. Regions that the log
     * still has with an earlier run run nowhere until they are taken over.
     *
     * @param run the next one of this node, so that an entry that comes twice counts once
     */
    record ComeBack(int node, long run) implements LogEntry {
    }
}
