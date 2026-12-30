/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.choam.TransactionExecutor;
import com.hellblazer.delos.choam.support.CheckpointState;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.cryptography.Digest;
import org.joou.ULong;

import java.io.File;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * What a {@link GroupMember} applies the log to: the transactions, and the checkpoint of what they made.
 *
 * @author hal.hildebrand
 */
public interface ClusterExecutor extends TransactionExecutor {

    /** The function CHOAM calls to write a checkpoint of the state at the given height. */
    Function<ULong, File> checkpointer();

    /** The function CHOAM calls with a checkpoint it has assembled from its peers. */
    BiConsumer<HashedBlock, CheckpointState> restorer();

    /**
     * Completes, with what was thrown, if the executor could not apply a block or restore a checkpoint. The state is
     * then not that of the log any more, and the process is to exit (RDR-025, "Failures"). Never completes normally.
     */
    default CompletableFuture<Void> failed() {
        return new CompletableFuture<>();
    }

    /** Makes the executor of one node, each time the node starts. */
    @FunctionalInterface
    interface Factory {
        /**
         * @param member    the node's member digest
         * @param directory a new directory for the executor's files
         */
        ClusterExecutor make(Digest member, Path directory);
    }
}
