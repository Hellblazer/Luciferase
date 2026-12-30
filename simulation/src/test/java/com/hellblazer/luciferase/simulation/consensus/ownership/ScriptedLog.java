/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * An {@link OwnershipLog} that the test drives: it chooses the order of the batches, repeats them, loses submissions,
 * ends a submission without deciding it, and delays any node's view of the log. As in CHOAM a block holds any number of
 * batches, none included, and every block has a height: its position, from 1. Every node gets the bytes and decodes its
 * own copy. No threads.
 */
final class ScriptedLog {

    /** A batch that was submitted and is not yet in the log or lost. */
    static final class Submission {
        final Digest from;
        final Batch  batch;
        final byte[] bytes;
        private final CompletableFuture<Void> future;
        /** Whether the submitting node is told when the future ends: {@link Port#submitWatched}. */
        private       boolean                 watched;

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
    private final List<List<byte[]>>    blocks  = new ArrayList<>();
    private final Map<Integer, List<Submission>> awaiting = new HashMap<>();
    private final Map<Digest, Port>     ports   = new TreeMap<>(OwnershipMap.NODE_ORDER);
    private final Set<Digest>           members = new TreeSet<>(OwnershipMap.NODE_ORDER);

    Port port(Digest node) {
        return ports.computeIfAbsent(node, Port::new);
    }

    /**
     * An independent copy: the blocks, what is pending or awaits its block, and where each node has got to. The nodes
     * are not copied: each has to subscribe to its port again and say what hears of an ended submission.
     *
     * @param twins filled with the copy of each submission of this log
     */
    ScriptedLog copy(Map<Submission, Submission> twins) {
        var copy = new ScriptedLog();
        copy.members.addAll(members);
        copy.blocks.addAll(blocks); // a block is not changed once it is there
        copy.decoded.addAll(decoded);
        ports.forEach((node, port) -> {
            var twin = copy.port(node);
            twin.cursor = port.cursor;
            twin.stopped = port.stopped;
        });
        Function<Submission, Submission> twin = s -> twins.computeIfAbsent(s, copy::twin);
        pending.forEach(s -> copy.pending.add(twin.apply(s)));
        awaiting.forEach((height, own) -> copy.awaiting.put(height, own.stream().map(twin).toList()));
        return copy;
    }

    /** A copy of a submission for this log, its future ended if the original's has, and watched if that one is. */
    Submission twin(Submission original) {
        var twin = new Submission(original.from, original.batch, new CompletableFuture<>());
        if (original.future.isDone()) {
            // What hung on the original has run; nothing is hung on the copy
            original.future.whenComplete((v, e) -> {
                if (e == null) {
                    twin.future.complete(null);
                } else {
                    twin.future.completeExceptionally(e);
                }
            });
            twin.watched = original.watched;
        } else if (original.watched) {
            port(twin.from).watch(twin);
        }
        return twin;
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
        return decideTogether(List.of(submission));
    }

    /** Puts the submissions into one block, in this order. */
    long decideTogether(List<Submission> submissions) {
        for (var submission : submissions) {
            if (!pending.remove(submission)) {
                throw new IllegalStateException("not pending: " + submission);
            }
        }
        blocks.add(submissions.stream().map(s -> s.bytes).toList());
        awaiting.put(blocks.size(), List.copyOf(submissions));
        return blocks.size();
    }

    /** A block that holds no batch, as CHOAM's checkpoint, assembly and reconfiguration blocks do. */
    long appendEmpty() {
        blocks.add(List.of());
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
        blocks.add(List.of(bytes.clone()));
        return blocks.size();
    }

    /** What the world and the tests read of the blocks; a node decodes each block itself. */
    private final List<List<Batch>> decoded = new ArrayList<>();

    /** The batches in the block at {@code height}, in order. */
    List<Batch> batches(long height) {
        while (decoded.size() < height) {
            decoded.add(blocks.get(decoded.size()).stream().map(OwnershipCodec::decode).toList());
        }
        return decoded.get((int) height - 1);
    }

    /** The batch in the block at {@code height}, which holds one. */
    Batch block(long height) {
        var batches = batches(height);
        if (batches.size() != 1) {
            throw new IllegalStateException("the block at " + height + " holds " + batches.size() + " batches");
        }
        return batches.getFirst();
    }

    /** The height of the block that holds the batch, or 0. */
    long heightOf(BatchId id) {
        for (int i = 0; i < blocks.size(); i++) {
            if (batches(i + 1).stream().anyMatch(b -> b.id().equals(id))) {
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
        /** What hears that a watched submission of this node has ended. */
        Consumer<BatchId>    whenEnded = id -> {
        };

        private Port(Digest self) {
            this.self = self;
        }

        @Override
        public CompletableFuture<Void> submit(Batch batch) {
            var future = new CompletableFuture<Void>();
            pending.add(new Submission(self, batch, future));
            return future;
        }

        /** {@link #submit}, and {@link #whenEnded} hears when the submission's future ends. */
        void submitWatched(Batch batch) {
            submit(batch);
            watch(pending.getLast());
        }

        private void watch(Submission submission) {
            submission.watched = true;
            submission.future.whenComplete((v, e) -> whenEnded.accept(submission.batch.id()));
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
                for (var bytes : blocks.get(cursor)) {
                    subscriber.decided(OwnershipCodec.decode(bytes), height);
                }
                cursor++;
                for (var own : awaiting.getOrDefault(cursor, List.of())) {
                    if (own.from.equals(self)) {
                        own.future.complete(null);
                    }
                }
            } catch (RuntimeException e) {
                stopped = true;
                subscriber.failed(ApplyFailure.of(height, e));
            }
            return true;
        }

        /**
         * A node that restarts reads the log from the start, or from a checkpoint's height. It never applies the blocks
         * that a checkpoint covers, so the futures of its own submissions in them time out, as CHOAM's do.
         */
        void restart(long from) {
            for (int height = cursor + 1; height <= from; height++) {
                for (var own : awaiting.getOrDefault(height, List.of())) {
                    if (own.from.equals(self)) {
                        own.future.completeExceptionally(new TimeoutException("covered by a checkpoint"));
                    }
                }
            }
            cursor = (int) from;
            stopped = false;
        }
    }
}
