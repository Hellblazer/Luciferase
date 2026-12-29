/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.viz.camera.CameraFeed;
import com.hellblazer.luciferase.simulation.viz.camera.CameraFrame;
import com.hellblazer.luciferase.simulation.viz.camera.CameraMap;
import com.hellblazer.luciferase.simulation.viz.camera.CameraView;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.proxy.ProxyExecutable;
import org.graalvm.polyglot.proxy.ProxyObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.vecmath.Point3f;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Cameras in a world on several machines: a {@link CameraServer} for each, and a feed for each that has a part of one
 * simulation, cut along the curve. The browser is the page's own code ({@code predator-prey-camera-link.js}), run under
 * GraalJS and connected to the real servers.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class CameraMachinesTest {

    private static final int CELL_EDGE = 256;
    /** So many ticks after an animal has changed machine, the old one still shows it, where it left off. */
    private static final int OVERLAP   = 1;
    /** What is drawn may be this many ticks old: it goes from process to process, and the machines' ticks are not aligned. */
    private static final int LATE      = 6;

    private static final String PAGE = """
        (createLink, createReader, open, clock) => {
            const seen = [], lost = [];
            let welcomes = 0;
            const link = createLink({
                home: 'm0', createReader, clock,
                open: (address, { onMessage, onClose }) => {
                    const connection = open(address, (hex) => {
                        const bytes = new Uint8Array(hex.length / 2);
                        for (let i = 0; i < bytes.length; i++) bytes[i] = parseInt(hex.substr(2 * i, 2), 16);
                        onMessage(bytes.buffer);
                    }, onClose);
                    return { close: () => connection.close(), send: (b) => connection.send(...new Float32Array(b)) };
                },
                onWelcome: () => { welcomes++; },
                onUpdate: (m) => {
                    seen.push(link.address() + ' ' + m.tick + ' ' + m.entities.map((e) => [e.id, e.x, e.y, e.z].join()).join(';'));
                },
                onLost: () => { lost.push(clock()); }
            });
            return { start: () => link.start(clock()), check: () => link.check(clock()), address: () => link.address(),
                     tell: (x, y, z) => link.tell(new Float32Array([x, y, z]).buffer), next: () => seen.shift() ?? '',
                     lost: () => lost.length, welcomes: () => welcomes };
        }""";

    @TempDir
    Path folder;

    /** What a browser draws: a server's address, the tick on the page's own count, and where each entity is, by its number. */
    private record Drawn(String address, double tick, Map<Integer, Point3f> places) {}

    /** A browser. Everything runs on the test's thread, when {@link #next} is called. */
    private final class Browser implements AutoCloseable {
        private final LinkedBlockingQueue<Runnable> events  = new LinkedBlockingQueue<>();
        private final List<WebSocket>               sockets = new ArrayList<>();
        private final HttpClient                    client  = HttpClient.newHttpClient();
        private final PageScript                    script  = new PageScript();
        private final Value                         page;

        Browser(Machines machines) {
            ProxyExecutable open = args -> connect(machines.urls.get(args[0].asString()), args[1], args[2]);
            ProxyExecutable clock = args -> System.nanoTime() / 1e6;
            page = script.eval(PAGE).execute(script.module("predator-prey-camera-link.js").getMember("createCameraLink"),
                                             script.module("predator-prey-camera-stream.js").getMember("createCameraReader"), open, clock);
            page.invokeMember("start");
        }

        private Object connect(URI uri, Value onMessage, Value onClose) {
            var socket = client.newWebSocketBuilder().buildAsync(uri, new WebSocket.Listener() {
                private ByteBuffer partial = ByteBuffer.allocate(1 << 16);

                @Override
                public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
                    partial.put(data);
                    if (last) {
                        var hex = HexFormat.of().formatHex(partial.array(), 0, partial.position());
                        partial.clear();
                        events.add(() -> onMessage.executeVoid(hex));
                    }
                    ws.request(1);
                    return null;
                }

                @Override
                public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
                    events.add(onClose::executeVoid);
                    return null;
                }

                @Override
                public void onError(WebSocket ws, Throwable error) {
                    events.add(onClose::executeVoid);
                }
            }).exceptionally(refused -> {
                events.add(onClose::executeVoid);
                return null;
            });
            return ProxyObject.fromMap(Map.of("close", (ProxyExecutable) args -> {
                socket.thenAccept(ws -> {
                    if (ws != null) {
                        ws.abort();
                    }
                });
                return null;
            }, "send", (ProxyExecutable) args -> {
                var at = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
                for (var v : args) {
                    at.putFloat(v.asFloat());
                }
                socket.thenAccept(ws -> ws.sendBinary(at.flip(), true));
                return null;
            }));
        }

        void camera(Point3f at) {
            page.invokeMember("tell", at.x, at.y, at.z);
        }

        String address() {
            return page.invokeMember("address").asString();
        }

        /** The next update that the page draws, or null when none has come after {@code ms}. */
        Drawn next(long ms) throws InterruptedException {
            var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
            while (true) {
                var said = page.invokeMember("next").asString();
                if (!said.isEmpty()) {
                    var parts = said.split(" ", 3);
                    var places = new HashMap<Integer, Point3f>();
                    for (var entity : parts[2].isEmpty() ? new String[0] : parts[2].split(";")) {
                        var v = entity.split(",");
                        assertNull(places.put((int) Long.parseLong(v[0]), new Point3f(Float.parseFloat(v[1]), Float.parseFloat(v[2]), Float.parseFloat(v[3]))), "twice: " + entity);
                    }
                    return new Drawn(parts[0], Double.parseDouble(parts[1]), places);
                }
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    return null;
                }
                var event = events.poll(Math.min(left, 10_000_000), TimeUnit.NANOSECONDS);
                if (event != null) {
                    event.run();
                }
                page.invokeMember("check");
            }
        }

        @Override
        public void close() {
            client.shutdownNow();
            script.close();
        }
    }

    /** The simulation in parts, one for each machine, and the camera servers. */
    private final class Machines implements AutoCloseable {
        final PredatorPreyGridSimulation      simulation = new PredatorPreyGridSimulation(PredatorPreyGridSimulation.Config.defaults());
        final List<CameraFeed>                feeds      = new ArrayList<>();
        final List<CameraServer>              servers    = new ArrayList<>();
        final Map<String, URI>                urls       = new HashMap<>();
        final List<CameraMap.Region>          regions    = new ArrayList<>();
        /** The newest first: where each entity was, by number. */
        final ArrayDeque<Map<Integer, Point3f>> past     = new ArrayDeque<>();
        private final Map<TetreeKey<?>, Integer> hosts   = new HashMap<>();
        private final Map<String, Integer>    host       = new HashMap<>();
        /** What has changed machine: the old one goes on showing it until the tick. */
        private record Left(EntityRecord as, int machine, long until) {}
        private final List<Left>              left       = new ArrayList<>();
        private final byte                    level;
        long handovers;

        @SuppressWarnings({ "unchecked", "rawtypes" })
        Machines(int count) throws IOException {
            byte l = 0;
            while (Constants.lengthAtLevel(l) != CELL_EDGE) {
                l++;
            }
            level = l;
            int edge = (int) simulation.config().worldSize();
            var cells = new ArrayList<Tet>();
            for (int x = 0; x < edge; x += CELL_EDGE) {
                for (int y = 0; y < edge; y += CELL_EDGE) {
                    for (int z = 0; z < edge; z += CELL_EDGE) {
                        for (byte type = 0; type < 6; type++) {
                            cells.add(new Tet(x, y, z, level, type));
                        }
                    }
                }
            }
            cells.sort(Comparator.comparing(tet -> (Comparable) tet.tmIndex()));
            for (int i = 0; i < cells.size(); i++) {
                int machine = i * count / cells.size();
                hosts.put(cells.get(i).tmIndex(), machine);
                regions.add(new CameraMap.Region(cells.get(i), "m" + machine));
            }
            var listeners = new ArrayList<ServerSocket>();
            var at = new ArrayList<InetSocketAddress>();
            for (int m = 0; m < count; m++) {
                listeners.add(new ServerSocket(0, 50, InetAddress.getLoopbackAddress()));
                at.add(new InetSocketAddress(InetAddress.getLoopbackAddress(), listeners.get(m).getLocalPort()));
            }
            for (int m = 0; m < count; m++) {
                feeds.add(CameraFeed.open(folder.resolve("feed" + m), edge, "m" + m, 1));
                servers.add(CameraServer.start(0, folder.resolve("feed" + m), 0, new CameraServer.Others(listeners.get(m), "m" + m, at)));
                urls.put("m" + m, URI.create("ws://localhost:" + servers.get(m).port() + "/ws/camera"));
            }
            map(new long[count]);
        }

        /** Tells all which runs are over: those before {@code runs}. */
        void map(long[] runs) {
            var machines = new ArrayList<CameraMap.Machine>();
            for (int m = 0; m < runs.length; m++) {
                machines.add(new CameraMap.Machine("m" + m, runs[m]));
            }
            feeds.forEach(feed -> feed.map(new CameraMap(machines, regions)));
        }

        int hostOf(Point3f p) {
            return hosts.get(Tet.locatePointS0Tree(p.x, p.y, p.z, level).tmIndex());
        }

        List<EntityRecord> records() {
            var records = new ArrayList<EntityRecord>();
            simulation.grid().getAllBubbles().forEach(b -> records.addAll(b.getAllEntityRecords()));
            return records;
        }

        /** A tick of the world, after which each machine shows its part. */
        void tick() {
            var before = new HashMap<String, EntityRecord>();
            records().forEach(r -> before.put(r.id(), r));
            simulation.tick();
            show(before);
        }

        void show(Map<String, EntityRecord> before) {
            long tick = simulation.currentTick();
            var parts = new ArrayList<List<EntityRecord>>();
            feeds.forEach(f -> parts.add(new ArrayList<>()));
            var now = new HashMap<Integer, Point3f>();
            for (var record : records()) {
                now.put(CameraFrame.number(record.id()), new Point3f(record.position()));
                int there = hostOf(record.position());
                var was = host.put(record.id(), there);
                if (was != null && was != there) {
                    handovers++;
                    left.removeIf(l -> l.as().id().equals(record.id()));
                    left.add(new Left(before.get(record.id()), was, tick + OVERLAP));
                }
                parts.get(there).add(record);
            }
            left.removeIf(l -> l.until() <= tick);
            left.forEach(l -> parts.get(l.machine()).add(l.as()));
            past.addFirst(now);
            if (past.size() > LATE) {
                past.removeLast();
            }
            for (int m = 0; m < feeds.size(); m++) {
                // Each machine counts its own ticks
                feeds.get(m).publish(CameraFrame.of(tick + 1000L * m, parts.get(m)));
            }
        }

        void awaitAll() throws InterruptedException {
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            for (var server : servers) {
                while (server.others() < servers.size() - 1) {
                    assertTrue(System.nanoTime() < deadline, "the camera servers have not found each other");
                    Thread.sleep(5);
                }
            }
        }

        @Override
        public void close() {
            servers.forEach(CameraServer::close);
            feeds.forEach(CameraFeed::close);
            simulation.close();
        }
    }

    private static boolean near(Point3f a, Point3f b) {
        return Math.abs(a.x - b.x) < 0.02 && Math.abs(a.y - b.y) < 0.02 && Math.abs(a.z - b.z) < 0.02;
    }

    /**
     * Through the whole world with a camera. Whatever server the page is connected to, it draws every animal around it once,
     * none that is not there, and each where it was a moment ago: not where the machine that it left still has it.
     */
    @Test
    void aCameraSeesAllAroundItWhereverItFlies() throws Exception {
        try (var machines = new Machines(3); var browser = new Browser(machines)) {
            machines.awaitAll();
            float edge = machines.simulation.config().worldSize();
            var visited = new LinkedHashSet<String>();
            int checked = 0, updates = 0, abroad = 0;
            double last = 0;
            var wrong = new ArrayList<String>();
            int steps = 400;
            for (int i = 0; i < steps; i++) {
                float s = i / (float) steps;
                var camera = new Point3f(edge * (0.05f + 0.9f * s), edge * (0.5f + 0.4f * (float) Math.sin(9 * s)), edge * (0.5f + 0.4f * (float) Math.cos(7 * s)));
                browser.camera(camera);
                long began = System.nanoTime();
                machines.tick();
                Drawn drawn = null;
                var now = machines.past.peekFirst();
                // Until the server has this tick: its own animals, if it has any here, are then where they are now.
                do {
                    var next = browser.next(drawn != null ? 25 : i < 40 ? 200 : 5000);
                    if (next == null) {
                        break;
                    }
                    if (drawn != null || updates > 0) {
                        double step = next.tick() - last;
                        assertTrue(step > 0 && (step < 4 || i < 40), "the page's ticks went from " + last + " to " + next.tick() + " at step " + i);
                    }
                    last = next.tick();
                    updates++;
                    drawn = next;
                } while (drawn.places().entrySet().stream().noneMatch(e -> now.containsKey(e.getKey()) && near(now.get(e.getKey()), e.getValue())));
                // Ticks as the demo's, in time: a little faster
                TimeUnit.NANOSECONDS.sleep(Math.max(0, 25_000_000 - (System.nanoTime() - began)));
                if (i < 40) {
                    continue;
                }
                assertNotNull(drawn, "no update at step " + i);
                visited.add(drawn.address());
                for (var shown : drawn.places().entrySet()) {
                    if (machines.past.stream().noneMatch(p -> p.containsKey(shown.getKey()) && near(p.get(shown.getKey()), shown.getValue()))) {
                        wrong.add("step " + i + " on " + drawn.address() + ": not where it was lately, " + shown);
                    }
                }
                int on = drawn.address().charAt(1) - '0';
                for (var there : now.entrySet()) {
                    boolean inReach = machines.past.stream().allMatch(p -> p.containsKey(there.getKey()) && p.get(there.getKey()).distance(camera) < CameraView.REACH - 40);
                    if (inReach) {
                        if (!drawn.places().containsKey(there.getKey())) {
                            wrong.add("step " + i + " on " + drawn.address() + ": not drawn, " + there);
                        }
                        checked++;
                        abroad += machines.hostOf(there.getValue()) == on ? 0 : 1;
                    }
                }
            }
            System.out.println(visited + ", " + updates + " updates, " + checked + " entities checked, " + abroad + " of them on other machines, " + machines.handovers + " changed machine, wrong: " + wrong);
            // One in a thousand, for a computer that is busy with something else
            assertTrue(wrong.size() <= checked / 1000, () -> wrong.size() + " wrong, such as " + wrong.subList(0, Math.min(10, wrong.size())));
            assertEquals(Set.of("m0", "m1", "m2"), visited);
            assertTrue(abroad > 500 && machines.handovers > 50, abroad + " on other machines, " + machines.handovers + " changed machine");
        }
    }

    /**
     * An animal on two machines, each of which counts its own ticks: shown once, where the machine has it that began later,
     * and when it turns back there, on the first again, although the second still shows where it left off.
     */
    @Test
    void anAnimalOnTwoMachinesIsShownWhereItMoves() throws Exception {
        try (var machines = new Machines(2); var browser = new Browser(machines)) {
            machines.awaitAll();
            browser.camera(new Point3f(500, 500, 500));
            // Which of its two places is drawn, when both have it
            assertEquals(400, shownAt(machines, browser, true, false, true, false), "it was only on the first");
            assertEquals(600, shownAt(machines, browser, true, true, false, true), "it has gone to the second");
            assertEquals(400, shownAt(machines, browser, true, true, true, false), "it has turned back");
            assertEquals(600, shownAt(machines, browser, false, true, false, true), "it is only on the second");
        }
    }

    /** The first machine is heard to stop showing an animal two ticks before the second is heard to begin. */
    @Test
    void anAnimalDoesNotVanishOnItsWay() throws Exception {
        try (var machines = new Machines(2); var browser = new Browser(machines)) {
            machines.awaitAll();
            var at = new Point3f(500, 500, 500);
            var there = new Point3f(at);
            var random = new Random(3);
            for (int i = 0; machines.hostOf(at) != 0 || machines.hostOf(there) != 1; i++) {
                assertTrue(i < 100_000, "no border found");
                at.set(200 + 600 * random.nextFloat(), 200 + 600 * random.nextFloat(), 200 + 600 * random.nextFloat());
                there.set(at.x + 30 * random.nextFloat() - 15, at.y + 30 * random.nextFloat() - 15, at.z + 30 * random.nextFloat() - 15);
            }
            browser.camera(at);
            var here = List.of(new EntityRecord("animal", at, EntityType.PREY, 0));
            var stays = List.of(new EntityRecord("another", there, EntityType.PREY, 0));
            var arrived = List.of(stays.getFirst(), new EntityRecord("animal", new Point3f(there.x, there.y + 5, there.z), EntityType.PREY, 0));
            int steady = 0;
            for (int i = 0; steady < 10; i++) {
                assertTrue(i < 200, "the two are not both drawn");
                var drawn = byHand(machines, browser, here, stays);
                steady = drawn != null && drawn.places().size() == 2 ? steady + 1 : 0;
            }
            for (int i = 0; i < 2; i++) {
                assertEquals(2, byHand(machines, browser, List.of(), stays).places().size(), "nobody has it, tick " + i);
            }
            for (int i = 0; i < 10; i++) {
                assertEquals(2, byHand(machines, browser, List.of(), arrived).places().size(), "it has arrived, tick " + i);
            }
            for (int i = 0; i < 10; i++) {
                assertTrue(byHand(machines, browser, List.of(), stays).places().size() == 1 || i < 7, "it has been eaten, tick " + i);
            }
        }
    }

    private Drawn byHand(Machines machines, Browser browser, List<EntityRecord> onFirst, List<EntityRecord> onSecond) throws InterruptedException {
        manual++;
        machines.feeds.get(1).publish(CameraFrame.of(9000 + manual, onSecond));
        Thread.sleep(10);
        machines.feeds.get(0).publish(CameraFrame.of(manual, onFirst));
        return browser.next(manual < 20 ? 200 : 5000);
    }

    private long manual;

    /** Publishes until the same place has been drawn 10 times in a row. An animal that moves goes along y. */
    private int shownAt(Machines machines, Browser browser, boolean onFirst, boolean onSecond, boolean firstMoves, boolean secondMoves) throws InterruptedException {
        int same = 0, at = 0;
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (same < 10) {
            assertTrue(System.nanoTime() < deadline, "nothing steady, last at " + at);
            float y = 450 + manual % 100;
            if (firstMoves) {
                firstY = y;
            }
            if (secondMoves) {
                secondY = y;
            }
            var drawn = byHand(machines, browser, onFirst ? List.of(animal(400, firstY)) : List.of(), onSecond ? List.of(animal(600, secondY)) : List.of());
            if (drawn == null || drawn.places().isEmpty()) {
                continue;
            }
            assertEquals(1, drawn.places().size());
            int now = Math.round(drawn.places().values().iterator().next().x);
            same = now == at ? same + 1 : 1;
            at = now;
        }
        return at;
    }

    private float firstY = 450, secondY = 450;

    private static EntityRecord animal(float x, float y) {
        return new EntityRecord("animal", new Point3f(x, y, 500), EntityType.PREY, 0);
    }

    /** A machine with nothing near any viewer of the others says so once. That is no reason to take it for dead. */
    @Test
    void aMachineWithNothingToShowStaysConnected() throws Exception {
        try (var machines = new Machines(2); var browser = new Browser(machines)) {
            machines.awaitAll();
            browser.camera(new Point3f(500, 500, 500));
            var end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(3500);
            while (System.nanoTime() < end) {
                byHand(machines, browser, List.of(animal(500, 500)), List.of(animal(5, 5)));
                assertEquals(1, machines.servers.get(0).others());
                assertEquals(1, machines.servers.get(1).others());
            }
        }
    }

    /** What a machine says that may no longer run its entities is not shown; and when a server dies, its viewers go to another. */
    @Test
    void aMachineThatIsOutIsNoLongerShown() throws Exception {
        try (var machines = new Machines(2); var browser = new Browser(machines)) {
            machines.awaitAll();
            // A place on machine 0 with much of machine 1 around it
            var camera = new Point3f();
            long most = 0;
            for (var record : machines.records()) {
                var at = record.position();
                long abroad = machines.hostOf(at) != 0 ? 0 : machines.records().stream().filter(r -> r.position().distance(at) < 150 && machines.hostOf(r.position()) == 1).count();
                if (abroad > most) {
                    most = abroad;
                    camera.set(at);
                }
            }
            assertTrue(most > 10, most + " at most");
            browser.camera(camera);
            var before = until(machines, browser, d -> shownOf(machines, d, 1) > 10, "the other machine's are drawn");
            assertEquals("m0", before.address());

            machines.map(new long[] { 0, 2 });
            until(machines, browser, d -> shownOf(machines, d, 1) == 0 && shownOf(machines, d, 0) > 0, "those of the closed run are gone");
            machines.map(new long[] { 0, 1 });
            until(machines, browser, d -> shownOf(machines, d, 1) > 10, "they are back");

            // The machine dies: its simulation and its camera server
            machines.servers.getFirst().close();
            machines.feeds.getFirst().close();
            until(machines, browser, d -> d.address().equals("m1") && shownOf(machines, d, 1) > 10 && shownOf(machines, d, 0) == 0, "the browser is on the other server");
        }
    }

    private static long shownOf(Machines machines, Drawn drawn, int machine) {
        // Away from the border, where an entity on its way is on both
        return drawn.places().values().stream().filter(p -> {
            for (int d = 0; d < 8; d++) {
                if (machines.hostOf(new Point3f(inside(p.x + ((d & 1) == 0 ? -8 : 8)), inside(p.y + ((d & 2) == 0 ? -8 : 8)), inside(p.z + ((d & 4) == 0 ? -8 : 8)))) != machine) {
                    return false;
                }
            }
            return true;
        }).count();
    }

    private static float inside(float v) {
        return Math.max(0, Math.min(1023, v));
    }

    private static Drawn until(Machines machines, Browser browser, java.util.function.Predicate<Drawn> reached, String what) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            machines.tick();
            var drawn = browser.next(50);
            if (drawn != null && reached.test(drawn)) {
                return drawn;
            }
        }
        return fail("not in 15 s: " + what);
    }
}
