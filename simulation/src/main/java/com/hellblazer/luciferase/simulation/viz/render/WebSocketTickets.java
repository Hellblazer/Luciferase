/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.function.LongSupplier;

/**
 * Short-lived, single-use tickets for the WebSocket upgrade (Luciferase-x1was).
 * <p>
 * A browser cannot set an Authorization header on a WebSocket. Offering the long-lived API key in
 * {@code Sec-WebSocket-Protocol} puts it in a header that proxies and request logs record. Instead the client calls
 * {@code POST /api/ws-ticket} with the key (an ordinary authenticated request), receives a random ticket, and
 * offers {@code [luciferase.ticket, <ticket>]} on the upgrade. A ticket is valid for {@link #TTL_MS}, works for one
 * upgrade, and is useless afterwards, so what a log records on the WebSocket path expires within seconds.
 * <p>
 * The store is an insertion-ordered map under one lock. Tickets are issued in time order, so the eldest entry is
 * also the one closest to expiry: {@link #issue} first drops every expired entry, then, if the store is still at
 * {@link #MAX_OUTSTANDING}, drops the eldest, so a flood of unspent tickets can never turn a newer ticket away.
 * {@link #redeem} removes the entry under the same lock, so a ticket redeems at most once however many threads try.
 * Expiry is judged by the injected time source (the server's {@code Clock}) and nothing else.
 */
final class WebSocketTickets {

    /** How long a ticket stays valid after it is issued. */
    static final long TTL_MS = 30_000L;

    /** Most tickets held at once. */
    static final int MAX_OUTSTANDING = 10_000;

    private static final int TICKET_BYTES = 32;

    private final LongSupplier clockMillis;
    private final SecureRandom random = new SecureRandom();
    /** ticket -> issue time (ms on the time source), in issue order; guarded by {@code this}. */
    private final LinkedHashMap<String, Long> tickets = new LinkedHashMap<>();

    WebSocketTickets(LongSupplier clockMillis) {
        this.clockMillis = clockMillis;
    }

    /** Issue a new ticket. */
    String issue() {
        var bytes = new byte[TICKET_BYTES];
        random.nextBytes(bytes);
        var ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        synchronized (this) {
            long now = clockMillis.getAsLong();
            dropExpired(now);
            while (tickets.size() >= MAX_OUTSTANDING) {
                var eldest = tickets.entrySet().iterator();
                eldest.next();
                eldest.remove();
            }
            tickets.put(ticket, now);
        }
        return ticket;
    }

    /**
     * Spend a ticket. True exactly once per issued ticket, and only within {@link #TTL_MS} of issue. An expired
     * ticket is spent by the attempt too.
     */
    boolean redeem(String ticket) {
        if (ticket == null || ticket.isEmpty()) {
            return false;
        }
        Long issuedAt;
        long now;
        synchronized (this) {
            issuedAt = tickets.remove(ticket);
            now = clockMillis.getAsLong();
        }
        return issuedAt != null && now - issuedAt <= TTL_MS;
    }

    /** Tickets held, expired or not (for tests and metrics). */
    synchronized long outstanding() {
        return tickets.size();
    }

    /** Entries are in issue order, so the expired ones are a prefix. Caller holds the lock. */
    private void dropExpired(long now) {
        var it = tickets.entrySet().iterator();
        while (it.hasNext() && now - it.next().getValue() > TTL_MS) {
            it.remove();
        }
    }
}
