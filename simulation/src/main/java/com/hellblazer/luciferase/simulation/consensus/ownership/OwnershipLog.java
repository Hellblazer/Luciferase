/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * The ordered log of batches as one node sees it (RDR-025, "Existing Infrastructure Audit"): submit a batch, take the
 * decided batches in order, and ask who CHOAM's members are and how high the node's own copy of the log reaches.
 * <p>
 * The one over CHOAM is {@code consensus.choam.ChoamOwnershipLog}. A scripted one is in the test tree.
 */
public interface OwnershipLog {

    /**
     * Submits one batch. The future ends when this submission does. However it ends (decided, timed out, cancelled,
     * failed) it says nothing about the outcome: only the maps do. The caller submits the same batch again until its
     * map records it as applied or its run as closed.
     */
    CompletableFuture<Void> submit(Batch batch);

    /** Gives the one subscriber every decided batch, in the log's order. */
    void subscribe(Subscriber subscriber);

    /** CHOAM's membership. */
    Set<Digest> members();

    /** The height of the last block this node has applied. */
    long height();

    /** The node's end of the log. */
    interface Subscriber {

        /**
         * A batch of the block at {@code height}. A block holds any number of batches, none included; they come one at
         * a time, in the block's order. Throwing means the node cannot apply it.
         */
        void decided(Batch batch, long height);

        /**
         * A batch could not be applied: {@code decided} threw, or the batch is of an unknown format and was never
         * handed over. Nothing more is delivered after this call.
         */
        void failed(ApplyFailure failure);
    }
}
