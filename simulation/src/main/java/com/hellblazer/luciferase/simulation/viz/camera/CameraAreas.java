/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.camera;

import com.hellblazer.luciferase.common.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What the camera servers of other machines are told: the entities of this machine that are in the {@link CameraArea} each
 * asks for. {@link CameraPeer} is the other end.
 * <p>
 * <b>The conversation</b>, over TCP, little-endian. This end opens with {@link #HELLO}, which holds the version of the
 * format, the edge of the world (a float), the simulation's run (8 bytes), the machine's name and the address at which
 * browsers find this camera server (for each the number of its bytes, 4, and they). The other end sends its area, and sends
 * it again whenever it has changed. From then on it gets a message for each frame, the number of bytes (4) and a
 * {@link CameraFrame} of what is in the area. No bytes at all are a sign of life, sent when there was nothing else for a second.
 * <p>
 * Whoever connects can see the whole world and is not asked who it is, so the port belongs on a network that only the
 * machines of the world are on.
 * <p>
 * <b>One that is far off</b> costs the simulation little. When nothing is in its area and the area is further than
 * {@link #FAR} from this machine's regions, it is not a reason to ask for the next frame until {@link #poll()} has been
 * called {@link #REST} times. Nearer, an entity may arrive with any frame.
 *
 * @author hal.hildebrand
 */
final class CameraAreas implements AutoCloseable {

    /** "LCA" and version 1. */
    static final int HELLO       = 'L' | 'C' << 8 | 'A' << 16 | 1 << 24;
    /** Up to and with the number of bytes in the name. */
    static final int HELLO_BYTES = 20;
    /** More of anything than this, and what came is no message. */
    static final int MAX_BYTES   = 1 << 30;

    /** Entities are this far outside their machine's regions at most, or else may be seen a little late. */
    private static final float FAR    = 64;
    private static final int  REST    = 2;
    private static final long LIFE_MS = 1000;

    private static final Logger log = LoggerFactory.getLogger(CameraAreas.class);

    private final ServerSocket listener;
    private final byte[]       address;
    private final Runnable     wish;
    private final Clock        clock;
    private final Set<Link>    links = ConcurrentHashMap.newKeySet();
    /** What a link opens with, or null while there is no simulation. */
    private volatile byte[]    hello;
    private volatile String    machine;
    private volatile CameraMap map;

    /**
     * @param listener where the others connect; closed with this
     * @param address  where browsers find this camera server, or an empty string
     * @param wish     run when a frame is wanted that was not before
     * @param clock    says when a sign of life is due
     */
    CameraAreas(ServerSocket listener, String address, Runnable wish, Clock clock) {
        this.listener = listener;
        this.address = address.getBytes(StandardCharsets.UTF_8);
        this.wish = wish;
        this.clock = clock;
        Thread.ofPlatform().daemon().name("camera-areas").start(this::accept);
    }

    int port() {
        return listener.getLocalPort();
    }

    void begun(float worldSize, String machine, long run) {
        this.machine = machine;
        var name = machine.getBytes(StandardCharsets.UTF_8);
        hello = ByteBuffer.allocate(HELLO_BYTES + name.length + 4 + address.length).order(ByteOrder.LITTLE_ENDIAN).putInt(HELLO)
                          .putFloat(worldSize).putLong(run).putInt(name.length).put(name).putInt(address.length).put(address).array();
    }

    /** The simulation is gone, and so are its entities: the others connect again when there is one. */
    void ended() {
        hello = null;
        map = null;
        links.forEach(Link::close);
    }

    /** Which regions this machine has. Without a map, any area may be near. */
    void map(CameraMap map) {
        this.map = map;
    }

    boolean wanted() {
        for (var link : links) {
            if (link.resting == 0 && !link.area.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** To be called a few times a second. */
    void poll() {
        for (var link : links) {
            link.rest();
        }
    }

    void publish(CameraFrame frame) {
        links.forEach(link -> link.offer(frame));
    }

    @Override
    public void close() {
        try {
            listener.close();
        } catch (IOException e) {
            log.debug("Not closed cleanly", e);
        }
        ended();
    }

    private void accept() {
        while (!listener.isClosed()) {
            try {
                var socket = listener.accept();
                var opening = hello;
                if (opening == null) {
                    socket.close();
                    continue;
                }
                var link = new Link(socket, opening);
                links.add(link);
                link.start();
                // The simulation may have ended before the link was among those closed for it
                if (hello != opening) {
                    link.close();
                }
            } catch (IOException e) {
                if (!listener.isClosed()) {
                    log.error("No further camera server can connect at port {}", port(), e);
                }
                return;
            }
        }
    }

    /** One other camera server: a thread that reads its areas and one that sends it frames. */
    private final class Link {
        private final Socket     socket;
        private final byte[]     opening;
        private volatile CameraArea area = CameraArea.NONE;
        private volatile int     resting;
        private volatile boolean closed;
        private CameraFrame      next;

        Link(Socket socket, byte[] opening) {
            this.socket = socket;
            this.opening = opening;
        }

        void start() {
            Thread.ofPlatform().daemon().name("camera-area-reader").start(this::listen);
            Thread.ofPlatform().daemon().name("camera-area-sender").start(this::send);
        }

        synchronized void offer(CameraFrame frame) {
            next = frame;
            notifyAll();
        }

        synchronized void rest() {
            if (resting > 0 && --resting == 0) {
                wish.run();
            }
        }

        private synchronized void rests(int polls, CameraArea of) {
            // A newer area has not been looked at yet.
            if (of == area) {
                resting = polls;
            }
        }

        private synchronized CameraFrame take() throws InterruptedException {
            if (next == null) {
                wait(LIFE_MS);
            }
            var frame = next;
            next = null;
            return frame;
        }

        private void listen() {
            try (socket) {
                var in = socket.getInputStream();
                while (true) {
                    var count = CameraPeer.read(in, 4).getInt();
                    if (count < 0 || count > MAX_BYTES / 12) {
                        throw new IOException("an area of " + count + " places");
                    }
                    var said = CameraArea.read(CameraPeer.read(in, 12 * count));
                    synchronized (this) {
                        area = said;
                        resting = 0;
                    }
                    wish.run();
                }
            } catch (IOException e) {
                log.debug("A camera server is gone: {}", String.valueOf(e));
            } finally {
                close();
            }
        }

        private void send() {
            try (socket) {
                socket.setTcpNoDelay(true);
                var out = socket.getOutputStream();
                out.write(opening);
                var nothing = new byte[4];
                long said = clock.nanoTime();
                boolean empty = true, far = false;
                CameraArea measured = null;
                CameraMap by = null;
                while (!closed) {
                    var frame = take();
                    // Also while there are frames, but nothing in them for the other end
                    if (clock.nanoTime() - said >= LIFE_MS * 1_000_000) {
                        out.write(nothing);
                        said = clock.nanoTime();
                    }
                    if (frame == null) {
                        continue;
                    }
                    var asked = area;
                    var part = frame.in(asked);
                    var regions = map;
                    if (asked != measured || regions != by) {
                        measured = asked;
                        by = regions;
                        far = regions != null && asked.isFar(regions, machine, FAR);
                    }
                    rests(part.size == 0 && far ? REST : 0, asked);
                    // That nothing is there is said once.
                    if (part.size > 0 || !empty) {
                        var message = ByteBuffer.allocate(4 + part.bytes()).order(ByteOrder.LITTLE_ENDIAN).putInt(part.bytes());
                        part.write(message);
                        out.write(message.array());
                        said = clock.nanoTime();
                    }
                    empty = part.size == 0;
                }
            } catch (IOException | InterruptedException e) {
                log.debug("A camera server's connection broke: {}", String.valueOf(e));
            } finally {
                close();
            }
        }

        void close() {
            closed = true;
            links.remove(this);
            try {
                socket.close();
            } catch (IOException e) {
                log.debug("Not closed cleanly", e);
            }
        }
    }
}
