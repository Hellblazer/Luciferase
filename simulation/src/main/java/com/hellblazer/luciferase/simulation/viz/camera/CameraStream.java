/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.camera;

import io.javalin.websocket.WsConfig;
import io.javalin.websocket.WsContext;
import org.eclipse.jetty.websocket.api.WriteCallback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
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
 * is look at a copy of the entities made once a tick is over.
 * <p>
 * <b>The conversation</b>, in binary messages, little-endian. The server opens with a welcome of 12 bytes: 0, the
 * {@link #VERSION} of the format, two bytes of 0, then the edge of the world and how far a camera sees (two floats). The
 * browser sends where its camera is, three floats, whenever that changes. It gets nothing until it has said so once, and an
 * update ({@link CameraView}) with every published frame from then on. While there is no world to show, a connection is
 * closed with the code 1013, try again later. So is one for which {@link CameraDoor} has no room, and one that lacks the
 * ticket it asks for is closed with 1008. A browser shows its ticket as the second WebSocket protocol it offers, after
 * {@link #TICKET_PROTOCOL}.
 * <p>
 * <b>Several camera servers.</b> Two more messages may come between the updates, each when what it says has changed. One
 * says where the camera belongs ({@link Place}): {@link #PLACE}, then 0 for here, 1 for a server that the browser is to connect to as
 * well, or 2 for one it is to go over to, then that server's address. The other holds the addresses of all other servers,
 * for when this one is gone: {@link #ADDRESSES}, then how many (a byte) and they. An address is the number of its bytes
 * (2) and they, in UTF-8.
 * <p>
 * <b>A slow browser</b> does not hold up the others or pile up messages: no update is made for it until the last one has
 * been handed to the network, and the next then covers everything since. What the network itself holds back (the socket's
 * buffers) is not counted.
 *
 * @author hal.hildebrand
 */
public final class CameraStream {

    public static final int VERSION = 2;

    /** What a browser with a ticket offers first, as in {@code new WebSocket(url, [TICKET_PROTOCOL, ticket])}. */
    static final String TICKET_PROTOCOL = "luciferase.ticket";

    private static final Logger   log          = LoggerFactory.getLogger(CameraStream.class);
    private static final int      WELCOME      = 0;
    private static final int      PLACE        = 3;
    private static final int      ADDRESSES    = 4;
    private static final int      CAMERA_BYTES = 12;
    /** WebSocket close codes: a message of the wrong kind, one that breaks the rules, and nothing to show now. */
    private static final int      UNSUPPORTED  = 1003;
    private static final int      VIOLATION    = 1008;
    private static final int      LATER        = 1013;

    /**
     * The camera server that a camera belongs to.
     *
     * @param address where the browser finds it, or null for the one it is connected to
     * @param now     whether to go over to it, and not only to connect
     */
    public record Place(String address, boolean now) {
        static final Place HERE = new Place(null, false);
    }

    /** Knows the other camera servers. */
    interface Guide {
        Place place(Point3f camera);

        /** Those of all others. */
        List<String> addresses();
    }

    private final CameraDoor          door;
    private final Map<String, Viewer> viewers     = new ConcurrentHashMap<>();
    private final AtomicInteger       connections = new AtomicInteger();
    private final AtomicBoolean       queued      = new AtomicBoolean();
    private final ExecutorService     sender      = Executors.newSingleThreadExecutor(
        Thread.ofPlatform().daemon().name("camera-stream").factory());

    private volatile CameraFrame latest;
    /** 0 while there is no world. */
    private volatile float       worldSize;
    private volatile Guide       guide;
    private volatile Runnable    arrival = () -> {
    };

    /** For everyone. */
    public CameraStream() {
        this(CameraDoor.open());
    }

    public CameraStream(CameraDoor door) {
        this.door = door;
    }

    /** The handlers of the cameras' web socket. */
    public void configure(WsConfig ws) {
        ws.onConnect(ctx -> {
            ctx.session.setIdleTimeout(Duration.ofMinutes(5));
            ctx.session.setMaxBinaryMessageSize(CAMERA_BYTES);
            var refusal = door.enter(ctx.sessionId(), ticket(ctx), peer(ctx), forwarded(ctx));
            if (refusal != null) {
                log.debug("A camera is not let in: {}", refusal);
                ctx.closeSession(refusal.later ? LATER : VIOLATION, refusal.reason);
                return;
            }
            var viewer = new Viewer(ctx, connections.incrementAndGet());
            float world = worldSize;
            if (world > 0) {
                viewer.welcome(world);
                viewers.put(ctx.sessionId(), viewer);
            }
            // Asked again, for the world may have gone before the viewer was among those told
            if (worldSize == 0) {
                gone(ctx.sessionId());
                ctx.closeSession(LATER, "no world");
                return;
            }
            arrival.run();
            log.debug("Camera {} connected ({} now)", viewer.connection, viewers.size());
        });
        ws.onBinaryMessage(ctx -> {
            var viewer = viewers.get(ctx.sessionId());
            if (viewer != null) {
                viewer.moved(ctx.data(), ctx.offset(), ctx.length());
            }
        });
        ws.onMessage(ctx -> ctx.closeSession(UNSUPPORTED, "binary messages only"));
        ws.onClose(ctx -> gone(ctx.sessionId()));
        ws.onError(ctx -> {
            log.debug("Camera socket error for {}: {}", ctx.sessionId(), String.valueOf(ctx.error()));
            gone(ctx.sessionId());
        });
    }

    private static String ticket(WsContext ctx) {
        var offered = ctx.header("Sec-WebSocket-Protocol");
        var parts = offered == null ? new String[0] : offered.split(",");
        return parts.length == 2 && parts[0].strip().equals(TICKET_PROTOCOL) ? parts[1].strip() : null;
    }

    private static String peer(WsContext ctx) {
        var remote = ctx.session.getRemoteAddress();
        return remote instanceof InetSocketAddress at && at.getAddress() != null ? at.getAddress().getHostAddress() : String.valueOf(remote);
    }

    private static String forwarded(WsContext ctx) {
        // Every line, for a proxy may add its own after one that the browser made up
        var lines = ctx.session.getUpgradeRequest().getHeaders("X-Forwarded-For");
        return lines == null || lines.isEmpty() ? null : String.join(",", lines);
    }

    /** Opens the stream on a world with this edge, which the welcome holds. Until then a browser is told to come back. */
    public void setWorldSize(float worldSize) {
        this.worldSize = worldSize;
    }

    /** Has {@code arrival} run, on one of the web server's threads, whenever a browser has connected. */
    void onArrival(Runnable arrival) {
        this.arrival = arrival;
    }

    void guide(Guide guide) {
        this.guide = guide;
    }

    /** Where the cameras are. */
    List<Point3f> cameras() {
        var cameras = new ArrayList<Point3f>();
        for (var viewer : viewers.values()) {
            var at = viewer.camera;
            if (at != null) {
                cameras.add(at);
            }
        }
        return cameras;
    }

    /** The world is gone: every browser is told to come back, and so are those that connect before there is one again. */
    void close() {
        worldSize = 0;
        latest = null;
        viewers.forEach((id, viewer) -> {
            gone(id);
            viewer.ctx.closeSession(LATER, "no world");
        });
    }

    /** How many browsers are connected. */
    public int size() {
        return viewers.size();
    }

    /**
     * Sends every viewer what {@code frame} holds around its camera. The messages are made and sent on another thread.
     */
    public void publish(CameraFrame frame) {
        if (viewers.isEmpty()) {
            latest = null;
            return;
        }
        latest = frame;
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

    private void gone(String session) {
        door.leave(session);
        viewers.remove(session);
        if (viewers.isEmpty()) {
            // Whoever comes next gets a newer one.
            latest = null;
        }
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
        /** Replaced, never changed. */
        private volatile Point3f camera;
        private boolean          sending;
        private Place            place     = Place.HERE;
        private List<String>     addresses = List.of();

        Viewer(WsContext ctx, int connection) {
            this.ctx = ctx;
            this.connection = connection;
            this.view = new CameraView(connection);
        }

        void welcome(float world) {
            var welcome = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
            welcome.put((byte) WELCOME).put((byte) VERSION).putShort((short) 0)
                   .putFloat(world).putFloat(CameraView.REACH).flip();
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
            // What is written here is followed by the update as soon as it is on its way.
            var news = news();
            write(news == null ? view.update(frame, camera) : news);
        }

        /** The next message about other servers, or null if the browser knows all. */
        private ByteBuffer news() {
            var knows = guide;
            if (knows == null) {
                return null;
            }
            var others = knows.addresses();
            if (!others.equals(addresses)) {
                addresses = others;
                var texts = others.stream().limit(255).map(a -> a.getBytes(StandardCharsets.UTF_8)).toList();
                var out = ByteBuffer.allocate(2 + texts.stream().mapToInt(t -> 2 + t.length).sum()).order(ByteOrder.LITTLE_ENDIAN);
                out.put((byte) ADDRESSES).put((byte) texts.size());
                texts.forEach(t -> out.putShort((short) t.length).put(t));
                return out.flip();
            }
            var now = knows.place(camera);
            if (!now.equals(place)) {
                place = now;
                var text = now.address() == null ? new byte[0] : now.address().getBytes(StandardCharsets.UTF_8);
                return ByteBuffer.allocate(4 + text.length).order(ByteOrder.LITTLE_ENDIAN).put((byte) PLACE)
                                 .put((byte) (now.address() == null ? 0 : now.now() ? 2 : 1))
                                 .putShort((short) text.length).put(text).flip();
            }
            return null;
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
            gone(ctx.sessionId());
            ctx.session.disconnect();
        }
    }
}
