/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code render-client.js} under GraalJS (Luciferase-x1was): the ticket exchange that keeps the API key off the
 * WebSocket, the reconnect that fetches a fresh ticket, the refusal that ends the retries, and the viewport throttle.
 * {@code WebSocket}, {@code fetch}, {@code setTimeout} and {@code performance} are fakes the test drives by hand, so
 * there is no network, no real time and no sleep. The module imports nothing and touches no browser global when it
 * loads, so it loads here (see {@link PageScript}).
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class RenderClientPageTest {

    private static final String URL = "ws://host.test:7090/ws/render";

    private static final String WORLD = """
        (() => {
            const world = { requests: [], sockets: [], timers: [], statuses: [], now: 5, outcome: null, client: null };
            globalThis.console = { log() {}, warn() {}, error() {} };
            globalThis.performance = { now: () => world.now };
            globalThis.setTimeout = (callback, ms) => { const t = { callback, ms, cleared: false }; world.timers.push(t); return t; };
            globalThis.clearTimeout = (t) => { t.cleared = true; };
            globalThis.fetch = (url, options) => new Promise((resolve, reject) => {
                world.requests.push({ url, options, resolve, reject });
            });
            class FakeWebSocket {
                constructor(url, protocols) {
                    this.url = url; this.protocols = protocols; this.sent = []; this.readyState = 0;
                    world.sockets.push(this);
                }
                send(text) { this.sent.push(text); }
                close() { this.readyState = 3; }
                open() { this.readyState = 1; this.onopen(); }
                closeWith(code) { this.readyState = 3; this.onclose({ code, wasClean: false }); }
            }
            FakeWebSocket.OPEN = 1;
            globalThis.WebSocket = FakeWebSocket;
            world.answerTicket = (i, ticket) =>
                world.requests[i].resolve({ ok: true, status: 200, json: () => Promise.resolve({ ticket }) });
            world.answerStatus = (i, status) =>
                world.requests[i].resolve({ ok: false, status, json: () => Promise.reject(new Error('no body')) });
            world.start = (RenderClient, options, url) => {
                world.client = new RenderClient(url || '%s', options);
                world.client.on('statusChange', (s) => world.statuses.push(s));
                world.client.connect().then(() => { world.outcome = 'open'; },
                                            (e) => { world.outcome = 'rejected: ' + e.message; });
            };
            world.fire = (i) => { if (!world.timers[i].cleared) { world.timers[i].callback(); } };
            return world;
        })()
        """.formatted(URL);

    private PageScript page;
    private Value world;
    private Value renderClient;

    @BeforeEach
    void open() {
        page = new PageScript();
        world = page.eval(WORLD);
        renderClient = page.module("render-client.js").getMember("RenderClient");
    }

    @AfterEach
    void close() {
        if (page != null) {
            page.close();
        }
    }

    private int count(String list) {
        return (int) world.getMember(list).getArraySize();
    }

    private Value item(String list, int i) {
        return world.getMember(list).getArrayElement(i);
    }

    private void start(String options) {
        world.getMember("start").execute(renderClient, page.eval("(" + options + ")"));
    }

    private void startAt(String url, String options) {
        world.getMember("start").execute(renderClient, page.eval("(" + options + ")"), url);
    }

    private String protocols(int socket) {
        return page.eval("(w, i) => JSON.stringify(w.sockets[i].protocols)").execute(world, socket).asString();
    }

    private String lastStatus() {
        return page.eval("(w) => JSON.stringify(w.statuses[w.statuses.length - 1])").execute(world).asString();
    }

    @Test
    void withAKey_theKeyGoesToTheTicketEndpoint_andOnlyTheTicketToTheSocket() {
        start("{ apiKey: 'sekrit' }");

        assertEquals(0, count("sockets"), "no socket before the ticket arrives");
        assertEquals(1, count("requests"));
        assertEquals("http://host.test:7090/api/ws-ticket", item("requests", 0).getMember("url").asString());
        assertEquals("POST", item("requests", 0).getMember("options").getMember("method").asString());
        assertEquals("Bearer sekrit",
                     item("requests", 0).getMember("options").getMember("headers").getMember("Authorization").asString());

        world.getMember("answerTicket").execute(0, "T1");

        assertEquals(1, count("sockets"));
        assertEquals(URL, item("sockets", 0).getMember("url").asString(), "no key or ticket in the URL");
        assertEquals("[\"luciferase.ticket\",\"T1\"]", protocols(0));
        assertFalse(protocols(0).contains("sekrit"), "the key never reaches the WebSocket");
    }

    @Test
    void aWssUrlWithAPathAndAQuery_getsAnHttpsTicketUrlOnTheSameAuthority() {
        startAt("wss://render.example.org:7443/ws/render?debug=1", "{ apiKey: 'k' }");

        assertEquals(1, count("requests"));
        assertEquals("https://render.example.org:7443/api/ws-ticket", item("requests", 0).getMember("url").asString(),
                     "wss becomes https, the path and query are replaced by the endpoint");
    }

    @Test
    void aPlainWsUrl_getsAnHttpTicketUrl() {
        startAt("ws://localhost:7090/ws/render", "{ apiKey: 'k' }");

        assertEquals("http://localhost:7090/api/ws-ticket", item("requests", 0).getMember("url").asString());
    }

    @Test
    void aKeylessServer_404OnTheTicketEndpoint_connectsWithoutAProtocolAndDoesNotLoop() {
        start("{ apiKey: 'k' }");

        world.getMember("answerStatus").execute(0, 404);

        assertEquals(1, count("requests"), "one ticket request, not a loop of them");
        assertEquals(0, count("timers"), "no retry is scheduled");
        assertEquals(1, count("sockets"), "the client goes on to connect");
        assertEquals("[]", protocols(0), "with no credential");
        item("sockets", 0).getMember("open").execute();
        assertEquals("open", world.getMember("outcome").asString());
    }

    @Test
    void withoutAKey_noRequestIsMade_andNoSubProtocolIsOffered() {
        start("{}");

        assertEquals(0, count("requests"));
        assertEquals(1, count("sockets"));
        assertEquals("[]", protocols(0));
    }

    @Test
    void aRefusedKey_opensNoSocket_rejectsConnect_andDoesNotRetry() {
        start("{ apiKey: 'wrong' }");

        world.getMember("answerStatus").execute(0, 401);

        assertEquals(0, count("sockets"), "a refused key never opens a socket, so nothing reports connected");
        assertEquals(0, count("timers"), "no reconnect is scheduled");
        assertTrue(world.getMember("outcome").asString().startsWith("rejected"), world.getMember("outcome").toString());
        assertTrue(lastStatus().contains("\"authFailed\":true"), lastStatus());
        assertFalse(lastStatus().contains("\"connected\":true"));
    }

    @Test
    void aTicketRequestThatFailsForAnotherReason_isRetriedWithBackoff() {
        start("{ apiKey: 'k' }");

        world.getMember("answerStatus").execute(0, 503);

        assertEquals(1, count("timers"), "a server error is retried");
        assertEquals(1000, item("timers", 0).getMember("ms").asInt());
        assertFalse(lastStatus().contains("authFailed"), lastStatus());
    }

    @Test
    void closeCode4003_endsTheRetries() {
        start("{ apiKey: 'k' }");
        world.getMember("answerTicket").execute(0, "T1");
        item("sockets", 0).getMember("open").execute();
        assertEquals("open", world.getMember("outcome").asString());

        item("sockets", 0).getMember("closeWith").execute(4003);

        assertEquals(0, count("timers"), "a refused credential is not retried");
        assertTrue(lastStatus().contains("\"authFailed\":true"), lastStatus());
    }

    @Test
    void aDroppedConnection_reconnectsWithAFreshTicket() {
        start("{ apiKey: 'k' }");
        world.getMember("answerTicket").execute(0, "T1");
        item("sockets", 0).getMember("open").execute();

        item("sockets", 0).getMember("closeWith").execute(1006);
        assertEquals(1, count("timers"));
        world.getMember("fire").execute(0);

        assertEquals(2, count("requests"), "the reconnect asks for another ticket; a spent one would be refused");
        world.getMember("answerTicket").execute(1, "T2");
        assertEquals(2, count("sockets"));
        assertEquals("[\"luciferase.ticket\",\"T2\"]", protocols(1));
    }

    @Test
    void closingBeforeTheSocketOpens_rejectsConnect() {
        start("{}");

        item("sockets", 0).getMember("closeWith").execute(1006);

        assertTrue(world.getMember("outcome").asString().startsWith("rejected"), world.getMember("outcome").toString());
    }

    @Test
    void theFirstViewportUpdate_isSentEvenWhenThePageJustLoaded() {
        start("{ maxUpdatesPerSecond: 1 }");
        item("sockets", 0).getMember("open").execute();
        var client = world.getMember("client");
        var update = client.getMember("sendUpdateViewport");

        assertTrue(update.execute(page.eval("({ eye: { x: 1 } })")).asBoolean(),
                   "the first update goes out although performance.now() is below the interval");
        assertFalse(update.execute(page.eval("({ eye: { x: 2 } })")).asBoolean(), "the second, in the same instant, is throttled");

        world.putMember("now", 1005);
        assertTrue(update.execute(page.eval("({ eye: { x: 3 } })")).asBoolean(), "a full interval later it goes out");
        assertEquals(2, item("sockets", 0).getMember("sent").getArraySize());
    }
}
