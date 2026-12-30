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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
 * An {@link OwnershipLog} over the CHOAM of one {@link GroupMember}.
 * <p>
 * CHOAM's thread takes {@link #lock} at a block's first batch, holds it through them all, handing each to the subscriber
 * as it comes, and releases it when the block ends, so that whoever takes the lock sees whole blocks only. A subscriber
 * that decides on a copy of its maps queues what it has to report meanwhile (see
 * {@link com.hellblazer.luciferase.simulation.consensus.ownership.SubmitRule}).
 * <p>
 * CHOAM only logs what its executor throws, so nothing is thrown to it from the blocks or a restore. A batch that cannot
 * be applied, a checkpoint that cannot be written or restored, and anything else that is thrown on the way, an
 * {@link Error} included, is a failure: the subscriber is told, {@link #failed()} completes, nothing more is delivered
 * and no checkpoint is written of the state. The process is then to exit (RDR-025, "Failures").
 *
 * @author hal.hildebrand
 */
public final class ChoamOwnershipLog implements NodeLog, ClusterExecutor {

    private static final Logger logger = LoggerFactory.getLogger(ChoamOwnershipLog.class);

    private final ReentrantLock           lock        = new ReentrantLock();
    private final Path                    directory;
    private final Duration                timeout;
    private final AtomicInteger           files       = new AtomicInteger();
    private final CompletableFuture<Void> failure     = new CompletableFuture<>();
    /** The submitters of the block CHOAM is executing. Only CHOAM's thread uses it, and the next two. */
    private final List<CompletableFuture<?>> submitters = new ArrayList<>();
    private long                          executing;
    /** Whether the lock is held for that block; guarded by the lock. */
    private boolean                       holding;
    private volatile GroupMember          node;
    private Subscriber                    subscriber;
    private NodeLog.Checkpointed          state;
    private long                          height;
    private boolean                       failed;

    /**
     * @param directory for the files of checkpoints
     * @param timeout how long one submission may take to be decided before its future fails
     */
    public ChoamOwnershipLog(Path directory, Duration timeout) {
        this.directory = directory;
        this.timeout = timeout;
    }

    @Override
    public ReentrantLock lock() {
        return lock;
    }

    /** The node whose CHOAM this is the log of: made after its executor, so given later. */
    public void attach(GroupMember node) {
        this.node = node;
    }

    @Override
    public void checkpointed(NodeLog.Checkpointed state) {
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
    public CompletableFuture<Void> failed() {
        return failure;
    }

    @Override
    public void beginBlock(ULong at, Digest hash) {
        // if the processing of a block throws, CHOAM's thread goes on to the next with the lock still held for that one
        if (lock.isHeldByCurrentThread() && holding) {
            try {
                fail(executing, new IllegalStateException("The block at height " + executing + " never ended"));
            } finally {
                holding = false;
                lock.unlock();
            }
        }
        executing = at.longValue();
        submitters.clear();
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    @Override
    public void execute(int index, Digest hash, Transaction tx, CompletableFuture onComplete) {
        hold();
        if (onComplete != null) {
            submitters.add(onComplete);
        }
        if (failed) {
            return;
        }
        try {
            var batch = BytesValue.parseFrom(tx.getContent()).getValue().toByteArray();
            subscriber.decided(OwnershipCodec.decode(batch), executing);
        } catch (Throwable e) {
            fail(executing, e);
        }
    }

    @Override
    public void endBlock(ULong at, Digest hash) {
        hold();
        try {
            if (!failed) {
                height = at.longValue();
            }
        } finally {
            holding = false;
            lock.unlock();
        }
        submitters.forEach(s -> s.completeAsync(() -> null));
        submitters.clear();
    }

    /** Takes the lock for the block that CHOAM is executing, if it has not yet. */
    private void hold() {
        if (!(lock.isHeldByCurrentThread() && holding)) {
            lock.lock();
            holding = true;
        }
    }

    /** Under the lock: nothing more is delivered, and no checkpoint is written. */
    private void fail(long at, Throwable e) {
        if (failed) {
            return;
        }
        failed = true;
        logger.error("Cannot apply the log at height {}: nothing more is delivered, and this process is to exit", at, e);
        try {
            subscriber.failed(ApplyFailure.of(at, e));
        } catch (Throwable again) {
            logger.error("The subscriber cannot be told of the failure at height {}", at, again);
        } finally {
            failure.completeExceptionally(new IllegalStateException("Cannot apply the log at height " + at, e));
        }
    }

    private void failUnderLock(long at, Throwable e) {
        under(() -> {
            fail(at, e);
            return null;
        });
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
            var written = false;
            try {
                // the state is read under the lock, and written without it
                var bytes = under(() -> {
                    if (failed) {
                        throw new IllegalStateException("The log has failed; no checkpoint of its state is written");
                    }
                    return state.checkpoint();
                });
                try (var out = new GZIPOutputStream(Files.newOutputStream(file))) {
                    out.write(bytes);
                }
                written = true;
                return file.toFile();
            } catch (IOException e) {
                failUnderLock(at.longValue(), e);
                throw new UncheckedIOException(e);
            } catch (RuntimeException | Error e) {
                failUnderLock(at.longValue(), e);
                throw e;
            } finally {
                if (!written) {
                    delete(file);
                }
            }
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
            } catch (Throwable e) {
                failUnderLock(at, e);
            } finally {
                delete(file);
            }
        };
    }

    /** Restores the checkpoint of the block at {@code at} into the subscriber's state. */
    void restore(byte[] checkpoint, long at) {
        under(() -> {
            if (failed) {
                return null;
            }
            try {
                state.restore(checkpoint, at);
                height = at;
            } catch (Throwable e) {
                fail(at, e);
            }
            return null;
        });
    }

    private static void delete(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            logger.warn("Cannot delete the checkpoint file {}", file, e);
        }
    }
}
