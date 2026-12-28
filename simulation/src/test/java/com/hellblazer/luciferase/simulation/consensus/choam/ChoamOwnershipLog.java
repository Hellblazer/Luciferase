/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.google.protobuf.ByteString;
import com.google.protobuf.BytesValue;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.CheckpointState;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.simulation.consensus.ownership.ApplyFailure;
import com.hellblazer.luciferase.simulation.consensus.ownership.Batch;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipCodec;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipLog;
import org.joou.ULong;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.zip.GZIPOutputStream;

/**
 * An {@link OwnershipLog} over the CHOAM of one {@link GroupMember}, for tests. RDR-025's phase 3 builds the
 * one of the main code.
 * <p>
 * The batches of a block are collected as CHOAM executes them and handed over together when it ends the block, under
 * {@link #lock}, so that whoever takes the lock sees whole blocks only. A batch that cannot be applied, or a checkpoint
 * that cannot be restored, is reported to the subscriber, and nothing more is delivered.
 *
 * @author hal.hildebrand
 */
final class ChoamOwnershipLog implements OwnershipLog, ClusterExecutor {

    /** The state the batches are applied to, as a checkpoint holds it. */
    interface Checkpointed {
        byte[] checkpoint();

        void restore(byte[] checkpoint, long height);
    }

    private record Executed(byte[] batch, CompletableFuture<?> onComplete) {
    }

    private final ReentrantLock  lock    = new ReentrantLock();
    private final Path           directory;
    private final Duration       timeout;
    private final AtomicInteger  files   = new AtomicInteger();
    /** Of the block CHOAM is executing. Only CHOAM's thread uses it. */
    private final List<Executed> block   = new ArrayList<>();
    private volatile GroupMember  node;
    private Subscriber           subscriber;
    private Checkpointed         state;
    private long                 height;
    private boolean              failed;

    /** @param timeout how long one submission may take to be decided before its future fails */
    ChoamOwnershipLog(Path directory, Duration timeout) {
        this.directory = directory;
        this.timeout = timeout;
    }

    /** Held while a block is applied. */
    ReentrantLock lock() {
        return lock;
    }

    /** The node whose CHOAM this is the log of: made after its executor, so given later. */
    void attach(GroupMember node) {
        this.node = node;
    }

    void checkpointed(Checkpointed state) {
        this.state = state;
    }

    @Override
    public void subscribe(Subscriber subscriber) {
        this.subscriber = subscriber;
    }

    @Override
    public CompletableFuture<Void> submit(Batch batch) {
        var message = BytesValue.newBuilder().setValue(ByteString.copyFrom(OwnershipCodec.encode(batch))).build();
        try {
            return node.choam().getSession().submit(message, timeout).thenAccept(applied -> {
            });
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    @Override
    public Set<Digest> members() {
        return node.choamMembers();
    }

    @Override
    public long height() {
        return under(() -> height);
    }

    @Override
    public void beginBlock(ULong at, Digest hash) {
        block.clear();
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    @Override
    public void execute(int index, Digest hash, Transaction tx, CompletableFuture onComplete) {
        byte[] batch;
        try {
            batch = BytesValue.parseFrom(tx.getContent()).getValue().toByteArray();
        } catch (IOException e) {
            batch = new byte[0]; // does not decode, so the block's end reports it
        }
        block.add(new Executed(batch, onComplete));
    }

    @Override
    public void endBlock(ULong at, Digest hash) {
        var executed = List.copyOf(block);
        block.clear();
        under(() -> {
            deliver(executed, at.longValue());
            return null;
        });
        executed.stream().filter(e -> e.onComplete() != null).forEach(e -> e.onComplete().completeAsync(() -> null));
    }

    private void deliver(List<Executed> executed, long at) {
        if (failed) {
            return;
        }
        try {
            for (var each : executed) {
                subscriber.decided(OwnershipCodec.decode(each.batch()), at);
            }
            height = at;
        } catch (RuntimeException e) {
            fail(at, e);
        }
    }

    /** Under the lock: nothing more is delivered. */
    private void fail(long at, Exception e) {
        failed = true;
        subscriber.failed(ApplyFailure.of(at, e));
    }

    private <T> T under(Supplier<T> action) {
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Function<ULong, File> checkpointer() {
        return at -> {
            var file = directory.resolve("ownership-" + at.longValue() + "-" + files.getAndIncrement() + ".gz");
            var bytes = under(() -> state.checkpoint());
            try (var out = new GZIPOutputStream(Files.newOutputStream(file))) {
                out.write(bytes);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return file.toFile();
        };
    }

    @Override
    public BiConsumer<HashedBlock, CheckpointState> restorer() {
        return (from, checkpoint) -> {
            var at = from.height().longValue();
            var file = directory.resolve("restore-" + at + "-" + files.getAndIncrement() + ".bin");
            try {
                checkpoint.assemble(file.toFile());
                restore(Files.readAllBytes(file), at);
            } catch (IOException | RuntimeException e) {
                under(() -> {
                    fail(at, e);
                    return null;
                });
            }
        };
    }

    /** Restores the checkpoint of the block at {@code at} into the subscriber's state. */
    void restore(byte[] checkpoint, long at) {
        under(() -> {
            try {
                state.restore(checkpoint, at);
                height = at;
            } catch (RuntimeException e) {
                fail(at, e);
            }
            return null;
        });
    }
}
