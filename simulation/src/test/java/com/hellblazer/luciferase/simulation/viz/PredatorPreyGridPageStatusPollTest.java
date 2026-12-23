/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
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
 * The status poll of the demo page (Luciferase-tdfpz): {@code createStatusPoller} of {@code predator-prey-grid-boxes.js},
 * which the page runs with the real {@code fetch}, {@code AbortController} and timers. The fakes below stand for them and
 * the test drives them by hand, so there is no real time and no sleep: a request answers or fails when the test says,
 * and the abort timer fires when the test fires it.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridPageStatusPollTest {

    private static final int TIMEOUT_MS = 5000;

    /**
     * {@code requests}: one entry per fetch (its url and the signal in its options), answered with {@code answer(i, status)}, {@code answerNotOk(i)} or
     * {@code fail(i)}. An abort rejects the requests made with that controller's signal, as a browser's fetch does.
     * {@code timers}: one entry per timer set, fired with {@code fire(i)} unless cleared. {@code throwOn(what)} makes the
     * next {@code createAbortController}, {@code setTimer} or {@code fetchFn} throw at once, as a browser can.
     */
    private static final String FAKES = """
        (() => {
            const requests = [], timers = [], controllers = [], rendered = [], warnings = [];
            let renderFails = false;
            let throwing = null;
            const maybeThrow = (what) => { if (throwing === what) { throw new Error('sync ' + what); } };
            return {
                requests, timers, controllers, rendered, warnings,
                failRender() { renderFails = true; },
                throwOn(what) { throwing = what; },
                answer(i, status) { requests[i].resolve({ ok: true, json: () => Promise.resolve(status) }); },
                answerNotOk(i) { requests[i].resolve({ ok: false, json: () => Promise.reject(new Error('not read')) }); },
                fail(i, message) { requests[i].reject(new Error(message)); },
                fire(i) { if (!timers[i].cleared) { timers[i].callback(); } },
                deps: {
                    timeoutMs: %d,
                    url: 'http://demo.test/api/status',
                    fetchFn: (url, options) => {
                        maybeThrow('fetch');
                        return new Promise((resolve, reject) => { requests.push({ url, options, signal: options.signal, resolve, reject }); });
                    },
                    render: (rows) => { if (renderFails) { throw new Error('render'); } rendered.push(rows); },
                    warn: (error) => { warnings.push(error.message); },
                    createAbortController: () => {
                        maybeThrow('controller');
                        const controller = {
                            aborted: false,
                            signal: {},
                            abort() {
                                this.aborted = true;
                                requests.filter(r => r.signal === this.signal).forEach(r => r.reject(new Error('aborted')));
                            }
                        };
                        controllers.push(controller);
                        return controller;
                    },
                    setTimer: (callback, ms) => { maybeThrow('timer'); const timer = { callback, ms, cleared: false }; timers.push(timer); return timer; },
                    clearTimer: (timer) => { timer.cleared = true; }
                }
            };
        })()
        """.formatted(TIMEOUT_MS);

    private PageScript page;
    private Value host;
    private Value poller;

    @BeforeEach
    void open() {
        page = new PageScript();
        var boxes = page.module("predator-prey-grid-boxes.js");
        host = page.eval(FAKES);
        poller = boxes.getMember("createStatusPoller").execute(host.getMember("deps"));
    }

    @AfterEach
    void close() {
        if (page != null) {   // the constructor may have failed, and that failure is the one to see
            page.close();
        }
    }

    private boolean poll() {
        return poller.getMember("poll").execute().asBoolean();
    }

    private boolean inFlight() {
        return poller.getMember("inFlight").execute().asBoolean();
    }

    private int count(String list) {
        return (int) host.getMember(list).getArraySize();
    }

    private Value json(String text) {
        return page.eval("(" + text + ")");
    }

    private boolean timerCleared(int i) {
        return host.getMember("timers").getArrayElement(i).getMember("cleared").asBoolean();
    }

    private static final String STATUS = "{\"tick\":12,\"bubbles\":[{\"ghostsHeld\":2,\"ghostsSent\":3}]}";

    @Test
    void aPollStartsOneRequestAndSetsAnAbortTimerForTheTimeout() {
        assertFalse(inFlight(), "nothing in flight before the first poll");
        assertTrue(poll());
        assertTrue(inFlight());
        assertEquals(1, count("requests"));
        assertEquals(1, count("timers"));
        assertEquals(TIMEOUT_MS, host.getMember("timers").getArrayElement(0).getMember("ms").asInt());
    }

    @Test
    void aPollWhileOneIsInFlightIsSkippedAndStartsNothing() {
        assertTrue(poll());
        for (int i = 0; i < 5; i++) {
            assertFalse(poll(), "poll " + (i + 2) + " is skipped");
        }
        assertEquals(1, count("requests"), "one request");
        assertEquals(1, count("timers"), "one timer");
        assertEquals(1, count("controllers"), "one controller");
        assertTrue(inFlight());
    }

    /** Luciferase-rfxk9: what the hunters took and what was born and starved, when the status says. */
    @Test
    void thePredationCountersAreShownWhenTheStatusCarriesThem() {
        poll();
        host.getMember("answer").execute(0, json("{\"tick\":12,\"catches\":7,\"births\":2,\"starved\":1,\"bubbles\":[]}"));
        var rows = host.getMember("rendered").getArrayElement(0);
        var expected = new String[][] { { "Caught", "7" }, { "Born", "2" }, { "Starved", "1" } };
        for (int i = 0; i < expected.length; i++) {
            var row = rows.getArrayElement(i + 1);
            assertEquals(expected[i][0], row.getArrayElement(0).asString());
            assertEquals(expected[i][1], row.getArrayElement(1).asString());
        }
    }

    @Test
    void theFlagIsReleasedWhenARequestSucceedsAndTheRowsAreShown() {
        poll();
        host.getMember("answer").execute(0, json(STATUS));
        assertFalse(inFlight());
        assertEquals(1, count("rendered"));
        var rows = host.getMember("rendered").getArrayElement(0);
        assertEquals("Tick", rows.getArrayElement(0).getArrayElement(0).asString());
        assertEquals("12", rows.getArrayElement(0).getArrayElement(1).asString());
        assertEquals("Ghosts held", rows.getArrayElement(1).getArrayElement(0).asString());
        assertEquals("2", rows.getArrayElement(1).getArrayElement(1).asString());
        assertTrue(timerCleared(0), "the abort timer is cleared");
        assertEquals(0, count("warnings"));
        assertTrue(poll(), "the next poll starts a request");
        assertEquals(2, count("requests"));
    }

    @Test
    void theFlagIsReleasedWhenARequestFailsAndTheRowsStayAsTheyWere() {
        poll();
        host.getMember("answer").execute(0, json(STATUS));
        poll();
        host.getMember("fail").execute(1, "network down");
        assertFalse(inFlight());
        assertEquals(1, count("rendered"), "a failed poll leaves the last rows");
        assertEquals(1, count("warnings"));
        assertEquals("network down", host.getMember("warnings").getArrayElement(0).asString());
        assertTrue(timerCleared(1));
        assertTrue(poll(), "polling goes on");
        assertEquals(3, count("requests"));
    }

    @Test
    void theFlagIsReleasedWhenTheAbortTimerFiresAndTheFetchIsAborted() {
        poll();
        assertFalse(host.getMember("controllers").getArrayElement(0).getMember("aborted").asBoolean(), "not aborted yet");
        host.getMember("fire").execute(0);
        assertTrue(host.getMember("controllers").getArrayElement(0).getMember("aborted").asBoolean(), "the timer aborts the fetch");
        assertFalse(inFlight(), "an aborted fetch rejects and the flag is released");
        assertEquals(1, count("warnings"));
        assertEquals("aborted", host.getMember("warnings").getArrayElement(0).asString());
        assertTrue(timerCleared(0));
        assertEquals(0, count("rendered"));
        assertTrue(poll(), "polling goes on after an abort");
        assertEquals(2, count("requests"));
        assertNotSame(host.getMember("controllers").getArrayElement(0), host.getMember("controllers").getArrayElement(1));
        assertFalse(host.getMember("controllers").getArrayElement(1).getMember("aborted").asBoolean(), "each poll has its own controller");
    }

    @Test
    void anAnswerBeforeTheTimeoutIsNotAbortedByItsTimerLater() {
        poll();
        host.getMember("answer").execute(0, json(STATUS));
        host.getMember("fire").execute(0);   // a cleared timer does not fire
        assertFalse(host.getMember("controllers").getArrayElement(0).getMember("aborted").asBoolean());
    }

    @Test
    void aResponseThatIsNotOkShowsNothingWarnsOfNothingAndReleasesTheFlag() {
        poll();
        host.getMember("answerNotOk").execute(0);
        assertFalse(inFlight());
        assertEquals(0, count("rendered"));
        assertEquals(0, count("warnings"));
        assertTrue(timerCleared(0));
        assertTrue(poll());
    }

    @Test
    void aFailureIsReportedOnceUntilAPollSucceedsAgain() {
        poll();
        host.getMember("fail").execute(0, "first");
        poll();
        host.getMember("fail").execute(1, "second");
        assertEquals(1, count("warnings"), "the second failure in a row is not reported");
        poll();
        host.getMember("answer").execute(2, json(STATUS));
        poll();
        host.getMember("fail").execute(3, "third");
        assertEquals(2, count("warnings"), "a failure after a success is reported again");
        assertEquals("third", host.getMember("warnings").getArrayElement(1).asString());
    }

    @Test
    void aNotOkResponseEndsAFailingRunAsASuccessDoes() {
        poll();
        host.getMember("fail").execute(0, "first");
        poll();
        host.getMember("answerNotOk").execute(1);
        poll();
        host.getMember("fail").execute(2, "second");
        assertEquals(2, count("warnings"), "the not-ok response answered, so the next failure is a new one");
    }

    @Test
    void aRenderThatThrowsIsAFailureAndStillReleasesTheFlag() {
        host.getMember("failRender").execute();
        poll();
        host.getMember("answer").execute(0, json(STATUS));
        assertFalse(inFlight());
        assertEquals(1, count("warnings"));
        assertEquals("render", host.getMember("warnings").getArrayElement(0).asString());
        assertTrue(timerCleared(0));
        assertTrue(poll());
    }

    @Test
    void theRequestIsTheUrlWithTheSignalOfThePollsOwnController() {
        poll();
        var request = host.getMember("requests").getArrayElement(0);
        assertEquals("http://demo.test/api/status", request.getMember("url").asString());
        var same = page.eval("(a, b) => a === b");
        var controller = host.getMember("controllers").getArrayElement(0);
        assertNotNull(request.getMember("signal"));
        assertTrue(same.execute(request.getMember("signal"), controller.getMember("signal")).asBoolean(),
                   "fetch gets the controller's signal, so an abort reaches it");
        host.getMember("answer").execute(0, json(STATUS));
        poll();
        assertTrue(same.execute(host.getMember("requests").getArrayElement(1).getMember("signal"),
                                host.getMember("controllers").getArrayElement(1).getMember("signal")).asBoolean(),
                   "and the next poll's fetch gets the next controller's");
        assertFalse(same.execute(host.getMember("requests").getArrayElement(1).getMember("signal"),
                                 controller.getMember("signal")).asBoolean());
    }

    @Test
    void whenTheControllerCannotBeMadeTheFlagIsReleasedAndNoTimerIsLeft() {
        host.getMember("throwOn").execute("controller");
        assertFalse(poll(), "no request was started");
        assertFalse(inFlight());
        assertEquals(0, count("timers"));
        assertEquals(0, count("requests"));
        assertEquals(1, count("warnings"));
        assertEquals("sync controller", host.getMember("warnings").getArrayElement(0).asString());
        host.getMember("throwOn").execute(page.eval("null"));
        assertTrue(poll(), "polling goes on");
    }

    @Test
    void whenTheTimerCannotBeSetTheFlagIsReleasedAndNoRequestIsMade() {
        host.getMember("throwOn").execute("timer");
        assertFalse(poll());
        assertFalse(inFlight());
        assertEquals(0, count("requests"));
        assertEquals(1, count("warnings"));
        host.getMember("throwOn").execute(page.eval("null"));
        assertTrue(poll());
    }

    @Test
    void whenFetchThrowsAtOnceTheFlagIsReleasedTheTimerClearedAndTheFailureReportedOnce() {
        host.getMember("throwOn").execute("fetch");
        assertFalse(poll());
        assertFalse(inFlight());
        assertEquals(1, count("timers"));
        assertTrue(timerCleared(0), "the abort timer set before the throw is cleared");
        assertEquals(1, count("warnings"));
        assertEquals("sync fetch", host.getMember("warnings").getArrayElement(0).asString());
        assertFalse(poll(), "still throwing");
        assertEquals(1, count("warnings"), "reported once while it goes on");
        assertFalse(inFlight());
        host.getMember("throwOn").execute(page.eval("null"));
        assertTrue(poll(), "polling goes on when it stops");
        assertTrue(inFlight());
    }

    @Test
    void everyPollEndsWithItsTimerClearedWhicheverWayItEnds() {
        poll();
        host.getMember("answer").execute(0, json(STATUS));
        poll();
        host.getMember("fail").execute(1, "x");
        poll();
        host.getMember("answerNotOk").execute(2);
        poll();
        host.getMember("fire").execute(3);
        assertEquals(4, count("timers"));
        for (int i = 0; i < 4; i++) {
            assertTrue(timerCleared(i), "timer " + i);
        }
    }
}
