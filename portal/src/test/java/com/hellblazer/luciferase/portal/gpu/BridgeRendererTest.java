/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.portal.gpu;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The lifecycle of a render bridge's renderer. The render thread is a queue run by hand, so what happens while an
 * initialization is under way is decided by the test and not by timing. No device and no JavaFX toolkit.
 */
class BridgeRendererTest {

    private final ArrayDeque<Runnable> renderThread = new ArrayDeque<>();
    private final List<Fake>           made         = new ArrayList<>();
    private       Error                startError;

    private final BridgeRenderer<Fake> renderer = new BridgeRenderer<>(renderThread::add, () -> {
        var fake = new Fake();
        made.add(fake);
        return fake;
    }, fake -> {
        if (startError != null) {
            throw startError;
        }
    });

    @Test
    void aCallWhileOneIsUnderWayMakesNoSecondRenderer() {
        var first = renderer.initialize();
        var second = renderer.initialize();
        runRenderThread();
        var third = renderer.initialize();
        runRenderThread();

        assertEquals(1, made.size());
        assertTrue(first.isDone() && second.isDone() && third.isDone());
        assertSame(made.get(0), renderer.get());
        assertEquals(0, made.get(0).closes);
    }

    @Test
    void cancellingAReturnedFutureStartsNoSecondRenderer() {
        renderer.initialize().cancel(true);
        renderer.initialize();
        runRenderThread();

        assertEquals(1, made.size());
    }

    @Test
    void aFailedStartClosesItsRendererAndTheNextCallMakesAnother() {
        startError = new AssertionError("scripted");
        var failed = renderer.initialize();
        runRenderThread();

        var thrown = assertThrows(CompletionException.class, failed::join);
        assertSame(startError, thrown.getCause());
        assertEquals(1, made.get(0).closes, "the renderer that did not start is closed");
        assertFalse(renderer.isReady());

        startError = null;
        renderer.initialize();
        runRenderThread();

        assertEquals(2, made.size());
        assertSame(made.get(1), renderer.get());
    }

    @Test
    void closeClosesTheRendererOnceAndRefusesAnotherInitialization() {
        renderer.initialize();
        runRenderThread();

        renderer.close();
        renderer.close();
        runRenderThread();
        var refused = renderer.initialize();
        runRenderThread();

        assertEquals(1, made.get(0).closes);
        assertEquals(1, made.size());
        assertNull(renderer.get());
        var thrown = assertThrows(CompletionException.class, refused::join);
        assertInstanceOf(IllegalStateException.class, thrown.getCause());
    }

    @Test
    void closeDuringAnInitializationClosesTheRendererItMakes() {
        renderer.initialize();
        renderer.close();
        runRenderThread();

        assertEquals(1, made.size());
        assertEquals(1, made.get(0).closes);
        assertNull(renderer.get());
    }

    /** A constructor that throws leaves nothing to close and nothing for start to report, so the bridge says it. */
    @Test
    void aRendererThatCannotBeMadeIsLogged() {
        var failure = new IllegalStateException("scripted");
        var broken = new BridgeRenderer<Fake>(renderThread::add, () -> {
            throw failure;
        }, fake -> fail("nothing was made to start"));
        var logger = (Logger) LoggerFactory.getLogger(BridgeRenderer.class);
        var logged = new ListAppender<ILoggingEvent>();
        logged.start();
        logger.addAppender(logged);
        try {
            var failed = broken.initialize();
            runRenderThread();

            assertSame(failure, assertThrows(CompletionException.class, failed::join).getCause());
            assertEquals(1, logged.list.size(), () -> "logged: " + logged.list);
            var event = logged.list.get(0);
            assertEquals(Level.ERROR, event.getLevel());
            assertEquals("scripted", event.getThrowableProxy().getMessage());
        } finally {
            logger.detachAppender(logged);
        }
    }

    private void runRenderThread() {
        while (!renderThread.isEmpty()) {
            renderThread.poll().run();
        }
    }

    private static final class Fake implements AutoCloseable {
        int closes;

        @Override
        public void close() {
            closes++;
        }
    }
}
