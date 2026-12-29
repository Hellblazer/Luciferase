/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipLog;

import java.util.concurrent.locks.ReentrantLock;

/**
 * The log as an {@link OwnershipNode} uses it: with the lock that it holds while it hands over a block, and a state that
 * its checkpoints are of.
 *
 * @author hal.hildebrand
 */
public interface NodeLog extends OwnershipLog {

    /** Held while a block is applied, so that whoever takes it sees whole blocks only. */
    ReentrantLock lock();

    /** Gives the log the one state that its checkpoints are of. */
    void checkpointed(Checkpointed state);

    /** The state the batches are applied to, as a checkpoint holds it. */
    interface Checkpointed {
        byte[] checkpoint();

        void restore(byte[] checkpoint, long height);
    }
}
