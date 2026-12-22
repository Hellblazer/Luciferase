/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The demo's playback speed (Luciferase-rfxk9): {@code predatorprey.speed} sets how often a tick runs and how many ticks
 * pass between entity frames. It is not part of the simulation's configuration, so a tick computes the same thing at
 * every speed.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridPlaybackTest {

    private static final Pattern TICK = Pattern.compile("^\\{\"tick\":(\\d+),");

    @Test
    void theSpeedDefaultsAndParses() {
        assertEquals(PredatorPreyGridDemo.DEFAULT_SPEED, PredatorPreyGridDemo.speedFrom(Map.of()));
        assertEquals(1.0, PredatorPreyGridDemo.speedFrom(Map.of("predatorprey.speed", "1")));
        assertEquals(0.5, PredatorPreyGridDemo.speedFrom(Map.of("predatorprey.speed", " 0.5 ")));
        assertEquals(PredatorPreyGridDemo.MAX_SPEED,
                     PredatorPreyGridDemo.speedFrom(Map.of("predatorprey.speed", String.valueOf(PredatorPreyGridDemo.MAX_SPEED))));
    }

    @Test
    void aBadSpeedIsRefusedWithThePropertyAndTheValueNamed() {
        for (var bad : List.of("0", "-1", "fast", "NaN", "Infinity", "", "16.5")) {
            var refused = assertThrows(IllegalArgumentException.class,
                                       () -> PredatorPreyGridDemo.speedFrom(Map.of("predatorprey.speed", bad)), bad);
            assertTrue(refused.getMessage().startsWith("predatorprey.speed='" + bad + "'"), refused.getMessage());
        }
        assertThrows(IllegalArgumentException.class,
                     () -> PredatorPreyGridDemo.start(0, PredatorPreyGridSimulationTest.SMALL, 0.0));
        assertThrows(IllegalArgumentException.class,
                     () -> PredatorPreyGridDemo.start(0, PredatorPreyGridSimulationTest.SMALL, Double.NaN));
    }

    @Test
    void theSpeedIsNotASimulationSetting() {
        // configFrom refuses unknown ppgrid.* names and ignores every other name, so the speed cannot reach the Config.
        assertEquals(PredatorPreyGridDemo.configFrom(Map.of()),
                     PredatorPreyGridDemo.configFrom(Map.of("predatorprey.speed", "7")));
    }

    @Test
    void theTickPeriodIsFiftyMillisecondsOverTheSpeed() {
        assertEquals(50_000_000L, PredatorPreyGridDemo.tickPeriodNanos(1.0));
        assertEquals(16_666_667L, PredatorPreyGridDemo.tickPeriodNanos(3.0));
        assertEquals(100_000_000L, PredatorPreyGridDemo.tickPeriodNanos(0.5));
        assertEquals(3_125_000L, PredatorPreyGridDemo.tickPeriodNanos(PredatorPreyGridDemo.MAX_SPEED));
    }

    @Test
    void theFrameStrideIsTheSpeedRoundedAndAtLeastOne() {
        assertEquals(1, PredatorPreyGridDemo.frameStride(0.25));
        assertEquals(1, PredatorPreyGridDemo.frameStride(1.0));
        assertEquals(1, PredatorPreyGridDemo.frameStride(1.4));
        assertEquals(2, PredatorPreyGridDemo.frameStride(1.5));
        assertEquals(3, PredatorPreyGridDemo.frameStride(3.0));
        assertEquals(16, PredatorPreyGridDemo.frameStride(16.0));
    }

    @Test
    void aFrameIsPublishedOnEveryStrideThTickOnly() throws Exception {
        var frames = new ConcurrentLinkedQueue<String>();
        var listener = collector(frames);
        var server = new MultiBubbleVisualizationServer(0);
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            PredatorPreyGridDemo.wire(sim, server, 3);
            server.start();
            var ws = HttpClient.newHttpClient().newWebSocketBuilder()
                               .buildAsync(URI.create("ws://localhost:" + server.port() + "/ws/entities"), listener)
                               .get(10, TimeUnit.SECONDS);
            try {
                // A client is sent the frame of tick 0 when it connects and again at the stream's first send, so
                // only frames of a later tick are counted. Waiting for one frame shows the client is registered.
                awaitFrames(frames, 1);
                for (int tick = 1; tick <= 12; tick++) {
                    sim.tick();
                    if (tick % 3 == 0) {
                        // Each published frame is sent before the next is published.
                        awaitTicks(frames, tick / 3);
                    }
                }
                assertEquals(List.of(3L, 6L, 9L, 12L), ticksAfterZero(frames), "one frame for each third tick, in order");
            } finally {
                ws.abort();
            }
        } finally {
            server.stop();
        }
    }

    private static void awaitFrames(ConcurrentLinkedQueue<String> frames, int count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (frames.size() < count && System.nanoTime() < deadline) {
            Thread.sleep(2);
        }
        assertTrue(frames.size() >= count, "waited 10 s for frame " + count + "; got " + frames.size());
    }

    /** Adds each whole text message to {@code frames} (a message can arrive in several fragments). */
    private static WebSocket.Listener collector(ConcurrentLinkedQueue<String> frames) {
        return new WebSocket.Listener() {
            private final StringBuilder partial = new StringBuilder();

            @Override
            public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                partial.append(data);
                if (last) {
                    frames.add(partial.toString());
                    partial.setLength(0);
                }
                ws.request(1);
                return null;
            }
        };
    }

    /**
     * The ticks of the frames received so far, in order, without the frames of tick 0 and with a frame that repeats the
     * one before it counted once: a client is sent the latest frame when it connects and again at the stream's first send.
     */
    private static List<Long> ticksAfterZero(ConcurrentLinkedQueue<String> frames) {
        var ticks = new ArrayList<Long>();
        for (var frame : frames) {
            var m = TICK.matcher(frame);
            assertTrue(m.find(), "an entity frame without a tick: " + frame.substring(0, Math.min(80, frame.length())));
            long tick = Long.parseLong(m.group(1));
            if (tick > 0 && (ticks.isEmpty() || ticks.get(ticks.size() - 1) != tick)) {
                ticks.add(tick);
            }
        }
        return ticks;
    }

    private static void awaitTicks(ConcurrentLinkedQueue<String> frames, int count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (ticksAfterZero(frames).size() < count && System.nanoTime() < deadline) {
            Thread.sleep(2);
        }
        var ticks = ticksAfterZero(frames);
        assertTrue(ticks.size() >= count, "waited 10 s for " + count + " frame(s) after tick 0; got " + ticks);
    }

    @Test
    void aStartedDemoSendsAFrameForEachStrideOfItsSpeed() throws Exception {
        var frames = new ConcurrentLinkedQueue<String>();
        try (var demo = PredatorPreyGridDemo.start(0, PredatorPreyGridSimulationTest.SMALL, 4.0)) {
            var ws = HttpClient.newHttpClient().newWebSocketBuilder()
                               .buildAsync(URI.create("ws://localhost:" + demo.port() + "/ws/entities"), collector(frames))
                               .get(10, TimeUnit.SECONDS);
            try {
                awaitTicks(frames, 5);
                var ticks = ticksAfterZero(frames);
                for (long tick : ticks) {
                    assertEquals(0, tick % 4, "at speed 4 a frame is of every fourth tick; ticks seen: " + ticks);
                }
                assertTrue(demo.simulation().currentTick() >= ticks.get(4));
            } finally {
                ws.abort();
            }
        }
    }

    @Test
    void theStatusCarriesThePlaybackWhenTheDemoIsStarted() throws Exception {
        try (var demo = PredatorPreyGridDemo.start(0, PredatorPreyGridSimulationTest.SMALL, 4.0)) {
            var http = HttpClient.newHttpClient();
            var request = java.net.http.HttpRequest.newBuilder(URI.create("http://localhost:" + demo.port() + "/api/status")).build();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            String body = "";
            while (System.nanoTime() < deadline) {
                body = http.send(request, java.net.http.HttpResponse.BodyHandlers.ofString()).body();
                if (body.contains("\"playback\"")) {
                    break;
                }
                Thread.sleep(5);
            }
            assertTrue(body.contains("\"playback\":{\"speed\":4.0,"), body.substring(0, Math.min(200, body.length())));
            assertTrue(body.contains("\"periodsGivenUp\":"), "the periods given up are reported");
        }
    }

    @Test
    void theStatusAsksForThePlaybackOnceATick() {
        var server = new MultiBubbleVisualizationServer(0);
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            var seen = new ArrayList<Map<String, Object>>();
            PredatorPreyGridDemo.wire(sim, server, 1, () -> {
                var playback = PredatorPreyGridDemo.playback(new TickPacer(10, 50));
                seen.add(playback);
                return playback;
            });
            sim.tick();
            assertEquals(1, seen.size(), "asked once for each tick");
            assertEquals(5.0, seen.get(0).get("speed"));
            assertFalse(seen.get(0).containsKey("reachedSpeed"), "no window has closed");
            assertEquals(false, seen.get(0).get("behind"));
            assertEquals(0L, seen.get(0).get("periodsGivenUp"));
        }
    }

    @Test
    void aSimulationWiredWithoutAPlaybackPublishesNoneInItsStatus() throws Exception {
        var server = new MultiBubbleVisualizationServer(0);
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            PredatorPreyGridDemo.wire(sim, server, 3);
            server.start();
            sim.tick();
            var body = status(server.port());
            assertTrue(body.contains("\"tick\":1,"), "the status of the tick just run: " + body.substring(0, Math.min(80, body.length())));
            assertFalse(body.contains("\"playback\""), "no playback was given to wire");
        } finally {
            server.stop();
        }
    }

    /** The ticker keeps to the speed it was started with: the status reports about 4 after a measurement window. */
    @Test
    @org.junit.jupiter.api.Tag("performance")
    void aStartedDemoReachesItsSpeed() throws Exception {
        try (var demo = PredatorPreyGridDemo.start(0, PredatorPreyGridSimulationTest.SMALL, 4.0)) {
            var reached = java.util.regex.Pattern.compile("\"reachedSpeed\":([0-9.]+)");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            java.util.regex.Matcher m = null;
            while (System.nanoTime() < deadline) {
                m = reached.matcher(status(demo.port()));
                if (m.find()) {
                    break;
                }
                Thread.sleep(20);
            }
            assertTrue(m != null && m.reset().find(), "no reachedSpeed in the status after 20 s");
            double speed = Double.parseDouble(m.group(1));
            assertTrue(speed > 3.0 && speed < 4.2, "speed 4 asked for, " + speed + " reached (1 is a ticker that ignores the speed)");
        }
    }

    private static String status(int port) throws Exception {
        var request = java.net.http.HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/status")).build();
        return HttpClient.newHttpClient().send(request, java.net.http.HttpResponse.BodyHandlers.ofString()).body();
    }

    /**
     * A frame is sent when it is published, not at the stream timer's next turn. The timer here runs once a minute, and
     * its one run at connect can carry at most the first frame, so frames 2 to 30 can only have been sent by the
     * publish; with the timer alone the wait for the second would pass its 10 second deadline. No wall-clock bound: a
     * bound of 500 ms for 30 frames failed on hellmini at 638 ms (weekly-performance run 51034510457, 2026-12-22).
     * {@link #publishedFramesArriveWellAheadOfTheStreamTimer} holds the bound on how soon.
     */
    @Test
    void aPublishedFrameIsSentWithoutWaitingForTheStreamTimer() throws Exception {
        publishThirtyFrames(60_000L);
    }

    /**
     * The send at publish is prompt, not merely within the 10 second wait: with a 200 ms stream timer, 30 frames each
     * published once the one before has arrived need 29 timer turns, 5.8 seconds, if the timer sends them, and must
     * arrive in under half of that. They took 638 ms on hellmini with the default timer.
     */
    @Test
    @org.junit.jupiter.api.Tag("performance")
    void publishedFramesArriveWellAheadOfTheStreamTimer() throws Exception {
        long millis = publishThirtyFrames(200L);
        assertTrue(millis < 2_900, "30 frames took " + millis + " ms; a 200 ms stream timer alone needs 5800");
    }

    /** Publishes 30 frames, each once the one before has arrived, and returns the milliseconds from the 2nd to the 30th. */
    private static long publishThirtyFrames(long streamIntervalMs) throws Exception {
        var frames = new ConcurrentLinkedQueue<String>();
        var server = new MultiBubbleVisualizationServer(0, streamIntervalMs);
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            PredatorPreyGridDemo.wire(sim, server, 1);
            server.start();
            var ws = HttpClient.newHttpClient().newWebSocketBuilder()
                               .buildAsync(URI.create("ws://localhost:" + server.port() + "/ws/entities"), collector(frames))
                               .get(10, TimeUnit.SECONDS);
            try {
                awaitFrames(frames, 1);
                sim.tick();
                awaitTicks(frames, 1);
                long t0 = System.nanoTime();
                for (int i = 2; i <= 30; i++) {
                    sim.tick();
                    awaitTicks(frames, i);
                }
                return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            } finally {
                ws.abort();
            }
        } finally {
            server.stop();
        }
    }

    @Test
    void aStreamIntervalBelowOneIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new MultiBubbleVisualizationServer(0, 0L));
    }

    @Test
    void aStrideBelowOneIsRefused() {
        var server = new MultiBubbleVisualizationServer(0);
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            assertThrows(IllegalArgumentException.class, () -> PredatorPreyGridDemo.wire(sim, server, 0));
        }
    }
}
