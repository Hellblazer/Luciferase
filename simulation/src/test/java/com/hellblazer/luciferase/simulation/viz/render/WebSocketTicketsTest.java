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
    void atTheCap_theEldestIsDropped_andTheNewestRedeems() {
        var first = tickets.issue();
        var second = tickets.issue();
        for (int i = 2; i < WebSocketTickets.MAX_OUTSTANDING; i++) {
            tickets.issue();
        }
        assertEquals(WebSocketTickets.MAX_OUTSTANDING, tickets.outstanding());

        var newest = tickets.issue();   // one past the cap

        assertEquals(WebSocketTickets.MAX_OUTSTANDING, tickets.outstanding());
        assertTrue(tickets.redeem(newest), "a flood of unspent tickets never turns the newest away");
        assertFalse(tickets.redeem(first), "the eldest was dropped to make room");
        assertTrue(tickets.redeem(second), "only one entry was dropped");
    }

    @Test
    void aFloodPastTheCap_keepsExactlyTheNewestMaxOutstanding() {
        var issued = new java.util.ArrayList<String>();
        int total = WebSocketTickets.MAX_OUTSTANDING + 2_000;
        for (int i = 0; i < total; i++) {
            issued.add(tickets.issue());
        }

        for (int i = 0; i < 2_000; i++) {
            assertFalse(tickets.redeem(issued.get(i)), "ticket " + i + " is among the 2000 eldest");
        }
        for (int i = 2_000; i < total; i++) {
            assertTrue(tickets.redeem(issued.get(i)), "ticket " + i + " is among the newest " + WebSocketTickets.MAX_OUTSTANDING);
        }
    }

    @Test
    void issuingDropsTheExpiredEntries() {
        for (int i = 0; i < 10; i++) {
            tickets.issue();
        }
        clock.advance(WebSocketTickets.TTL_MS + 1);

        tickets.issue();

        assertEquals(1, tickets.outstanding(), "the ten expired tickets were swept");
    }

    @Test
    void sixtyFourThreadsRedeemingOneTicket_exactlyOneWins() throws Exception {
        int threads = 64;
        for (int round = 0; round < 50; round++) {
            var ticket = tickets.issue();
            var start = new java.util.concurrent.CountDownLatch(1);
            var wins = new java.util.concurrent.atomic.AtomicInteger();
            var pool = new java.util.ArrayList<Thread>();
            for (int t = 0; t < threads; t++) {
                var thread = new Thread(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (tickets.redeem(ticket)) {
                        wins.incrementAndGet();
                    }
                });
                thread.start();
                pool.add(thread);
            }
            start.countDown();
            for (var thread : pool) {
                thread.join(60_000);
                assertFalse(thread.isAlive(), "thread did not finish");
            }
            assertEquals(1, wins.get(), "round " + round + ": a ticket redeems once however many threads try");
        }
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
