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

import java.io.IOException;
import java.net.BindException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The simulation's end of the line to camera servers, processes of their own on the same machine: it hands them where every
 * entity is ({@link CameraFrame}) after a tick. {@link CameraFeedReader} is the other end.
 * <p>
 * <b>The conversation</b>, over a Unix domain socket, little-endian. The simulation opens with {@link #HELLO}, which holds
 * the version of the format, the edge of the world (a float), its run (8 bytes) and the machine's name (the number of its
 * bytes, 4, and they). The camera server then asks for each frame with one byte, and gets the first that is published after
 * that. It asks again when it has the frame, and not at all while no one looks, so a frame is copied only when someone will
 * see it, and frames cannot pile up. Each message to it opens with its kind, {@link #FRAME} or {@link #MAP}, and the number
 * of bytes that follow (4 each). A map comes before the first frame and before the one after it has changed.
 * <p>
 * <b>Nothing a camera server does holds up the simulation.</b> {@link #publish} leaves the frame for a thread of that
 * server's own, which waits when the server is slow, hangs or dies.
 *
 * @author hal.hildebrand
 */
public final class CameraFeed implements AutoCloseable {

    /** "LCF" and version 2. */
    static final int HELLO       = 'L' | 'C' << 8 | 'F' << 16 | 2 << 24;
    /** Without the name. */
    static final int HELLO_BYTES = 20;
    static final int FRAME       = 0;
    static final int MAP         = 1;
    static final int KIND_BYTES  = 8;

    private static final Logger log = LoggerFactory.getLogger(CameraFeed.class);

    private final Path                path;
    private final float               worldSize;
    private final long                run;
    private final byte[]              machine;
    private final ServerSocketChannel listener;
    private final Set<Follower>       followers = ConcurrentHashMap.newKeySet();

    private volatile CameraMap        map;

    private CameraFeed(Path path, float worldSize, String machine, long run, ServerSocketChannel listener) {
        this.path = path;
        this.worldSize = worldSize;
        this.machine = machine.getBytes(StandardCharsets.UTF_8);
        this.run = run;
        this.listener = listener;
    }

    /** The feed of a simulation that has the whole world. */
    public static CameraFeed open(Path path, float worldSize) throws IOException {
        return open(path, worldSize, "", 0);
    }

    /**
     * Listens at {@code path} until it is closed. Only this user's processes can connect. A socket file that a dead process
     * left there is replaced.
     *
     * @param machine the name of the machine that this simulation is a part of the world on, as in the {@link CameraMap}
     * @param run     higher each time the simulation is started there
     * @throws IOException something else is at {@code path}, a live process listens there, or no socket can be made there
     */
    public static CameraFeed open(Path path, float worldSize, String machine, long run) throws IOException {
        removeStale(path);
        var listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            listener.bind(UnixDomainSocketAddress.of(path));
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        } catch (IOException | RuntimeException e) {
            listener.close();
            throw e;
        }
        var feed = new CameraFeed(path, worldSize, machine, run, listener);
        Thread.ofPlatform().daemon().name("camera-feed").start(feed::accept);
        log.info("Camera servers can follow the entities at {}", path);
        return feed;
    }

    private static void removeStale(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isOther()) {
            throw new IOException("there is a file already, and it is no socket");
        }
        try (var live = SocketChannel.open(UnixDomainSocketAddress.of(path))) {
            throw new BindException("another process listens there");
        } catch (BindException taken) {
            throw taken;
        } catch (IOException dead) {
            Files.delete(path);
        }
    }

    /** True when a camera server has asked for a frame that it has not got yet. */
    public boolean wanted() {
        for (var follower : followers) {
            if (follower.asked) {
                return true;
            }
        }
        return false;
    }

    /**
     * Says who has which region from the next frame on. Not needed where one simulation has the whole world. Returns at once.
     */
    public void map(CameraMap map) {
        this.map = map;
    }

    /** Leaves {@code frame} for every camera server that has asked for one. Returns at once. */
    public void publish(CameraFrame frame) {
        for (var follower : followers) {
            follower.offer(frame);
        }
    }

    /** Ends every connection and removes the socket file. */
    @Override
    public void close() {
        try {
            listener.close();
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log.warn("The camera feed at {} was not closed cleanly", path, e);
        }
        followers.forEach(Follower::close);
    }

    private void accept() {
        while (listener.isOpen()) {
            try {
                var follower = new Follower(listener.accept());
                followers.add(follower);
                follower.thread.start();
                if (!listener.isOpen()) {
                    follower.close();
                }
            } catch (IOException e) {
                if (listener.isOpen()) {
                    log.error("No further camera server can connect at {}", path, e);
                }
                return;
            }
        }
    }

    /** One camera server. */
    private final class Follower {
        private final SocketChannel channel;
        private final Thread        thread = Thread.ofPlatform().daemon().name("camera-feed-follower").unstarted(this::run);
        private volatile boolean    asked;
        private CameraFrame         next;

        Follower(SocketChannel channel) {
            this.channel = channel;
        }

        synchronized void offer(CameraFrame frame) {
            if (asked) {
                asked = false;
                next = frame;
                notifyAll();
            }
        }

        private synchronized CameraFrame ask() throws InterruptedException {
            asked = true;
            while (next == null) {
                wait();
            }
            var frame = next;
            next = null;
            return frame;
        }

        private void run() {
            log.info("A camera server follows the entities");
            try (channel) {
                var request = ByteBuffer.allocate(1);
                var out = ByteBuffer.allocateDirect(HELLO_BYTES + machine.length).order(ByteOrder.LITTLE_ENDIAN);
                write(out.putInt(HELLO).putFloat(worldSize).putLong(run).putInt(machine.length).put(machine).flip());
                CameraMap told = null;
                while (channel.read(request.clear()) > 0) {
                    var frame = ask();
                    var now = map;
                    if (now != told) {
                        var regions = now.write();
                        write(ByteBuffer.allocate(KIND_BYTES).order(ByteOrder.LITTLE_ENDIAN).putInt(MAP).putInt(regions.remaining()).flip());
                        write(regions);
                        told = now;
                    }
                    int bytes = KIND_BYTES + frame.bytes();
                    if (out.capacity() < bytes) {
                        out = ByteBuffer.allocateDirect(bytes + bytes / 4).order(ByteOrder.LITTLE_ENDIAN);
                    }
                    frame.write(out.clear().putInt(FRAME).putInt(frame.bytes()));
                    write(out.flip());
                }
            } catch (IOException | InterruptedException e) {
                log.debug("A camera server's connection broke: {}", String.valueOf(e));
            } finally {
                followers.remove(this);
                log.info("A camera server is gone");
            }
        }

        private void write(ByteBuffer out) throws IOException {
            while (out.hasRemaining()) {
                channel.write(out);
            }
        }

        void close() {
            // Ends a wait for a frame, and closes the channel under a read or a write
            thread.interrupt();
        }
    }
}
