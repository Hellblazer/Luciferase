/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** The page's connections to the camera servers ({@code predator-prey-camera-link.js}), with servers that the test plays. */
class CameraLinkTest {

    /** The connections in the order they were opened, by index; what is drawn, as "server tick"; and a clock set by hand. */
    private static final String SERVERS = """
        (createLink) => {
            const opened = [], drawn = [];
            let now = 0, lost = 0, why = null;
            const link = createLink({
                home: 'a', clock: () => now, createReader: () => ({ read: (message) => {
                    if (message === 'rubbish') throw new Error('rubbish');
                    return message;
                } }),
                open: (address, handlers) => {
                    const it = { address, handlers, open: true, sent: 0 };
                    opened.push(it);
                    return { close: () => { it.open = false; }, send: () => { it.sent++; } };
                },
                onWelcome: () => {}, onLost: (reason) => { lost++; why = reason; },
                onUpdate: (m) => { drawn.push(m.from + ' ' + Math.round(m.tick)); }
            });
            const say = (i, message) => opened[i].handlers.onMessage(message);
            return {
                start: () => link.start(now), tell: () => link.tell('somewhere'),
                pass: (ms) => { now += ms; link.check(now); },
                welcome: (i) => say(i, { kind: 'welcome' }), rubbish: (i) => say(i, 'rubbish'),
                others: (i, a) => say(i, { kind: 'addresses', addresses: a.split(',') }),
                place: (i, address, over) => say(i, { kind: 'place', address, now: over }),
                update: (i, tick) => say(i, { kind: 'update', from: opened[i].address, tick, entities: [] }),
                drop: (i, reason) => { opened[i].open = false; opened[i].handlers.onClose(reason); },
                connections: () => opened.map((c) => c.address + (c.open ? '+' : '-')).join(' '),
                sent: (i) => opened[i].sent, lost: () => lost, why: () => why,
                drawn: () => drawn.splice(0).join(', ')
            };
        }""";

    private PageScript script;
    private Value      page;

    @BeforeEach
    void open() {
        script = new PageScript();
        page = script.eval(SERVERS).execute(script.module("predator-prey-camera-link.js").getMember("createCameraLink"));
        page.invokeMember("start");
        page.invokeMember("tell");
        assertEquals(0, page.invokeMember("sent", 0).asInt(), "not before the welcome");
        page.invokeMember("welcome", 0);
        assertEquals(1, page.invokeMember("sent", 0).asInt());
        page.invokeMember("others", 0, "b,c");
        page.invokeMember("update", 0, 100);
        assertEquals("a 100", drawn());
    }

    @AfterEach
    void close() {
        script.close();
    }

    private String drawn() {
        return page.invokeMember("drawn").asString();
    }

    private String connections() {
        return page.invokeMember("connections").asString();
    }

    private void pass(int ms) {
        page.invokeMember("pass", ms);
    }

    /** The other server counts its own ticks; the page's go on. */
    @Test
    void goesOverWithoutABreak() {
        page.invokeMember("place", 0, "b", false);
        assertEquals("a+ b+", connections());
        page.invokeMember("welcome", 1);
        assertEquals(1, page.invokeMember("sent", 1).asInt(), "it learns at once where the camera is");
        pass(50);
        page.invokeMember("update", 1, 7000);
        page.invokeMember("update", 0, 101);
        assertEquals("a 101", drawn(), "the first is drawn as long as the camera is not over");
        page.invokeMember("place", 0, "b", true);
        assertEquals("a+ b+", connections(), "the first stays until the other has sent enough");
        for (int tick = 7001; tick < 7005; tick++) {
            assertEquals("", drawn());
            pass(50);
            page.invokeMember("update", 1, tick);
        }
        assertEquals("a- b+", connections());
        assertEquals("b 105", drawn());
        page.invokeMember("update", 0, 106);
        assertEquals("", drawn(), "nothing more from the first");
        assertEquals(0, page.invokeMember("lost").asInt());
    }

    @Test
    void theOtherIsLeftWhenTheCameraTurnsBackOrTurnsElsewhere() {
        page.invokeMember("place", 0, "b", false);
        page.invokeMember("place", 0, null, false);
        assertEquals("a+ b-", connections());
        page.invokeMember("place", 0, "b", false);
        page.invokeMember("place", 0, "c", false);
        assertEquals("a+ b- b- c+", connections());
    }

    /** The first says only once where the camera belongs; the page tries again by itself. */
    @Test
    void theOtherIsTriedAgainWhenItFails() {
        page.invokeMember("place", 0, "b", true);
        page.invokeMember("drop", 1);
        pass(100);
        page.invokeMember("update", 0, 102);
        assertEquals("a 102", drawn(), "the first goes on");
        assertEquals("a+ b-", connections(), "not at once");
        for (int i = 0; i < 30; i++) {
            pass(100);
            page.invokeMember("update", 0, 104 + 2 * i);
        }
        assertEquals("a+ b- b+", connections());
    }

    @Test
    void aServerThatDiesIsReplaced() {
        page.invokeMember("drop", 0);
        assertEquals("a- b+", connections());
        assertEquals(1, page.invokeMember("lost").asInt());
        page.invokeMember("drop", 1);
        assertEquals("a- b- c+", connections());
        page.invokeMember("welcome", 2);
        assertEquals(1, page.invokeMember("sent", 2).asInt());
        page.invokeMember("update", 2, 5);
        assertEquals("c 100", drawn());
    }

    @Test
    void theOtherTakesOverWhenTheFirstDies() {
        page.invokeMember("place", 0, "c", false);
        page.invokeMember("drop", 0);
        page.invokeMember("update", 1, 5);
        assertEquals("a- c+", connections());
        assertEquals("c 100", drawn());
        assertEquals(0, page.invokeMember("lost").asInt());
    }

    @Test
    void aSilentOrUnreadableServerIsLeft() {
        pass(1900);
        assertEquals("a+", connections());
        pass(200);
        assertEquals("a- b+", connections());
        page.invokeMember("rubbish", 1);
        assertEquals("a- b- c+", connections());
    }

    /** One that has no room is like one that is gone, but the page can say why. Without a ticket there is no use in asking. */
    @Test
    void asksAgainWhereItWasFullAndNotWhereItsTicketIsRefused() {
        page.invokeMember("place", 0, "b", true);
        page.invokeMember("drop", 1, "full");
        assertEquals("a+ b-", connections(), "the first goes on");
        page.invokeMember("drop", 0, "address");
        assertEquals("address", page.invokeMember("why").asString());
        assertEquals("a- b- b+", connections());
        page.invokeMember("drop", 2, "ticket");
        assertEquals("ticket", page.invokeMember("why").asString());
        pass(5000);
        pass(5000);
        assertEquals("a- b- b-", connections());
    }

    @Test
    void goesOnTryingWhenAllAreGone() {
        for (int i = 0; i < 3; i++) {
            page.invokeMember("drop", i);
        }
        assertEquals("a- b- c-", connections(), "each once, then a pause");
        pass(100);
        assertEquals("a- b- c-", connections());
        pass(5000);
        assertEquals("a- b- c- a+", connections());
    }
}
