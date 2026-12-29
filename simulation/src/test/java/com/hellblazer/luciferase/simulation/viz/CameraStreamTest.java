/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.viz.camera.CameraFrame;
import com.hellblazer.luciferase.simulation.viz.camera.CameraView;
import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The camera stream from the simulation to the page: {@link CameraFrame} and {@link CameraView} make the messages, and
 * {@code predator-prey-camera-stream.js}, run under GraalJS ({@link PageScript}), reads them. After every update the page
 * must have what a plain search of the world within the reach finds.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class CameraStreamTest {

    /** A reader that takes a message in hex and gives its entities as one string, for there is no host access. */
    private static final String READER = """
        (createReader) => {
            const reader = createReader();
            return (hex) => {
                const bytes = new Uint8Array(hex.length / 2);
                for (let i = 0; i < bytes.length; i++) bytes[i] = parseInt(hex.substr(2 * i, 2), 16);
                const m = reader.read(bytes.buffer);
                return m.kind === 'welcome' ? { kind: m.kind, worldSize: m.worldSize, reach: m.reach }
                    : { kind: m.kind, full: m.full, tick: m.tick, connection: m.connection, crowded: m.crowded,
                        entities: m.entities.map((e) => [e.id, e.x, e.y, e.z, e.type].join()).join(';') };
            };
        }""";

    private PageScript page;

    @BeforeEach
    void open() {
        page = new PageScript();
    }

    @AfterEach
    void close() {
        page.close();
    }

    private Value reader() {
        return page.eval(READER).execute(page.module("predator-prey-camera-stream.js").getMember("createCameraReader"));
    }

    private static String hex(ByteBuffer message) {
        var bytes = new byte[message.remaining()];
        message.duplicate().get(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static EntityRecord entity(String id, float x, float y, float z, EntityType type) {
        return new EntityRecord(id, new Point3f(x, y, z), type, 0L);
    }

    /** A camera, its view and the page's reader of it, checked against a search of the world after every update. */
    private final class Watched {
        final CameraView view = new CameraView(7);
        final Value      read = reader();
        final Point3f    at   = new Point3f();
        long    bytes;
        int     fulls;
        int     most;
        Value   last;

        void update(long tick, Collection<EntityRecord> world) {
            var message = view.update(CameraFrame.of(tick, world), at);
            bytes = message.remaining();
            last = read.execute(hex(message));
            assertEquals("update", last.getMember("kind").asString());
            assertEquals(tick, last.getMember("tick").asLong());
            assertEquals(7, last.getMember("connection").asInt());
            fulls += last.getMember("full").asBoolean() ? 1 : 0;

            var expected = new ArrayList<EntityRecord>();
            for (var record : world) {
                if (distance(record) <= CameraView.REACH * CameraView.REACH) {
                    expected.add(record);
                }
            }
            assertEquals(expected.size() > CameraView.MOST, last.getMember("crowded").asBoolean(), "crowded at tick " + tick);
            if (expected.size() > CameraView.MOST) {
                expected.sort(Comparator.comparing(this::distance));
                expected.subList(CameraView.MOST, expected.size()).clear();
            }
            most = Math.max(most, expected.size());
            var found = entities();
            for (var record : expected) {
                var entity = found.remove(Integer.toUnsignedLong(CameraFrame.number(record.id())));
                assertNotNull(entity, "tick " + tick + ": the page lacks " + record);
                assertEquals(record.content() instanceof EntityType type ? type.name() : "DEFAULT", entity[4]);
                // Positions are sent to the nearest 1/64
                assertEquals(record.position().x, Double.parseDouble(entity[1]), 0.0079, record.id());
                assertEquals(record.position().y, Double.parseDouble(entity[2]), 0.0079, record.id());
                assertEquals(record.position().z, Double.parseDouble(entity[3]), 0.0079, record.id());
            }
            assertTrue(found.isEmpty(), () -> "tick " + tick + ": the page has " + found.keySet() + " besides");
        }

        Map<Long, String[]> entities() {
            var found = new HashMap<Long, String[]>();
            var text = last.getMember("entities").asString();
            for (var one : text.isEmpty() ? new String[0] : text.split(";")) {
                var parts = one.split(",");
                assertNull(found.put(Long.parseLong(parts[0]), parts), "twice: " + one);
            }
            return found;
        }

        private float distance(EntityRecord record) {
            float dx = record.position().x - at.x, dy = record.position().y - at.y, dz = record.position().z - at.z;
            return dx * dx + dy * dy + dz * dz;
        }
    }

    private static List<EntityRecord> records(PredatorPreyGridSimulation simulation) {
        var records = new ArrayList<EntityRecord>();
        simulation.grid().getAllBubbles().forEach(bubble -> records.addAll(bubble.getAllEntityRecords()));
        return records;
    }

    /** The demo's animals, with one camera that stands, one that follows an animal, and one that jumps and skips ticks. */
    @Test
    void thePageHasWhatASearchOfTheRunningDemoFinds() {
        var config = PredatorPreyGridSimulation.Config.defaults();
        float middle = config.worldSize() / 2;
        var standing = new Watched();
        standing.at.set(middle, middle, middle);
        var following = new Watched();
        var jumping = new Watched();
        var random = new Random(42);
        try (var simulation = new PredatorPreyGridSimulation(config)) {
            String followed = null;
            for (int i = 0; i < 100; i++) {
                simulation.tick();
                long tick = simulation.currentTick();
                var world = records(simulation);
                standing.update(tick, world);

                var name = followed;
                var animal = world.stream().filter(r -> r.id().equals(name)).findFirst().orElse(world.get(0));
                followed = animal.id();
                following.at.set(animal.position());
                following.at.y += 40;
                following.update(tick, world);

                if (random.nextInt(3) == 0) {
                    if (random.nextInt(5) == 0) {
                        jumping.at.set(random.nextFloat() * 2 * middle, random.nextFloat() * 2 * middle, random.nextFloat() * 2 * middle);
                    }
                    jumping.update(tick, world);
                }
            }
        }
        assertTrue(following.most > 10, "the camera that follows an animal saw " + following.most + " at most");
        // Entities swim a few units a tick at the most, so nearly all messages hold changes only
        assertTrue(following.fulls <= 3, following.fulls + " full lists");
    }

    /** Random swimmers in a small world, born and gone, slow and fast, more than a camera gets: every part of the format. */
    @Test
    void thePageHasWhatASearchFindsAmongCrowdsBirthsDeathsAndLeaps() {
        var random = new Random(7);
        var world = new HashMap<String, EntityRecord>();
        var camera = new Watched();
        camera.at.set(-150, 100, 300);
        int next = 0, crowded = 0, notCrowded = 0;
        long tick = 0;
        for (int i = 0; i < 60; i++) {
            // The number of entities goes from none to about 1,700 and back
            int wanted = (int) (1700 * Math.sin(Math.PI * i / 59));
            var ids = new ArrayList<>(world.keySet());
            ids.sort(null);
            for (int k = ids.size(); k > wanted; k--) {
                world.remove(ids.remove(random.nextInt(ids.size())));
            }
            for (var id : ids) {
                if (random.nextInt(50) == 0) {
                    world.remove(id);
                    continue;
                }
                var p = new Point3f(world.get(id).position());
                float step = random.nextInt(20) == 0 ? 300 : 3;     // now and then further than three bytes say
                p.add(new Point3f((random.nextFloat() - 0.5f) * step, (random.nextFloat() - 0.5f) * step, (random.nextFloat() - 0.5f) * step));
                world.put(id, entity(id, p.x, p.y, p.z, (EntityType) world.get(id).content()));
            }
            while (world.size() < wanted) {
                var id = "e" + next++;
                var type = next % 7 == 0 ? null : next % 5 == 0 ? EntityType.PREDATOR : EntityType.PREY;
                world.put(id, entity(id, camera.at.x + (random.nextFloat() - 0.5f) * 320, camera.at.y + (random.nextFloat() - 0.5f) * 320,
                                     camera.at.z + (random.nextFloat() - 0.5f) * 320, type));
            }
            camera.at.x += 4;
            tick += 1 + random.nextInt(3);
            camera.update(tick, world.values());
            if (camera.last.getMember("crowded").asBoolean()) {
                crowded++;
            } else {
                notCrowded++;
            }
        }
        assertTrue(crowded > 0 && notCrowded > 0, crowded + " crowded updates, " + notCrowded + " others");
    }

    @Test
    void whatSwimsEvenlyTakesThreeBytesAndABitPerUpdate() {
        var camera = new Watched();
        for (int tick = 1; tick <= 6; tick++) {
            var world = new ArrayList<EntityRecord>();
            for (int k = 0; k < 100; k++) {
                world.add(entity("e" + k, k + 5f * tick, -k, 3f, EntityType.PREY));
            }
            camera.update(tick, world);
            // New: 11 bytes each. Then the first movement, too far for three bytes; from the third on it goes as it went.
            assertEquals(28 + (tick == 1 ? 1100 : 13 + 100 * (tick == 2 ? 7 : 3)), camera.bytes, "tick " + tick);
        }
        assertEquals(1, camera.fulls);
    }

    @Test
    void aJumpToAnotherPlaceSendsAFullListOfIt() {
        var camera = new Watched();
        var world = List.of(entity("a", 0, 0, 0, EntityType.PREY), entity("b", 1000, 0, 0, EntityType.PREDATOR));
        camera.update(1, world);
        camera.at.set(1000, 0, 0);
        camera.update(2, world);
        assertEquals(2, camera.fulls);
        assertEquals(28 + 11, camera.bytes);
        camera.at.set(500, 0, 0);
        camera.update(3, world);
        assertEquals(28, camera.bytes, "nothing is in reach");
    }

    @Test
    void theEdgeOfTheReachIsInIt() {
        var camera = new Watched();
        camera.update(1, List.of(entity("in", 200, 0, 0, EntityType.PREY), entity("out", 0, 200.001f, 0, EntityType.PREY)));
        assertEquals(1, camera.entities().size());
    }

    /** Two entities whose ids hash to the same number: the page shows one of them, and the same one while both are near. */
    @Test
    void ofTwoWithOneNumberThePageHasOne() {
        var byNumber = new HashMap<Integer, String>();
        String first = null, second = null;
        for (int i = 0; second == null; i++) {
            var id = "id-" + i;
            var other = byNumber.put(CameraFrame.number(id), id);
            if (other != null) {
                first = other;
                second = id;
            }
        }
        var low = first.compareTo(second) < 0 ? first : second;
        var high = low.equals(first) ? second : first;

        var read = reader();
        var view = new CameraView(1);
        var origin = new Point3f();
        for (int tick = 1; tick <= 4; tick++) {
            var a = entity(low, 10 + tick, 0, 0, EntityType.PREY);
            var b = entity(high, 0, 50 + tick, 0, EntityType.PREY);
            var world = tick == 4 ? List.of(b) : tick % 2 == 0 ? List.of(b, a) : List.of(a, b);
            var text = read.execute(hex(view.update(CameraFrame.of(tick, world), origin))).getMember("entities").asString();
            assertEquals(Integer.toUnsignedLong(CameraFrame.number(low)) + (tick == 4 ? ",0,54,0,PREY" : "," + (10 + tick) + ",0,0,PREY"), text);
        }
    }

    @Test
    void entitiesAtNoFinitePlaceAreLeftOutAndACameraThereIsRefused() {
        var camera = new Watched();
        var world = List.of(entity("a", 1, 2, 3, EntityType.PREY), entity("b", Float.NaN, 0, 0, EntityType.PREY),
                            entity("c", 0, Float.POSITIVE_INFINITY, 0, EntityType.PREY));
        var frame = CameraFrame.of(1, world);
        assertEquals(1, camera.read.execute(hex(camera.view.update(frame, camera.at))).getMember("entities").asString().split(";").length);
        var later = CameraFrame.of(2, world);
        assertThrows(IllegalArgumentException.class, () -> camera.view.update(later, new Point3f(0, Float.NaN, 0)));
        assertThrows(IllegalArgumentException.class, () -> camera.view.update(frame, camera.at), "the same tick again");
    }

    @Test
    void thePageRefusesWhatItCannotFollow() {
        var view = new CameraView(1);
        var origin = new Point3f();
        var world = List.of(entity("a", 1, 2, 3, EntityType.PREY));
        var first = hex(view.update(CameraFrame.of(1, world), origin));
        var second = hex(view.update(CameraFrame.of(2, world), origin));
        var missed = reader();
        assertThrows(RuntimeException.class, () -> missed.execute(second), "the message before it never came");
        var read = reader();
        read.execute(first);
        assertThrows(RuntimeException.class, () -> read.execute(second + "00"), "a byte too many");
        assertThrows(RuntimeException.class, () -> reader().execute("09000000"), "no such kind");
        assertThrows(RuntimeException.class, () -> reader().execute("0001000000000000" + "00000000"), "another version");
    }

    // ---- over the web socket ----

    /** A browser's end of the socket: whole binary messages in order, and the code it was closed with. */
    private static final class Browser implements WebSocket.Listener {
        final LinkedBlockingQueue<String> messages = new LinkedBlockingQueue<>();
        final CompletableFuture<Integer>  closed   = new CompletableFuture<>();
        private final StringBuilder partial = new StringBuilder();
        final WebSocket socket;

        Browser(HttpClient client, int port) {
            socket = client.newWebSocketBuilder().buildAsync(URI.create("ws://localhost:" + port + "/ws/camera"), this).join();
        }

        void camera(float x, float y, float z) {
            socket.sendBinary(ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putFloat(x).putFloat(y).putFloat(z).flip(), true).join();
        }

        String next() throws InterruptedException {
            var message = messages.poll(10, TimeUnit.SECONDS);
            assertNotNull(message, "no message in 10 s");
            return message;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
            partial.append(hex(data));
            if (last) {
                messages.add(partial.toString());
                partial.setLength(0);
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            closed.complete(code);
            return null;
        }
    }

    /** The first rule of a camera: it is not there for the animals. Every one ends each tick where it would without. */
    @Test
    void animalsGoTheSameWaysWithAndWithoutCameras() throws Exception {
        var config = PredatorPreyGridSimulation.Config.defaults();
        float middle = config.worldSize() / 2;
        var server = new MultiBubbleVisualizationServer(0);
        try (var watched = new PredatorPreyGridSimulation(config); var alone = new PredatorPreyGridSimulation(config);
             var client = HttpClient.newHttpClient()) {
            PredatorPreyGridDemo.wire(watched, server);
            server.start();
            var browsers = List.of(new Browser(client, server.port()), new Browser(client, server.port()));
            var read = reader();
            var welcome = read.execute(browsers.get(0).next());
            assertEquals("welcome", welcome.getMember("kind").asString());
            assertEquals(config.worldSize(), welcome.getMember("worldSize").asFloat());
            assertEquals(CameraView.REACH, welcome.getMember("reach").asFloat());
            browsers.get(0).camera(middle, middle, middle);
            browsers.get(1).camera(middle, middle / 2, middle);

            long told = -1;
            int updates = 0;
            for (int i = 0; i < 60; i++) {
                watched.tick();
                alone.tick();
                assertEquals(places(alone), places(watched), "tick " + i);
                for (String message; (message = browsers.get(0).messages.poll()) != null; updates++) {
                    told = read.execute(message).getMember("tick").asLong();
                }
            }
            // A slow machine may send fewer updates than ticks, but the last tick always comes
            for (; told < watched.currentTick(); updates++) {
                told = read.execute(browsers.get(0).next()).getMember("tick").asLong();
            }
            assertEquals(watched.currentTick(), told);
            assertTrue(updates > 1, updates + " updates");
            assertEquals(2, server.cameraStream().size());
            browsers.forEach(browser -> browser.socket.abort());
        } finally {
            server.stop();
        }
    }

    private static Map<String, Point3f> places(PredatorPreyGridSimulation simulation) {
        var places = new HashMap<String, Point3f>();
        records(simulation).forEach(record -> places.put(record.id(), record.position()));
        return places;
    }

    @Test
    void aCameraGetsNothingBeforeItSaysWhereItIsAndIsClosedWhenItMakesNoSense() throws Exception {
        var server = new MultiBubbleVisualizationServer(0);
        server.setWorldSize(512);
        server.start();
        try (var client = HttpClient.newHttpClient()) {
            var quiet = new Browser(client, server.port());
            quiet.next();
            var stream = server.cameraStream();
            stream.publish(CameraFrame.of(1, List.of()));
            quiet.camera(1, 2, 3);
            // The camera's message is on its way: publish until it is there. The first update is of a later tick than 1.
            long tick = 1;
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            String update = null;
            while (update == null && System.nanoTime() < deadline) {
                stream.publish(CameraFrame.of(++tick, List.of()));
                update = quiet.messages.poll(20, TimeUnit.MILLISECONDS);
            }
            assertNotNull(update, "no update in 10 s");
            var first = reader().execute(update);
            assertTrue(first.getMember("full").asBoolean());
            assertTrue(first.getMember("tick").asLong() > 1);

            var nan = new Browser(client, server.port());
            nan.camera(0, Float.NaN, 0);
            assertEquals(1008, nan.closed.get(10, TimeUnit.SECONDS));
            var brief = new Browser(client, server.port());
            brief.socket.sendBinary(ByteBuffer.allocate(3), true).join();
            assertEquals(1008, brief.closed.get(10, TimeUnit.SECONDS));
            var talker = new Browser(client, server.port());
            talker.socket.sendText("hello", true).join();
            assertEquals(1003, talker.closed.get(10, TimeUnit.SECONDS));
            quiet.socket.abort();
        } finally {
            server.stop();
        }
    }
}
