/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.*;

/** The single-use, short-lived WebSocket tickets (Luciferase-x1was), driven by a {@link TestClock}. */
@Timeout(60)
class WebSocketTicketsTest {

    private final TestClock clock = new TestClock(10_000L);
    private final WebSocketTickets tickets = new WebSocketTickets(clock::currentTimeMillis);

    @Test
    void issuedTicketRedeemsOnce() {
        var ticket = tickets.issue();

        assertTrue(tickets.redeem(ticket));
        assertFalse(tickets.redeem(ticket), "a ticket works for one upgrade");
    }

    @Test
    void ticketsAreUnguessableAndDistinct() {
        var seen = new HashSet<String>();
        for (int i = 0; i < 1000; i++) {
            var ticket = tickets.issue();
            assertTrue(ticket.length() >= 43, "256 bits of randomness, base64url: " + ticket);
            assertTrue(seen.add(ticket), "no ticket repeats");
        }
    }

    @Test
    void validForTheWholeTtl_notAMillisecondLonger() {
        var onTime = tickets.issue();
        var late = tickets.issue();

        clock.advance(WebSocketTickets.TTL_MS);
        assertTrue(tickets.redeem(onTime));

        clock.advance(1);
        assertFalse(tickets.redeem(late));
    }

    @Test
    void expiredTicketIsSpentByTheAttempt() {
        var ticket = tickets.issue();
        clock.advance(WebSocketTickets.TTL_MS + 1);

        assertFalse(tickets.redeem(ticket));
        clock.setTime(10_000L);   // even if time went back, the attempt consumed it
        assertFalse(tickets.redeem(ticket));
    }

    @Test
    void unknownNullAndEmptyTicketsAreRefused() {
        assertFalse(tickets.redeem("nope"));
        assertFalse(tickets.redeem(null));
        assertFalse(tickets.redeem(""));
    }

    @Test
    void holdsAtMostMaxOutstanding() {
        for (int i = 0; i < WebSocketTickets.MAX_OUTSTANDING + 500; i++) {
            tickets.issue();
        }

        assertTrue(tickets.outstanding() <= WebSocketTickets.MAX_OUTSTANDING,
                   "the store is bounded: " + tickets.outstanding());
    }
}
