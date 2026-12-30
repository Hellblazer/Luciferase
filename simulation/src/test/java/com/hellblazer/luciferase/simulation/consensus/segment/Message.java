/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.segment;

import com.hellblazer.luciferase.simulation.consensus.segment.SegmentCopy.Body;
import com.hellblazer.luciferase.simulation.consensus.segment.SegmentCopy.Change;

import java.util.List;
import java.util.SortedMap;

/**
 * What workers send each other. Any message can be lost, come late, twice, or out of order.
 *
 * @author hal.hildebrand
 */
sealed interface Message {

    long segment();

    /**
     * From the owner to a backup, or to one that is to become a backup: the changes after {@code after}, or the whole
     * copy. It is also the question whether the owner may go on running.
     *
     * @param since the owner's {@link SegmentCopy#since}
     * @param whole null if the changes do
     * @param runs  whether the owner has a permission to run
     * @param asked the owner's clock when it sent this
     */
    record Save(long segment, long epoch, long since, long after, List<Change> changes, SegmentCopy whole, boolean runs,
                long asked)
    implements Message {
    }

    /**
     * The answer: the owner may run for a while from {@code asked} on.
     *
     * @param change the last change that the backup has, or -1 if it needs the whole copy
     */
    record Kept(long segment, long epoch, long since, long change, long asked) implements Message {
    }

    /**
     * Between the backups: the sender has stopped answering the owner of this epoch.
     *
     * @param waited whether every permission that it gave has run out
     */
    record Silent(long segment, long epoch, long since, long change, boolean waited) implements Message {
    }

    /** Between backups that are both silent: a newer copy than the one the receiver has. */
    record Newer(long segment, long epoch, SegmentCopy copy) implements Message {
    }

    /** From owner to owner: all that waits in the outbox for the segment, by number. */
    record Transfer(long segment, long from, SortedMap<Long, Body> bodies) implements Message {
    }

    /** The answer to a transfer: up to this number everything from {@code segment} is saved in {@code by}. */
    record Safe(long segment, long by, long number) implements Message {
    }

    /** To the owner of {@code segment}: is anything on its way to {@code closing}, which is to be replaced? */
    record AnyLeft(long segment, long closing, long since) implements Message {
    }

    /** Nothing is on its way from {@code from} to {@code segment}, and nothing will be. */
    record NoneLeft(long segment, long from, long since) implements Message {
    }
}
