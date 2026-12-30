/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.luciferase.simulation.consensus.ownership.ApplyFailure;
import com.hellblazer.luciferase.simulation.consensus.ownership.Batch;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipCodec;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipLog;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipMaps;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lets processes that are no members of the group use the log through one member: it passes on what they submit, and
 * sends them every decided batch in the log's order. The other end is a {@link RelayedLog}.
 * <p>
 * For the experiment of RDR-027. It is plain TCP without authentication, and its member runs no entities. It keeps the
 * maps and the last batches, so that whoever connects again gets what it missed, and whoever is new, or was away for
 * too long, gets the maps as they are.
 *
 * @author hal.hildebrand
 */
final class LogGate implements OwnershipLog.Subscriber, NodeLog.Checkpointed, AutoCloseable {

    static final byte CHECKPOINT = 1;
    static final byte BATCH      = 2;
    static final byte ENDED      = 3;

    private record Kept(byte[] batch, long height) {
    }

    private final ChoamOwnershipLog log;
    private final int               keeps;
    private final ServerSocket      server;
    private final Set<Socket>       open   = ConcurrentHashMap.newKeySet();
    /** The maps after the last batch. This and the next two are guarded by the gate's monitor. */
    private       OwnershipMaps     maps   = new OwnershipMaps();
    private       long              height;
    /** The last batches; the number of the first of them is {@link #dropped}, counted from the start of the log. */
    private final List<Kept>        kept   = new ArrayList<>();
    private       long              dropped;
    private volatile boolean        closed;

    /** @param keeps so many batches at least are kept for those that connect again */
    LogGate(ChoamOwnershipLog log, int keeps) throws IOException {
        this.log = log;
        this.keeps = keeps;
        this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        log.subscribe(this);
        log.checkpointed(this);
        Thread.ofVirtual().name("log gate").start(this::accept);
    }

    InetSocketAddress address() {
        return new InetSocketAddress(server.getInetAddress(), server.getLocalPort());
    }

    @Override
    public synchronized void decided(Batch batch, long at) {
        maps.apply(batch, at);
        height = at;
        kept.add(new Kept(OwnershipCodec.encode(batch), at));
        if (kept.size() > 2 * keeps) {
            kept.subList(0, keeps).clear();
            dropped += keeps;
        }
        notifyAll();
    }

    @Override
    public void failed(ApplyFailure failure) {
        close();
    }

    @Override
    public synchronized byte[] checkpoint() {
        return maps.checkpoint();
    }

    /** The member got a checkpoint itself. The number of batches before it is not known, so nobody can go on here. */
    @Override
    public void restore(byte[] checkpoint, long at) {
        throw new UnsupportedOperationException("a gate at a member that did not see the log from its start");
    }

    private void accept() {
        while (!closed) {
            try {
                var socket = server.accept();
                socket.setTcpNoDelay(true);
                open.add(socket);
                Thread.ofVirtual().name("log gate reader").start(() -> serve(socket));
            } catch (IOException e) {
                return;
            }
        }
    }

    private void serve(Socket socket) {
        try (socket) {
            var in = new DataInputStream(socket.getInputStream());
            var out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
            var next = in.readLong();
            Thread.ofVirtual().name("log gate writer").start(() -> send(socket, out, next));
            while (true) {
                var submission = in.readLong();
                var batch = OwnershipCodec.decode(in.readNBytes(in.readInt()));
                log.submit(batch).whenComplete((done, failed) -> Thread.ofVirtual().start(() -> ended(socket, out, submission)));
            }
        } catch (IOException e) {
            // the worker has gone, or has gone to another gate
        } finally {
            open.remove(socket);
            synchronized (this) {
                notifyAll();
            }
        }
    }

    private void ended(Socket socket, DataOutputStream out, long submission) {
        try {
            synchronized (out) {
                out.writeByte(ENDED);
                out.writeLong(submission);
                out.flush();
            }
        } catch (IOException e) {
            quietly(socket);
        }
    }

    /** @param next the number of the first batch that the worker does not have, 0 if it has nothing */
    private void send(Socket socket, DataOutputStream out, long next) {
        try {
            while (true) {
                byte[] checkpoint = null;
                List<Kept> batches;
                long at;
                synchronized (this) {
                    while (next == dropped + kept.size() && !closed && open.contains(socket)) {
                        wait();
                    }
                    if (closed || !open.contains(socket)) {
                        return;
                    }
                    at = height;
                    if (next < dropped) {
                        checkpoint = maps.checkpoint();
                        next = dropped + kept.size();
                    }
                    if (next > dropped + kept.size()) {
                        // this member is behind the one that the worker had: it waits here for the rest
                        wait();
                        continue;
                    }
                    batches = List.copyOf(kept.subList((int) (next - dropped), kept.size()));
                }
                synchronized (out) {
                    if (checkpoint != null) {
                        out.writeByte(CHECKPOINT);
                        out.writeLong(next);
                        out.writeLong(at);
                        out.writeInt(checkpoint.length);
                        out.write(checkpoint);
                    }
                    for (var each : batches) {
                        out.writeByte(BATCH);
                        out.writeLong(each.height());
                        out.writeInt(each.batch().length);
                        out.write(each.batch());
                    }
                    out.flush();
                }
                next += batches.size();
            }
        } catch (IOException e) {
            // the reader notices too
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            quietly(socket);
        }
    }

    private static void quietly(AutoCloseable what) {
        try {
            what.close();
        } catch (Exception e) {
            // it was to end
        }
    }

    @Override
    public void close() {
        closed = true;
        quietly(server);
        open.forEach(LogGate::quietly);
        synchronized (this) {
            notifyAll();
        }
    }
}
