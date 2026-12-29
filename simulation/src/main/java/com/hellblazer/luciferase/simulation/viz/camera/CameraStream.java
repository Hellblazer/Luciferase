/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.camera;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import io.javalin.websocket.WsConfig;
import io.javalin.websocket.WsContext;
import org.eclipse.jetty.websocket.api.WriteCallback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The cameras of the browsers that are connected, and the stream each gets: what is in its reach and nothing else
 * ({@link CameraView}). A camera is an observer. It is no entity, nothing in the simulation can sense it, and all it does
 * is read the entities once a tick is over.
 * <p>
 * <b>The conversation</b>, in binary messages, little-endian. The server opens with a welcome of 12 bytes: 0, the
 * {@link #VERSION} of the format, two bytes of 0, then the edge of the world and how far a camera sees (two floats). The browser sends where its camera is, three floats, whenever that changes. It gets nothing until it has
 * said so once, and an update ({@link CameraView}) with every published frame from then on.
 * <p>
 * <b>A slow browser</b> does not hold up the others or pile up messages: no update is made for it until the last one has
 * been handed to the network, and the next then covers everything since. What the network itself holds back (the socket's
 * buffers) is not counted.
 *
 * @author hal.hildebrand
 */
public final class CameraStream {

    public static final int VERSION = 1;

    private static final Logger   log          = LoggerFactory.getLogger(CameraStream.class);
    private static final int      WELCOME      = 0;
    private static final int      CAMERA_BYTES = 12;
    /** WebSocket close codes: a message of the wrong kind, and one that breaks the rules. */
    private static final int      UNSUPPORTED  = 1003;
    private static final int      VIOLATION    = 1008;

    private final Map<String, Viewer> viewers     = new ConcurrentHashMap<>();
    private final AtomicInteger       connections = new AtomicInteger();
    private final AtomicBoolean       queued      = new AtomicBoolean();
    private final ExecutorService     sender      = Executors.newSingleThreadExecutor(
        Thread.ofPlatform().daemon().name("camera-stream").factory());

    private volatile CameraFrame latest;
    private volatile float       worldSize;

    /** The handlers of the cameras' web socket. */
    public void configure(WsConfig ws) {
        ws.onConnect(ctx -> {
            ctx.session.setIdleTimeout(Duration.ofMinutes(5));
            ctx.session.setMaxBinaryMessageSize(CAMERA_BYTES);
            var viewer = new Viewer(ctx, connections.incrementAndGet());
            viewer.welcome();
            viewers.put(ctx.sessionId(), viewer);
            log.debug("Camera {} connected ({} now)", viewer.connection, viewers.size());
        });
        ws.onBinaryMessage(ctx -> {
            var viewer = viewers.get(ctx.sessionId());
            if (viewer != null) {
                viewer.moved(ctx.data(), ctx.offset(), ctx.length());
            }
        });
        ws.onMessage(ctx -> ctx.closeSession(UNSUPPORTED, "binary messages only"));
        ws.onClose(ctx -> viewers.remove(ctx.sessionId()));
        ws.onError(ctx -> {
            log.debug("Camera socket error for {}: {}", ctx.sessionId(), String.valueOf(ctx.error()));
            viewers.remove(ctx.sessionId());
        });
    }

    /** Sets the edge of the world, which the welcome holds. */
    public void setWorldSize(float worldSize) {
        this.worldSize = worldSize;
    }

    /** How many browsers are connected. */
    public int size() {
        return viewers.size();
    }

    /**
     * Sends every viewer what is around its camera now. Call it from the thread that moves the entities, between ticks: they
     * are read before this returns, and the messages are made and sent on another thread. With no viewer it does nothing.
     */
    public void publish(long tick, Collection<EnhancedBubble> bubbles) {
        if (viewers.isEmpty()) {
            latest = null;
            return;
        }
        var records = new ArrayList<EntityRecord>();
        for (var bubble : bubbles) {
            records.addAll(bubble.getAllEntityRecords());
        }
        latest = CameraFrame.of(tick, records);
        // One run sends the newest frame, so a second one waiting would find nothing to do.
        if (queued.compareAndSet(false, true)) {
            try {
                sender.execute(this::sendAll);
            } catch (RejectedExecutionException stopped) {
                // There is no one left to send to.
            }
        }
    }

    public void stop() {
        sender.shutdown();
    }

    private void sendAll() {
        queued.set(false);
        for (var viewer : viewers.values()) {
            viewer.send();
        }
    }

    /** One browser. Its lock covers the view and the flag, so its updates are made one at a time and in order. */
    private final class Viewer implements WriteCallback {
        private final WsContext  ctx;
        private final int        connection;
        private final CameraView view;
        private Point3f          camera;
        private boolean          sending;

        Viewer(WsContext ctx, int connection) {
            this.ctx = ctx;
            this.connection = connection;
            this.view = new CameraView(connection);
        }

        void welcome() {
            var welcome = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
            welcome.put((byte) WELCOME).put((byte) VERSION).putShort((short) 0)
                   .putFloat(worldSize).putFloat(CameraView.REACH).flip();
            write(welcome);
        }

        void moved(byte[] data, int offset, int length) {
            var at = new Point3f();
            if (length == CAMERA_BYTES) {
                var in = ByteBuffer.wrap(data, offset, length).order(ByteOrder.LITTLE_ENDIAN);
                at.set(in.getFloat(), in.getFloat(), in.getFloat());
            }
            if (length != CAMERA_BYTES || !CameraFrame.inRange(at)) {
                ctx.closeSession(VIOLATION, "a camera is three finite floats");
                return;
            }
            synchronized (this) {
                camera = at;
            }
        }

        synchronized void send() {
            var frame = latest;
            if (sending || camera == null || frame == null || frame.tick() <= view.tick()) {
                return;
            }
            write(view.update(frame, camera));
        }

        private synchronized void write(ByteBuffer message) {
            sending = true;
            try {
                ctx.session.getRemote().sendBytes(message, this);
            } catch (RuntimeException e) {
                writeFailed(e);
            }
        }

        @Override
        public void writeSuccess() {
            synchronized (this) {
                sending = false;
            }
            // A frame that came while this message was on its way
            send();
        }

        @Override
        public void writeFailed(Throwable failure) {
            // The browser may have missed a message, so it cannot read a later one. It connects again and starts anew.
            log.debug("Camera {} is gone: {}", connection, String.valueOf(failure));
            viewers.remove(ctx.sessionId());
            ctx.session.disconnect();
        }
    }
}
