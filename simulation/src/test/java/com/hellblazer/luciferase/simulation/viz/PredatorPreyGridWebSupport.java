/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/** What the web tests of the bubble grid demo share: whole WebSocket messages, JSON parsing and HTTP reads. */
final class PredatorPreyGridWebSupport {

    static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private PredatorPreyGridWebSupport() {}

    /** Collects whole text messages (a message can arrive in several fragments). */
    static final class Collector implements WebSocket.Listener {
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

    /**
     * Connects to {@code /ws/entities} of the server on {@code port}, waits (to a 10 s deadline, polling) for a frame the
     * caller accepts, and disconnects. The first message of a new connection is the frame published last; the stream
     * can send an older one first, so the caller says which frame it wants.
     *
     * @return the frame's text
     */
    static String awaitFrame(int port, Predicate<JsonNode> wanted) throws Exception {
        var collector = new Collector();
        var socket = HTTP.newWebSocketBuilder()
                         .buildAsync(URI.create("ws://localhost:" + port + "/ws/entities"), collector)
                         .get(10, TimeUnit.SECONDS);
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            var seen = new java.util.HashSet<String>();
            while (System.nanoTime() < deadline) {
                for (var message : collector.messages) {
                    if (seen.add(message) && wanted.test(JSON.readTree(message))) {
                        return message;
                    }
                }
                Thread.sleep(2); // polling to a long deadline, not a fixed wait
            }
            throw new AssertionError("no wanted frame in 10 s; got " + collector.messages.size() + " messages");
        } finally {
            socket.abort();
        }
    }

    /** A GET of {@code path} on the server on {@code port}. */
    static HttpResponse<String> get(int port, String path) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build(),
                         HttpResponse.BodyHandlers.ofString());
    }
}
