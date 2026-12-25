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
import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.choam.TransactionExecutor;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.CheckpointState;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.cryptography.Digest;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.zip.GZIPOutputStream;

/**
 * The state machine of one CHOAM node in the phase 1 cluster: a ledger of the transaction identifiers applied, where
 * each was applied, and a chain value that depends on their order. It writes all of that as a checkpoint and restores
 * it, which is what RDR-025 phase 1 needs in place of the ownership maps.
 * <p>
 * Its state lasts no longer than the node: each node of the cluster has a new one. So it leaves
 * {@code lastExecuted()} at its default, null, and a node that starts from a kept block store executes the stored chain
 * again from the last checkpoint.
 *
 * @author hal.hildebrand
 */
final class LedgerExecutor implements TransactionExecutor {

    /** One place in the log where a transaction was applied. */
    record Place(long height, int index) {
    }

    private static final Logger log = LoggerFactory.getLogger(LedgerExecutor.class);

    private final Path                        directory;
    private final Map<Long, List<Place>>      applied           = new LinkedHashMap<>();
    private final Map<Long, Long>             appliedNanos      = new LinkedHashMap<>();
    private final AtomicInteger               checkpointsWritten = new AtomicInteger();
    private final List<Long>                  checkpointHeights = Collections.synchronizedList(new ArrayList<>());
    private final List<Long>                  restoredHeights   = Collections.synchronizedList(new ArrayList<>());
    private final List<Set<Long>>             restoredTransactions = Collections.synchronizedList(new ArrayList<>());
    private       long                        chain;
    private       long                        height            = -1;

    LedgerExecutor(Path directory) {
        this.directory = directory;
    }

    static ByteString payload(long id, int padding) {
        var buffer = ByteBuffer.allocate(Long.BYTES + padding);
        buffer.putLong(id);
        buffer.position(0);
        return ByteString.copyFrom(buffer);
    }

    static BytesValue message(long id, int padding) {
        return BytesValue.newBuilder().setValue(payload(id, padding)).build();
    }

    @Override
    public synchronized void beginBlock(ULong blockHeight, Digest hash) {
        height = blockHeight.longValue();
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    @Override
    public void execute(int index, Digest hash, Transaction tx, CompletableFuture onComplete) {
        final long id;
        try {
            id = BytesValue.parseFrom(tx.getContent()).getValue().asReadOnlyByteBuffer().getLong();
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException("Not a ledger transaction: " + hash, e);
        }
        synchronized (this) {
            applied.computeIfAbsent(id, k -> new ArrayList<>(1)).add(new Place(height, index));
            appliedNanos.putIfAbsent(id, System.nanoTime());
            chain = 31 * chain + id;
        }
        if (onComplete != null) {
            onComplete.completeAsync(() -> id);
        }
    }

    synchronized boolean contains(long id) {
        return applied.containsKey(id);
    }

    /** The nanosecond reading at which this node first applied the transaction, or null. For measurements. */
    synchronized Long appliedNanos(long id) {
        return appliedNanos.get(id);
    }

    /** Where each transaction was applied, in the order first applied. */
    synchronized Map<Long, List<Place>> applications() {
        var copy = new LinkedHashMap<Long, List<Place>>();
        applied.forEach((id, places) -> copy.put(id, List.copyOf(places)));
        return copy;
    }

    synchronized int distinct() {
        return applied.size();
    }

    /** A value that two nodes share only if they applied the same transactions in the same order. */
    synchronized long chain() {
        return chain;
    }

    /** The height of the last block whose transactions, or whose checkpoint, this ledger reflects. */
    synchronized long height() {
        return height;
    }

    List<Long> checkpointHeights() {
        return List.copyOf(checkpointHeights);
    }

    List<Long> restoredHeights() {
        return List.copyOf(restoredHeights);
    }

    /** The transactions each restored checkpoint held, in the order of {@link #restoredHeights()}. */
    List<Set<Long>> restoredTransactions() {
        return List.copyOf(restoredTransactions);
    }

    /** The function CHOAM calls to write a checkpoint of the state at the given height. */
    Function<ULong, File> checkpointer() {
        return at -> {
            var file = directory.resolve(
            "checkpoint-" + at.longValue() + "-" + checkpointsWritten.getAndIncrement() + ".gz");
            synchronized (this) {
                try (var out = new DataOutputStream(
                new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(file))))) {
                    out.writeLong(chain);
                    var sorted = new TreeMap<>(applied);
                    out.writeInt(sorted.size());
                    for (var entry : sorted.entrySet()) {
                        out.writeLong(entry.getKey());
                        out.writeInt(entry.getValue().size());
                        for (var place : entry.getValue()) {
                            out.writeLong(place.height());
                            out.writeInt(place.index());
                        }
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
            checkpointHeights.add(at.longValue());
            return file.toFile();
        };
    }

    /** The function CHOAM calls with a checkpoint it has assembled from its peers. */
    BiConsumer<HashedBlock, CheckpointState> restorer() {
        return (block, state) -> {
            var file = directory.resolve("restore-" + block.height().longValue() + ".bin");
            try {
                state.assemble(file.toFile());
                synchronized (this) {
                    try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
                        applied.clear();
                        chain = in.readLong();
                        for (int entries = in.readInt(); entries > 0; entries--) {
                            var id = in.readLong();
                            var places = new ArrayList<Place>();
                            for (int count = in.readInt(); count > 0; count--) {
                                places.add(new Place(in.readLong(), in.readInt()));
                            }
                            applied.put(id, places);
                        }
                    }
                    height = block.height().longValue();
                    restoredTransactions.add(Set.copyOf(applied.keySet()));
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            restoredHeights.add(block.height().longValue());
            log.info("Restored the ledger from the checkpoint at height: {}", block.height());
        };
    }
}
