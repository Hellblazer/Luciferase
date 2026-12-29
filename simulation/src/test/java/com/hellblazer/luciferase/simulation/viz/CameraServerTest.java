/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.viz.camera.CameraFeed;
import com.hellblazer.luciferase.simulation.viz.camera.CameraFrame;
import com.hellblazer.luciferase.simulation.viz.camera.CameraTickets;
import com.hellblazer.luciferase.simulation.viz.camera.CameraView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.vecmath.Point3f;
import java.io.IOException;
import java.net.URI;
import java.net.UnixDomainSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link CameraServer} at the end of a {@link CameraFeed}: the two ends that run in two processes, here in one. What the
 * messages to the browser hold is {@link CameraStreamTest}'s matter; here they must be the ones the simulation's own server sends.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class CameraServerTest {

    private static final int LATER = 1013;

    @TempDir
    Path folder;

    /** A browser with its camera at one place. The messages are kept whole. */
    private static final class Browser implements WebSocket.Listener {
        final LinkedBlockingQueue<ByteBuffer> messages = new LinkedBlockingQueue<>();
        final CompletableFuture<Integer>      closed   = new CompletableFuture<>();
        final WebSocket                       socket;
        private ByteBuffer partial = ByteBuffer.allocate(1 << 16).order(ByteOrder.LITTLE_ENDIAN);

        String                                reason;

        Browser(HttpClient client, int port) {
            this(client, port, null);
        }

        Browser(HttpClient client, int port, String ticket) {
            var builder = client.newWebSocketBuilder();
            if (ticket != null) {
                builder.subprotocols("luciferase.ticket", ticket);
            }
            socket = builder.buildAsync(URI.create("ws://localhost:" + port + "/ws/camera"), this).join();
        }

        void camera(float x, float y, float z) {
            socket.sendBinary(ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putFloat(x).putFloat(y).putFloat(z).flip(), true).join();
        }

        ByteBuffer next() throws InterruptedException {
            var message = messages.poll(10, TimeUnit.SECONDS);
            assertNotNull(message, "no message in 10 s");
            return message;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
            partial.put(data);
            if (last) {
                messages.add(partial.flip());
                partial = ByteBuffer.allocate(1 << 16).order(ByteOrder.LITTLE_ENDIAN);
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            this.reason = reason;
            closed.complete(code);
            return null;
        }
    }

    private static void await(String what, BooleanSupplier reached) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!reached.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "not in 10 s: " + what);
            Thread.sleep(5);
        }
    }

    private static String get(HttpClient client, int port, String path) {
        try {
            return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(), HttpResponse.BodyHandlers.ofString()).body();
        } catch (IOException | InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static Map<String, Point3f> places(PredatorPreyGridSimulation simulation) {
        var places = new HashMap<String, Point3f>();
        simulation.grid().getAllBubbles().forEach(b -> b.getAllEntityRecords().forEach(r -> places.put(r.id(), r.position())));
        return places;
    }

    private static List<EntityRecord> crowd(int size) {
        var crowd = new ArrayList<EntityRecord>();
        for (int i = 0; i < size; i++) {
            crowd.add(new EntityRecord("e" + i, new Point3f(i % 300, i % 7, i % 11), i % 3 == 0 ? EntityType.PREDATOR : EntityType.PREY, 0L));
        }
        return crowd;
    }

    /**
     * The demo's animals over the whole way. Each message is byte for byte what a {@link CameraView} makes of the entities
     * themselves, so nothing is lost between the processes, and the animals go where they would without cameras.
     */
    @Test
    void aBrowserGetsWhatACameraInTheSimulationsOwnProcessWould() throws Exception {
        var config = PredatorPreyGridSimulation.Config.defaults();
        float middle = config.worldSize() / 2;
        // The client is closed last: it waits for its connections to end
        try (var client = HttpClient.newHttpClient(); var feed = CameraFeed.open(folder.resolve("feed"), config.worldSize());
             var watched = new PredatorPreyGridSimulation(config); var alone = new PredatorPreyGridSimulation(config);
             var cameras = CameraServer.start(0, folder.resolve("feed"), 0)) {
            PredatorPreyGridDemo.wire(watched, new MultiBubbleVisualizationServer(0), 1, null, feed);
            await("the camera server follows", () -> get(client, cameras.port(), "/api/health").contains("\"simulation\":true"));
            assertFalse(feed.wanted(), "a frame is asked for with no one to see it");

            var browser = new Browser(client, cameras.port());
            assertEquals(config.worldSize(), browser.next().getFloat(4));
            browser.camera(middle, middle, middle);
            CameraView expected = null;
            int updates = 0;
            for (int i = 0; i < 60; i++) {
                await("the next frame is asked for", feed::wanted);
                watched.tick();
                alone.tick();
                assertEquals(places(alone), places(watched), "tick " + i);
                // The camera's message may take a few ticks to arrive. From the first update on there is one for each tick.
                var message = expected == null ? browser.messages.poll(50, TimeUnit.MILLISECONDS) : browser.next();
                if (message == null) {
                    continue;
                }
                if (expected == null) {
                    expected = new CameraView(message.getInt(8));
                }
                var frame = CameraFrame.ofBubbles(watched.currentTick(), watched.grid().getAllBubbles());
                assertEquals(expected.update(frame, new Point3f(middle, middle, middle)), message, "tick " + watched.currentTick());
                updates++;
            }
            assertTrue(updates > 30, updates + " updates");
        }
    }

    /** A simulation that ends takes its viewers' connections with it, and the next one, whose ticks start anew, is shown to those that come back. */
    @Test
    void browsersAreToldWhenTheSimulationEndsAndSeeTheNextOne() throws Exception {
        var path = folder.resolve("feed");
        try (var client = HttpClient.newHttpClient(); var cameras = CameraServer.start(0, path, 0)) {
            assertEquals(LATER, new Browser(client, cameras.port()).closed.get(10, TimeUnit.SECONDS), "before there is a simulation");
            for (int world = 1; world <= 2; world++) {
                try (var feed = CameraFeed.open(path, 100 * world)) {
                    await("the camera server follows", () -> get(client, cameras.port(), "/api/health").contains("\"simulation\":true"));
                    var browser = new Browser(client, cameras.port());
                    assertEquals(100f * world, browser.next().getFloat(4));
                    browser.camera(1, 2, 3);
                    long tick = 1000 / world;
                    ByteBuffer update = null;
                    // The camera's message is on its way: publish until it is there.
                    for (int i = 0; update == null && i < 500; i++) {
                        feed.publish(CameraFrame.of(tick++, crowd(10 * world)));
                        update = browser.messages.poll(20, TimeUnit.MILLISECONDS);
                    }
                    assertNotNull(update, "no update of world " + world);
                    assertTrue(update.remaining() > 28 + 11 * 9 * world, "all are in reach");
                    feed.close();
                    assertEquals(LATER, browser.closed.get(10, TimeUnit.SECONDS));
                    assertFalse(Files.exists(path), "the socket file is left");
                }
            }
        }
    }

    /** A camera server that asks for a frame and then reads nothing: neither the simulation nor another camera server waits. */
    @Test
    void oneThatHangsHoldsUpNoOne() throws Exception {
        var path = folder.resolve("feed");
        try (var feed = CameraFeed.open(path, 512); var hung = SocketChannel.open(UnixDomainSocketAddress.of(path));
             var good = SocketChannel.open(UnixDomainSocketAddress.of(path))) {
            hung.write(ByteBuffer.allocate(1));
            await("the hung one's request is there", feed::wanted);
            // 3.4 MB, more than a socket holds
            var frame = CameraFrame.of(1, crowd(200_000));
            feed.publish(frame);
            assertFalse(feed.wanted());

            var hello = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
            read(good, hello);
            assertEquals(512f, hello.getFloat(4));
            for (int tick = 2; tick < 5; tick++) {
                good.write(ByteBuffer.allocate(1));
                await("the good one's request is there", feed::wanted);
                feed.publish(CameraFrame.of(tick, crowd(3)));
                var got = ByteBuffer.allocate(8 + 12 + 3 * 17).order(ByteOrder.LITTLE_ENDIAN);
                read(good, got);
                assertEquals(tick, got.getLong(8));
                assertEquals(3, got.getInt(16));
            }
        }
    }

    private static void read(SocketChannel from, ByteBuffer into) throws IOException {
        while (into.hasRemaining()) {
            assertTrue(from.read(into) >= 0, "it ended");
        }
    }

    @Test
    void aFeedReplacesADeadProcessesSocketAndNothingElse() throws Exception {
        var file = Files.writeString(folder.resolve("file"), "keep me");
        assertThrows(IOException.class, () -> CameraFeed.open(file, 1));
        assertEquals("keep me", Files.readString(file));

        var path = folder.resolve("feed");
        try (var live = CameraFeed.open(path, 1)) {
            assertThrows(IOException.class, () -> CameraFeed.open(path, 1), "another listens there");
            assertTrue(Files.exists(path));
        }
        // A process that is killed leaves its file
        try (var dead = java.nio.channels.ServerSocketChannel.open(java.net.StandardProtocolFamily.UNIX)) {
            dead.bind(UnixDomainSocketAddress.of(path));
        }
        assertTrue(Files.exists(path));
        CameraFeed.open(path, 1).close();
        assertFalse(Files.exists(path));
    }

    /** The demo and the camera server send browsers to each other for the page that the other has. */
    @Test
    void eachServerSendsBrowsersToTheOthersPage() throws Exception {
        var path = folder.resolve("feed");
        try (var client = HttpClient.newHttpClient(); var cameras = CameraServer.start(0, path, 7081);
             var demo = PredatorPreyGridDemo.start(0, new PredatorPreyGridSimulation(PredatorPreyGridSimulation.Config.defaults()), 1.0,
                                                   new PredatorPreyGridDemo.Cameras(path, cameras.port()))) {
            var inside = location(client, demo.port(), "/predator-prey-camera.html?at=1,2,3");
            assertEquals("http://localhost:" + cameras.port() + "/predator-prey-camera.html?at=1,2,3", inside);
            assertTrue(client.send(HttpRequest.newBuilder(URI.create(inside)).build(), HttpResponse.BodyHandlers.ofString()).body().contains("predator-prey-camera.js"));
            assertEquals("http://localhost:7081/predator-prey-grid.html", location(client, cameras.port(), "/predator-prey-grid.html"));

            await("the camera server follows", () -> get(client, cameras.port(), "/api/health").contains("\"simulation\":true"));
            var browser = new Browser(client, cameras.port());
            browser.next();
            browser.camera(100, 100, 100);
            assertTrue(browser.next().remaining() >= 28, "an update from the running demo");
        }
        assertFalse(Files.exists(path));
    }

    private static String location(HttpClient client, int port, String path) throws Exception {
        var answer = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(), HttpResponse.BodyHandlers.discarding());
        assertEquals(302, answer.statusCode());
        return answer.headers().firstValue("Location").orElseThrow();
    }

    @Test
    void theDemosCameraPropertiesAreChecked() {
        assertEquals(PredatorPreyGridDemo.Cameras.HERE, PredatorPreyGridDemo.camerasFrom(Map.of()));
        assertEquals(new PredatorPreyGridDemo.Cameras(Path.of("/tmp/a"), 7082),
                     PredatorPreyGridDemo.camerasFrom(Map.of("predatorprey.cameraFeed", "/tmp/a", "predatorprey.cameraPort", "7082")));
        assertThrows(IllegalArgumentException.class, () -> PredatorPreyGridDemo.camerasFrom(Map.of("predatorprey.cameraPort", "7082")));
        for (var bad : List.of("x", "-1", "65536")) {
            assertThrows(IllegalArgumentException.class, () -> PredatorPreyGridDemo.camerasFrom(
                Map.of("predatorprey.cameraFeed", "/tmp/a", "predatorprey.cameraPort", bad)));
        }
    }

    /** Through real connections: who has no ticket or finds no room is told so, and a place is free again when a browser leaves. */
    @Test
    void letsInThoseWithATicketWhileThereIsRoom() throws Exception {
        var path = folder.resolve("feed");
        var key = Files.writeString(folder.resolve("key"), "a secret of thirty-two characters\n");
        var clock = new TestClock(1_000_000L);
        var door = CameraServer.doorFrom(Map.of("camera.ticketKey", key.toString(), "camera.maxViewers", "2"), clock);
        var ticket = CameraTickets.of(key, clock).issue(Duration.ofHours(1));
        try (var client = HttpClient.newHttpClient(); var feed = CameraFeed.open(path, 100);
             var cameras = CameraServer.start(0, path, 0, CameraServer.Others.NONE, door)) {
            await("the camera server follows", () -> get(client, cameras.port(), "/api/health").contains("\"simulation\":true"));
            for (var wrong : new String[] { null, "4600.nonsense" }) {
                var stranger = new Browser(client, cameras.port(), wrong);
                assertEquals(1008, stranger.closed.get(10, TimeUnit.SECONDS));
                assertEquals("ticket", stranger.reason);
                assertTrue(stranger.messages.isEmpty(), "it learns nothing of the world");
            }
            var first = new Browser(client, cameras.port(), ticket);
            assertEquals("luciferase.ticket", first.socket.getSubprotocol(), "or a browser would not accept the connection");
            assertEquals(100f, first.next().getFloat(4));
            new Browser(client, cameras.port(), ticket).next();
            var third = new Browser(client, cameras.port(), ticket);
            assertEquals(LATER, third.closed.get(10, TimeUnit.SECONDS));
            assertEquals("full", third.reason);
            first.socket.sendClose(WebSocket.NORMAL_CLOSURE, "").join();
            await("the first has left", () -> get(client, cameras.port(), "/api/health").contains("\"cameras\":1"));
            assertEquals(100f, new Browser(client, cameras.port(), ticket).next().getFloat(4));
        }
    }

    @Test
    void theDoorsPropertiesAreChecked() throws Exception {
        assertNotNull(CameraServer.doorFrom(Map.of(), new TestClock(0L)));
        var weak = Files.writeString(folder.resolve("weak"), "password");
        for (var wrong : List.of(Map.of("camera.maxViewers", "0"), Map.of("camera.maxPerAddress", "many"),
                                 Map.of("camera.trustedProxies", "proxy.example.org"), Map.of("camera.ticketKey", weak.toString()))) {
            assertThrows(IllegalArgumentException.class, () -> CameraServer.doorFrom(wrong, new TestClock(0L)), wrong::toString);
        }
        assertThrows(IOException.class, () -> CameraServer.doorFrom(Map.of("camera.ticketKey", folder.resolve("none").toString()), new TestClock(0L)));
    }

    /** What the properties of a world on several machines may be; a mistake is said at the start, not found out later. */
    @Test
    void theOthersAreNamedInFullOrNotAtAll() throws Exception {
        assertNull(CameraServer.othersFrom(Map.of()).listener());
        int port;
        try (var free = new java.net.ServerSocket(0)) {
            port = free.getLocalPort();
        }
        var others = CameraServer.othersFrom(Map.of("camera.peers", "one:7301, two:7302", "camera.areaPort", "" + port, "camera.address", "wss://one.example.org"));
        try (var listener = others.listener()) {
            assertEquals(port, listener.getLocalPort());
            assertTrue(listener.getInetAddress().isLoopbackAddress(), "not open to a network unless told so");
            assertEquals(List.of("one:7301", "two:7302"), others.at().stream().map(at -> at.getHostString() + ":" + at.getPort()).toList());
        }
        for (var wrong : List.of(Map.of("camera.peers", "one:7301"), Map.of("camera.areaPort", "7301"), Map.of("camera.peers", "one", "camera.areaPort", "7301"),
                                 Map.of("camera.peers", "one:7301", "camera.areaPort", "seven"),
                                 Map.of("camera.peers", "one:7301", "camera.areaPort", "7301", "camera.address", "https://one.example.org/x"))) {
            assertThrows(IllegalArgumentException.class, () -> CameraServer.othersFrom(wrong), wrong::toString);
        }
    }
}
