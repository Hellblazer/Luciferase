/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.camera;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.EOFException;
import java.io.IOException;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;

/**
 * The camera server's end of a {@link CameraFeed}: it shows the simulation's frames on a {@link CameraStream}. While no
 * simulation listens at the path it tries again twice a second, and the stream has no world. Every simulation it finds is a
 * new world, whose ticks may start anew, so browsers do not go from one to the next on one connection.
 *
 * @author hal.hildebrand
 */
public final class CameraFeedReader implements AutoCloseable {

    /** More entities than this in a frame, and what came is no frame. */
    private static final int  MAX_ENTITIES = 50_000_000;
    private static final long RETRY_MS     = 500;

    private static final Logger log = LoggerFactory.getLogger(CameraFeedReader.class);

    private final Path         path;
    private final CameraStream stream;
    private final Thread       thread = Thread.ofPlatform().daemon().name("camera-feed-reader").unstarted(this::run);

    /** The simulation, or null while there is none. */
    private SocketChannel    channel;
    private boolean          asked;
    private volatile boolean closed;
    private volatile long    tick = -1;

    /** Shows what is published at {@code path} on {@code stream}, from {@link #start()} on. */
    public CameraFeedReader(Path path, CameraStream stream) {
        this.path = path;
        this.stream = stream;
        stream.onArrival(this::ask);
    }

    public void start() {
        thread.start();
    }

    /** The tick of the last frame that came, or -1 when none has come from the simulation there is now. */
    public long tick() {
        return tick;
    }

    public synchronized boolean connected() {
        return channel != null;
    }

    @Override
    public void close() {
        closed = true;
        thread.interrupt();
    }

    private void run() {
        log.info("Looking for a simulation at {}", path);
        String said = null;
        while (!closed) {
            String why;
            try (var found = SocketChannel.open(UnixDomainSocketAddress.of(path))) {
                follow(found);
                why = "";
            } catch (IOException e) {
                why = String.valueOf(e.getMessage());
            } catch (RuntimeException e) {
                log.error("The simulation at {} could not be followed", path, e);
                why = e.toString();
            }
            if (lost()) {
                log.warn("The simulation at {} is gone ({})", path, why);
                said = null;
            } else if (!closed && !why.equals(said)) {
                log.info("No simulation at {} yet ({})", path, why);
                said = why;
            }
            try {
                Thread.sleep(RETRY_MS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** Shows the frames that come over {@code found}, until it ends with an exception. */
    private void follow(SocketChannel found) throws IOException {
        var hello = read(found, ByteBuffer.allocate(CameraFeed.HELLO_BYTES)).order(ByteOrder.LITTLE_ENDIAN);
        if (hello.getInt() != CameraFeed.HELLO) {
            throw new IOException("it does not speak this version of the camera feed");
        }
        float worldSize = hello.getFloat();
        synchronized (this) {
            channel = found;
            asked = false;
        }
        stream.setWorldSize(worldSize);
        log.info("Following the simulation at {}, a world of {}", path, worldSize);

        var header = ByteBuffer.allocateDirect(CameraFrame.HEADER_BYTES);
        var in = ByteBuffer.allocateDirect(CameraFrame.HEADER_BYTES);
        while (true) {
            read(found, header.clear());
            int entities = CameraFrame.entities(header);
            if (entities < 0 || entities > MAX_ENTITIES) {
                throw new IOException("a frame of " + entities + " entities");
            }
            int bytes = CameraFrame.HEADER_BYTES + CameraFrame.ENTITY_BYTES * entities;
            if (in.capacity() < bytes) {
                in = ByteBuffer.allocateDirect(bytes + bytes / 4);
            }
            in.clear().limit(bytes).put(header);
            read(found, in);
            var frame = CameraFrame.read(in);
            tick = frame.tick();
            synchronized (this) {
                asked = false;
            }
            stream.publish(frame);
            ask();
        }
    }

    /** Fills {@code into} up to its limit and turns it around. */
    private static ByteBuffer read(SocketChannel from, ByteBuffer into) throws IOException {
        while (into.hasRemaining()) {
            if (from.read(into) < 0) {
                throw new EOFException("it ended");
            }
        }
        return into.position(0);
    }

    /** Asks for a frame, unless one is on its way or there is no one to show it to. */
    private synchronized void ask() {
        if (channel == null || asked || stream.size() == 0) {
            return;
        }
        asked = true;
        try {
            channel.write(ByteBuffer.allocate(1));
        } catch (IOException e) {
            // The thread that reads finds out too, and deals with it.
            log.debug("No frame could be asked for: {}", String.valueOf(e));
        }
    }

    /** Ends what a simulation showed. Returns false when there was none. */
    private boolean lost() {
        synchronized (this) {
            if (channel == null) {
                return false;
            }
            channel = null;
        }
        tick = -1;
        stream.close();
        return true;
    }
}
