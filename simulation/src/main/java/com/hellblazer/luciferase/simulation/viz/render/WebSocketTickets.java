/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.function.LongSupplier;

/**
 * Short-lived, single-use tickets for the WebSocket upgrade (Luciferase-x1was).
 * <p>
 * A browser cannot set an Authorization header on a WebSocket. Offering the long-lived API key in
 * {@code Sec-WebSocket-Protocol} puts it in a header that proxies and request logs record. Instead the client calls
 * {@code POST /api/ws-ticket} with the key (an ordinary authenticated HTTPS request), receives a random ticket, and
 * offers {@code [luciferase.ticket, <ticket>]} on the upgrade. A ticket is valid for {@link #TTL_MS}, works for one
 * upgrade, and is useless afterwards, so what a log records on the WebSocket path expires within seconds.
 * <p>
 * At most {@link #MAX_OUTSTANDING} tickets are held; past that the oldest are dropped (an unused ticket then fails
 * at the upgrade and the client fetches another). Expiry is judged by the injected time source (the server's {@code Clock}).
 */
final class WebSocketTickets {

    /** How long a ticket stays valid after it is issued. */
    static final long TTL_MS = 30_000L;

    /** Most tickets held at once. */
    static final int MAX_OUTSTANDING = 10_000;

    private static final int TICKET_BYTES = 32;

    private final LongSupplier clockMillis;
    private final SecureRandom random = new SecureRandom();
    /** ticket -> issue time (ms on the time source); the cache's own expiry only reclaims memory. */
    private final Cache<String, Long> tickets = Caffeine.newBuilder()
                                                        .expireAfterWrite(Duration.ofMillis(TTL_MS * 4))
                                                        .maximumSize(MAX_OUTSTANDING)
                                                        .build();

    WebSocketTickets(LongSupplier clockMillis) {
        this.clockMillis = clockMillis;
    }

    /** Issue a new ticket. */
    String issue() {
        var bytes = new byte[TICKET_BYTES];
        random.nextBytes(bytes);
        var ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        tickets.put(ticket, clockMillis.getAsLong());
        return ticket;
    }

    /**
     * Spend a ticket. True exactly once per issued ticket, and only within {@link #TTL_MS} of issue.
     */
    boolean redeem(String ticket) {
        if (ticket == null || ticket.isEmpty()) {
            return false;
        }
        var issuedAt = tickets.asMap().remove(ticket);
        return issuedAt != null && clockMillis.getAsLong() - issuedAt <= TTL_MS;
    }

    /** Tickets held, expired or not (for tests and metrics). */
    long outstanding() {
        tickets.cleanUp();
        return tickets.estimatedSize();
    }
}
