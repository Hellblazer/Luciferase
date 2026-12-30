/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.simulation.consensus.ownership.ApplyFailure;
import com.hellblazer.luciferase.simulation.consensus.ownership.Batch;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipCodec;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

/**
 * The log as a process that is no member of the group sees it, through the {@link LogGate} of a member. When the
 * connection ends it goes to the next gate and on from the batch that it has. For the experiment of RDR-027.
 * <p>
 * What it hands over has been decided and applied by a member, so it is late but never wrong. A lease that is counted
 * from the submission of a batch, and a silence that is counted from its being applied here, keep their meaning.
 *
 * @author hal.hildebrand
 */
final class RelayedLog implements NodeLog, AutoCloseable {

    private final ReentrantLock                      lock    = new ReentrantLock();
    private final List<InetSocketAddress>            gates;
    private final Set<Digest>                        members;
    private final AtomicLong                         ids     = new AtomicLong();
    private final Map<Long, CompletableFuture<Void>> waiting = new ConcurrentHashMap<>();
    private       Subscriber                         subscriber;
    private       Checkpointed                       state;
    /** The number of the next batch, from the start of the log. Guarded by the lock, as the height. */
    private       long                               next;
    private       long                               height;
    /** When each worker's last batch was applied here. */
    private final Map<Digest, Long>                  heard   = new ConcurrentHashMap<>();
    private volatile Socket                          socket;
    private volatile DataOutputStream                out;
    private volatile int                             connections;
    private volatile boolean                         closed;

    /**
     * @param gates   the gates, that to begin with first
     * @param members the members of the group
     */
    RelayedLog(List<InetSocketAddress> gates, Set<Digest> members) {
        this.gates = List.copyOf(gates);
        this.members = Set.copyOf(members);
    }

    /** After {@link #subscribe} and {@link #checkpointed}. */
    void start() {
        Thread.ofVirtual().name("relayed log").start(() -> {
            for (int i = 0; !closed; i++) {
                try (var connected = new Socket()) {
                    connected.connect(gates.get(i % gates.size()), 1_000);
                    connected.setTcpNoDelay(true);
                    socket = connected;
                    read(connected);
                } catch (IOException e) {
                    // on to the next
                } catch (RuntimeException e) {
                    lock.lock();
                    try {
                        subscriber.failed(ApplyFailure.of(height, e));
                    } finally {
                        lock.unlock();
                    }
                    return;
                } finally {
                    out = null;
                    // ended says nothing about the outcome: the caller submits the same batches again
                    waiting.values().forEach(f -> f.complete(null));
                    waiting.clear();
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
    }

    private void read(Socket connected) throws IOException {
        var in = new DataInputStream(new BufferedInputStream(connected.getInputStream()));
        var to = new DataOutputStream(new BufferedOutputStream(connected.getOutputStream()));
        to.writeLong(next);
        to.flush();
        out = to;
        connections++;
        while (true) {
            switch (in.readByte()) {
                case LogGate.CHECKPOINT -> {
                    var number = in.readLong();
                    var at = in.readLong();
                    var maps = in.readNBytes(in.readInt());
                    under(() -> {
                        state.restore(maps, at);
                        next = number;
                        height = at;
                    });
                }
                case LogGate.BATCH -> {
                    var at = in.readLong();
                    var batch = OwnershipCodec.decode(in.readNBytes(in.readInt()));
                    under(() -> {
                        subscriber.decided(batch, at);
                        heard.put(batch.id().node(), System.nanoTime());
                        next++;
                        height = at;
                    });
                }
                case LogGate.ENDED -> {
                    var submission = waiting.remove(in.readLong());
                    if (submission != null) {
                        submission.complete(null);
                    }
                }
                default -> throw new IOException("not from a gate");
            }
        }
    }

    private void under(Runnable action) {
        lock.lock();
        try {
            action.run();
        } finally {
            lock.unlock();
        }
    }

    /** Those of whom the log has had a batch in this time: what a worker has instead of a view of the group. */
    Set<Digest> heardWithin(Duration time) {
        var since = System.nanoTime() - time.toNanos();
        return heard.entrySet().stream().filter(e -> e.getValue() - since > 0).map(Map.Entry::getKey).collect(
        Collectors.toUnmodifiableSet());
    }

    /** How often it has been connected to a gate. */
    int connections() {
        return connections;
    }

    @Override
    public ReentrantLock lock() {
        return lock;
    }

    @Override
    public void checkpointed(Checkpointed state) {
        this.state = state;
    }

    @Override
    public void subscribe(Subscriber subscriber) {
        this.subscriber = subscriber;
    }

    @Override
    public CompletableFuture<Void> submit(Batch batch) {
        var submission = new CompletableFuture<Void>();
        var id = ids.getAndIncrement();
        waiting.put(id, submission);
        var to = out;
        try {
            if (to == null) {
                throw new IOException("no gate");
            }
            var bytes = OwnershipCodec.encode(batch);
            synchronized (to) {
                to.writeLong(id);
                to.writeInt(bytes.length);
                to.write(bytes);
                to.flush();
            }
        } catch (IOException e) {
            waiting.remove(id);
            submission.completeExceptionally(e);
        }
        return submission;
    }

    @Override
    public Set<Digest> members() {
        return members;
    }

    @Override
    public long height() {
        lock.lock();
        try {
            return height;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        closed = true;
        var last = socket;
        if (last != null) {
            try {
                last.close();
            } catch (IOException e) {
                // it was to end
            }
        }
    }
}
