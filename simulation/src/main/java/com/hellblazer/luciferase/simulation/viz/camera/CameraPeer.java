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
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;

/**
 * The camera server of another machine, and what it shows of the area this one asks it for ({@link CameraAreas}). It is
 * looked for until it is there, and again when it is gone. One that has said nothing for {@link #SILENCE_MS} is gone, and so
 * are its entities.
 *
 * @author hal.hildebrand
 */
final class CameraPeer implements AutoCloseable {

    static final int SILENCE_MS = 2500;

    private static final int  CONNECT_MS = 2000;
    private static final long RETRY_MS   = 500;
    /** Frames that wait to be shown. One evens out how irregularly they come, and more would only be delay. */
    private static final int  WAITING    = 2;

    private static final Logger log = LoggerFactory.getLogger(CameraPeer.class);

    /** @param address where browsers find that camera server, or an empty string */
    record Speaker(float worldSize, String machine, long run, String address) {}

    private final InetSocketAddress       at;
    private final Thread                  reader = Thread.ofPlatform().daemon().name("camera-peer-reader").unstarted(this::run);
    private final Thread                  sender = Thread.ofPlatform().daemon().name("camera-peer-sender").unstarted(this::tell);
    private final ArrayDeque<CameraFrame> waiting = new ArrayDeque<>();
    private Socket            socket;
    private Speaker           speaker;
    private String            address = "";
    private CameraFrame       shown;
    private CameraArea        area    = CameraArea.NONE;
    /** What the other end was last told. */
    private CameraArea        told    = CameraArea.NONE;
    private volatile boolean  closed;

    CameraPeer(InetSocketAddress at) {
        this.at = at;
    }

    void start() {
        reader.start();
        sender.start();
    }

    /** Who is there, or null while no one is. */
    synchronized Speaker speaker() {
        return speaker;
    }

    /** Where browsers find it, also when it is not there now; empty when it never was or did not say. */
    synchronized String address() {
        return address;
    }

    synchronized void ask(CameraArea area) {
        if (!area.equals(this.area)) {
            this.area = area;
            notifyAll();
        }
    }

    /** Goes on to its next frame, if that has come, and returns the one to show, or null. To be called once a tick. */
    synchronized CameraFrame advance() {
        if (!waiting.isEmpty()) {
            shown = waiting.poll();
        }
        return shown;
    }

    @Override
    public void close() {
        closed = true;
        reader.interrupt();
        sender.interrupt();
        gone();
    }

    private void run() {
        while (!closed) {
            try (var found = new Socket()) {
                found.connect(new InetSocketAddress(at.getHostString(), at.getPort()), CONNECT_MS);
                follow(found);
            } catch (IOException | RuntimeException e) {
                if (gone() && !closed) {
                    log.warn("The camera server at {} is gone ({})", at, String.valueOf(e));
                } else {
                    log.debug("No camera server at {}: {}", at, String.valueOf(e));
                }
            }
            try {
                Thread.sleep(RETRY_MS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void follow(Socket found) throws IOException {
        found.setSoTimeout(SILENCE_MS);
        found.setTcpNoDelay(true);
        var in = found.getInputStream();
        var hello = read(in, CameraAreas.HELLO_BYTES);
        if (hello.getInt() != CameraAreas.HELLO) {
            throw new IOException("it does not speak this version of the camera servers' protocol");
        }
        float worldSize = hello.getFloat();
        long run = hello.getLong();
        var machine = text(in, hello.getInt());
        var where = text(in, read(in, 4).getInt());
        synchronized (this) {
            if (closed) {
                return;
            }
            socket = found;
            speaker = new Speaker(worldSize, machine, run, where);
            address = where;
            told = CameraArea.NONE;
            notifyAll();
        }
        log.info("The camera server at {} shows what is on machine {}, run {}", at, machine, run);
        while (true) {
            int bytes = read(in, 4).getInt();
            if (bytes == 0) {
                continue;
            }
            if (bytes < CameraFrame.HEADER_BYTES) {
                throw new IOException("a frame of " + bytes + " bytes");
            }
            var message = read(in, bytes);
            if ((long) CameraFrame.entities(message) * CameraFrame.ENTITY_BYTES + CameraFrame.HEADER_BYTES != bytes) {
                throw new IOException("a frame that does not fit its " + bytes + " bytes");
            }
            var frame = CameraFrame.read(message);
            synchronized (this) {
                if (waiting.size() == WAITING) {
                    waiting.poll();
                }
                waiting.add(frame);
            }
        }
    }

    /** Sends the area when it has changed: on a thread of its own, for a machine that hangs must not hold up the viewers. */
    private void tell() {
        while (!closed) {
            Socket to;
            CameraArea say;
            synchronized (this) {
                while (socket == null || area.equals(told)) {
                    try {
                        wait();
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                to = socket;
                say = told = area;
            }
            try {
                to.getOutputStream().write(say.write().array());
            } catch (IOException e) {
                // The thread that reads finds out too, and deals with it.
                log.debug("The camera server at {} could not be asked: {}", at, String.valueOf(e));
            }
        }
    }

    /** Ends what it showed. Returns false when there was nothing. */
    private synchronized boolean gone() {
        waiting.clear();
        shown = null;
        speaker = null;
        if (socket == null) {
            return false;
        }
        try {
            socket.close();
        } catch (IOException e) {
            log.debug("Not closed cleanly", e);
        }
        socket = null;
        return true;
    }

    private static String text(InputStream in, int bytes) throws IOException {
        if (bytes > 1 << 16) {
            throw new IOException("a name of " + bytes + " bytes");
        }
        return new String(read(in, bytes).array(), StandardCharsets.UTF_8);
    }

    static ByteBuffer read(InputStream in, int bytes) throws IOException {
        if (bytes < 0 || bytes > CameraAreas.MAX_BYTES) {
            throw new IOException("a message of " + bytes + " bytes");
        }
        var message = in.readNBytes(bytes);
        if (message.length < bytes) {
            throw new EOFException("it ended");
        }
        return ByteBuffer.wrap(message).order(ByteOrder.LITTLE_ENDIAN);
    }
}
