/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What a browser would receive from the demo's server across splits and collapses, read through real
 * WebSocket clients on a dynamic port: every bubble message carries vertices for every bubble it lists,
 * and every entity frame carries every entity once. The simulation is ticked in the test thread, so the
 * run does not depend on wall-clock pacing. It runs on {@link PredatorPreyGridSimulationTest#SMALL}: the
 * demo's configuration took 46 to 49 s on CI when it had 1120 entities (it has 2,000 now). At SMALL's size an
 * entity frame is still about 28 KB and still arrives in several WebSocket fragments (measured: 18 non-final fragments
 * over 11 frames), so the reassembly in {@link Collector} is exercised; a 1120-entity frame was about 169 KB.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridWebTest {

    private static final Pattern ENTITY = Pattern.compile("\\{\"id\":\"([0-9a-f-]+)\",\"x\"");
    private static final Pattern TICK = Pattern.compile("^\\{\"tick\":(\\d+),");

    /** Collects whole text messages (a message can arrive in several fragments). */
    private static final class Collector implements WebSocket.Listener {
        final ConcurrentLinkedQueue<String> messages = new ConcurrentLinkedQueue<>();
        private final StringBuilder partial = new StringBuilder();

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                messages.add(partial.toString());
                partial.setLength(0);
            }
            ws.request(1);
            return null;
        }

        @Override
        public void onOpen(WebSocket ws) {
            ws.request(1);
        }
    }

    @Test
    void clientsSeeCompleteBubbleAndEntityMessagesAcrossSplitsAndCollapses() throws Exception {
        var server = new MultiBubbleVisualizationServer(0);
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            PredatorPreyGridDemo.wire(sim, server);
            server.start();
            int port = server.port();
            int entities = sim.probe().accountantTotal();

            var http = HttpClient.newHttpClient();
            var entityClient = new Collector();
            var bubbleClient = new Collector();
            var entitySocket = http.newWebSocketBuilder()
                                   .buildAsync(URI.create("ws://localhost:" + port + "/ws/entities"), entityClient)
                                   .get(10, TimeUnit.SECONDS);
            var bubbleSocket = http.newWebSocketBuilder()
                                   .buildAsync(URI.create("ws://localhost:" + port + "/ws/bubbles"), bubbleClient)
                                   .get(10, TimeUnit.SECONDS);

            try {
                // Tick until a collapse has happened after at least three splits. A frame is sent when it is
                // published, so frames go out while the topology changes and the wait below
                // ticks on until there are enough of them.
                // What the run holds after each tick: hunters take prey, so it falls.
                var held = new HashMap<Long, Integer>();
                for (int i = 0; i < 400 && (sim.splitsSucceeded() < 3 || sim.collapsesSucceeded() < 1); i++) {
                    sim.tick();
                    held.put(sim.currentTick(), sim.preyCount() + sim.hunterCount());
                }
                assertTrue(sim.splitsSucceeded() >= 3 && sim.collapsesSucceeded() >= 1,
                           "the run must cover 3 splits and a collapse");
                // Wait for the messages still in flight: the bubble message for the last topology
                // change, and a stream of entity frames. Polls to a deadline; no fixed wait.
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (System.nanoTime() < deadline) {
                    var seen = new ArrayList<>(bubbleClient.messages);
                    boolean lastArrived = !seen.isEmpty()
                                          && count(seen.get(seen.size() - 1), "\"entityCount\"") == sim.grid().getBubbleCount();
                    if (lastArrived && entityClient.messages.size() > 10) {
                        break;
                    }
                    if (entityClient.messages.size() <= 10) {
                        sim.tick(); // each tick publishes one frame, sent when published
                        held.put(sim.currentTick(), sim.preyCount() + sim.hunterCount());
                    }
                    Thread.sleep(20);
                }

                var bubbleMessages = new ArrayList<>(bubbleClient.messages);
                // One message on connect, then one per topology check that split or collapsed something
                // (a check can do several), so at least a split's and a collapse's.
                assertTrue(bubbleMessages.size() >= 3, "got " + bubbleMessages.size() + " bubble messages");
                for (var message : bubbleMessages) {
                    int bubbles = count(message, "\"entityCount\"");
                    assertEquals(bubbles, count(message, "\"vertices\""), "a listed bubble has no vertices");
                    assertEquals(bubbles, count(message, "\"tetType\""), "a listed bubble has no tet type");
                    assertEquals(bubbles, count(message, "\"sphere\""), "a listed bubble has no sphere");
                    assertTrue(message.startsWith("{\"worldSize\":" + sim.config().worldSize() + ","),
                               "a bubble message must carry the simulation's world size: " + message.substring(0, 60));
                    assertFalse(message.contains("-100.0"), "stub bounds mean geometry was missing: " + message.substring(0, 200));
                }
                int lastBubbleCount = count(bubbleMessages.get(bubbleMessages.size() - 1), "\"entityCount\"");
                assertEquals(sim.grid().getBubbleCount(), lastBubbleCount, "the last message lists the live bubbles");

                var entityMessages = new ArrayList<>(entityClient.messages);
                assertTrue(entityMessages.size() > 10, "expected a stream of frames, got " + entityMessages.size());
                for (var message : entityMessages) {
                    var ids = new HashSet<String>();
                    int n = 0;
                    var matcher = ENTITY.matcher(message);
                    while (matcher.find()) {
                        n++;
                        ids.add(matcher.group(1));
                    }
                    var tick = TICK.matcher(message);
                    int expected = tick.find() ? held.getOrDefault(Long.parseLong(tick.group(1)), entities) : entities;
                    assertEquals(expected, n, "an entity frame lost or repeated entities");
                    assertEquals(expected, ids.size(), "an entity frame repeated an id");
                }
            } finally {
                entitySocket.abort();
                bubbleSocket.abort();
                server.stop();
            }
        }
    }

    private static int count(String text, String pattern) {
        int count = 0;
        for (int i = text.indexOf(pattern); i >= 0; i = text.indexOf(pattern, i + pattern.length())) {
            count++;
        }
        return count;
    }
}
