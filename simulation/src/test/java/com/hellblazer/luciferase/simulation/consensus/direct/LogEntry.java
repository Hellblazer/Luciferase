/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.direct;

import java.util.Map;
import java.util.Set;

/**
 * What the log decides. No entry is written for a crossing.
 *
 * @author hal.hildebrand
 */
sealed interface LogEntry {

    /**
     * All keepers that the backup names have it.
     *
     * @param epochs the regions in it, each with the epoch that it was made under
     */
    record Confirm(ImageName image, Set<Integer> keepers, Map<Integer, Long> epochs) implements LogEntry {
    }

    /**
     * The lease of a node has ended, and its regions go to others. One entry names all of them, so that everybody refuses
     * all late messages from the dead node from the same entry on.
     */
    record TakeOver(int dead, Map<Integer, Integer> hosts) implements LogEntry {
    }

    /**
     * Nobody has a usable backup of these regions any more. They run nowhere, nobody sends to them, and a later takeover of
     * another region can do without their reports, see {@link DirectNode#mayStart}. Whoever submits it has looked for the
     * backup: the log can't know who still has one.
     */
    record Stop(Set<Integer> regions) implements LogEntry {
    }

    /** The node is out. Only from here on may a backup name fewer keepers than usual because of it. */
    record PutOut(int node) implements LogEntry {
    }
}
