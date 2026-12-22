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
        assertFalse(PredatorPreyGridDemo.PROPERTIES.contains("predatorprey.speed"));
    }

    @Test
    void theTickPeriodIsFiftyMillisecondsOverTheSpeed() {
        assertEquals(50_000_000L, PredatorPreyGridDemo.tickPeriodNanos(1.0));
        assertEquals(16_666_667L, PredatorPreyGridDemo.tickPeriodNanos(3.0));
        assertEquals(100_000_000L, PredatorPreyGridDemo.tickPeriodNanos(0.5));
        assertEquals(3_125_000L, PredatorPreyGridDemo.tickPeriodNanos(PredatorPreyGridDemo.MAX_SPEED));
    }

    @Test
    void theFrameStrideKeepsAboutTwentyFramesASecond() {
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
        var listener = new WebSocket.Listener() {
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
        var server = new MultiBubbleVisualizationServer(0);
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            PredatorPreyGridDemo.wire(sim, server, 3);
            server.start();
            var ws = HttpClient.newHttpClient().newWebSocketBuilder()
                               .buildAsync(URI.create("ws://localhost:" + server.port() + "/ws/entities"), listener)
                               .get(10, TimeUnit.SECONDS);
            try {
                // A client is sent the latest frame when it connects or at the first send after: wait for one, so
                // the server has registered the client before the ticks below.
                awaitFrames(frames, 1);
                int before = frames.size();
                var ticks = new ArrayList<Long>();
                for (int tick = 1; tick <= 12; tick++) {
                    sim.tick();
                    if (tick % 3 == 0) {
                        // Each published frame is sent before the next is published.
                        awaitFrames(frames, before + tick / 3);
                    }
                }
                Thread.sleep(150);   // more than four stream intervals: a frame of another tick would have been sent by now
                int i = 0;
                for (var frame : frames) {
                    if (i++ < before) {
                        continue;
                    }
                    var m = TICK.matcher(frame);
                    assertTrue(m.find(), "an entity frame without a tick: " + frame.substring(0, Math.min(80, frame.length())));
                    ticks.add(Long.parseLong(m.group(1)));
                }
                assertEquals(List.of(3L, 6L, 9L, 12L), ticks, "one frame for each third tick, in order");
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

    @Test
    void aStrideBelowOneIsRefused() {
        var server = new MultiBubbleVisualizationServer(0);
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            assertThrows(IllegalArgumentException.class, () -> PredatorPreyGridDemo.wire(sim, server, 0));
        }
    }
}
