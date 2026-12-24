/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;

/**
 * An {@link OwnershipLog} that the test drives: it chooses the order of the batches, repeats them, loses submissions,
 * ends a submission without deciding it, and delays any node's view of the log. One batch is one block; the height of a
 * block is its position, from 1. Every node gets the bytes and decodes its own copy. No threads.
 */
final class ScriptedLog {

    /** A batch that was submitted and is not yet in the log or lost. */
    static final class Submission {
        final Digest from;
        final Batch  batch;
        final byte[] bytes;
        private final CompletableFuture<Void> future;

        private Submission(Digest from, Batch batch, CompletableFuture<Void> future) {
            this.from = from;
            this.batch = batch;
            this.bytes = OwnershipCodec.encode(batch);
            this.future = future;
        }

        @Override
        public String toString() {
            return batch.id().toString();
        }
    }

    private final List<Submission>      pending = new ArrayList<>();
    private final List<byte[]>          blocks  = new ArrayList<>();
    private final Map<Integer, Submission> awaiting = new HashMap<>();
    private final Map<Digest, Port>     ports   = new TreeMap<>(OwnershipMap.NODE_ORDER);
    private final Set<Digest>           members = new TreeSet<>(OwnershipMap.NODE_ORDER);

    Port port(Digest node) {
        return ports.computeIfAbsent(node, Port::new);
    }

    /** CHOAM's membership, the same for every node. */
    void members(Collection<Digest> now) {
        members.clear();
        members.addAll(now);
    }

    List<Submission> pending() {
        return List.copyOf(pending);
    }

    List<Submission> pendingFrom(Digest node) {
        return pending.stream().filter(s -> s.from.equals(node)).toList();
    }

    int height() {
        return blocks.size();
    }

    /**
     * Puts a submission into the next block. Its future ends when the submitter applies that block, as CHOAM's does,
     * unless the test ends it first.
     */
    long decide(Submission submission) {
        if (!pending.remove(submission)) {
            throw new IllegalStateException("not pending: " + submission);
        }
        blocks.add(submission.bytes);
        awaiting.put(blocks.size(), submission);
        return blocks.size();
    }

    /** Decides everything pending, in the order it was submitted. */
    int decideAll() {
        var now = pending();
        now.forEach(this::decide);
        return now.size();
    }

    /** The block at {@code height} comes out of the log again. */
    long repeat(long height) {
        blocks.add(blocks.get((int) height - 1));
        return blocks.size();
    }

    /** The submission is gone for good; its future fails. */
    void lose(Submission submission) {
        pending.remove(submission);
        submission.future.completeExceptionally(new TimeoutException("lost"));
    }

    /** The submission's future is cancelled; the batch stays in a committee member's queue and may be decided later. */
    void cancel(Submission submission) {
        submission.future.cancel(false);
    }

    /** Appends a block that no node of this test submitted. */
    long append(byte[] bytes) {
        blocks.add(bytes.clone());
        return blocks.size();
    }

    /** The batch in the block at {@code height}. */
    Batch block(long height) {
        return OwnershipCodec.decode(blocks.get((int) height - 1));
    }

    /** The height of the block that holds the batch, or 0. */
    long heightOf(BatchId id) {
        for (int i = 0; i < blocks.size(); i++) {
            if (OwnershipCodec.decode(blocks.get(i)).id().equals(id)) {
                return i + 1;
            }
        }
        return 0;
    }

    /** One node's end of the log. */
    final class Port implements OwnershipLog {
        private final Digest self;
        private Subscriber   subscriber;
        private int          cursor;
        private boolean      stopped;

        private Port(Digest self) {
            this.self = self;
        }

        @Override
        public CompletableFuture<Void> submit(Batch batch) {
            var future = new CompletableFuture<Void>();
            pending.add(new Submission(self, batch, future));
            return future;
        }

        @Override
        public void subscribe(Subscriber next) {
            subscriber = next;
        }

        @Override
        public Set<Digest> members() {
            return Collections.unmodifiableSet(members);
        }

        @Override
        public long height() {
            return cursor;
        }

        boolean behind() {
            return !stopped && cursor < blocks.size();
        }

        /** Delivers the next block to this node. */
        boolean deliver() {
            if (!behind()) {
                return false;
            }
            var height = cursor + 1L;
            try {
                subscriber.decided(OwnershipCodec.decode(blocks.get(cursor)), height);
                cursor++;
                var own = awaiting.get(cursor);
                if (own != null && own.from.equals(self)) {
                    own.future.complete(null);
                }
            } catch (RuntimeException e) {
                stopped = true;
                subscriber.failed(ApplyFailure.of(height, e));
            }
            return true;
        }

        /** A node that restarts reads the log from the start, or from a checkpoint's height. */
        void restart(long from) {
            cursor = (int) from;
            stopped = false;
        }
    }
}
