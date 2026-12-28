/*
 * Copyright (c) 2026 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.portal;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A toolkit that did not start has to fail every test class of the fork, not only the first to ask. Fake starters
 * stand in for the toolkit, so no display is needed.
 *
 * @author hal.hildebrand
 */
class ToolkitStartTest {

    private static final Duration GUARD = Duration.ofSeconds(60);

    @Test
    void aStartThatNeverAnswersFailsEveryCaller() {
        var calls = new AtomicInteger();
        // the starter never runs the runnable, so any guard expires
        var start = new ToolkitStart(up -> calls.incrementAndGet(), Duration.ofMillis(1));

        assertThrows(IllegalStateException.class, start::ensure, "first caller");
        assertThrows(IllegalStateException.class, start::ensure, "a later caller");
        assertEquals(1, calls.get(), "a failed start is not tried again");
    }

    @Test
    void aStartThatThrowsFailsEveryCaller() {
        var thrown = new UnsupportedOperationException("Unable to open DISPLAY");
        var start = new ToolkitStart(up -> {
            throw thrown;
        }, GUARD);

        var first = assertThrows(IllegalStateException.class, start::ensure, "first caller");
        var later = assertThrows(IllegalStateException.class, start::ensure, "a later caller");
        assertSame(thrown, first.getCause());
        assertSame(thrown, later.getCause());
    }

    @Test
    void anInterruptedWaitFailsAndKeepsTheInterrupt() {
        var start = new ToolkitStart(up -> {
        }, GUARD);
        Thread.currentThread().interrupt();
        try {
            assertThrows(IllegalStateException.class, start::ensure);
            assertTrue(Thread.currentThread().isInterrupted(), "the interrupt is restored");
        } finally {
            Thread.interrupted();  // leave the runner's thread as it was
        }
        assertThrows(IllegalStateException.class, start::ensure, "a later caller");
    }

    @Test
    void aToolkitAlreadyRunningIsAdopted() {
        var calls = new AtomicInteger();
        var start = new ToolkitStart(up -> {
            calls.incrementAndGet();
            throw new IllegalStateException("Toolkit already initialized");
        }, GUARD);

        assertDoesNotThrow(start::ensure);
        assertTrue(start.isStarted(), "a running toolkit counts as started");
        assertDoesNotThrow(start::ensure);
        assertEquals(1, calls.get(), "an adopted toolkit is not started again");
    }

    @Test
    void aStartedToolkitIsNotStartedAgain() {
        var calls = new AtomicInteger();
        var start = new ToolkitStart(up -> {
            calls.incrementAndGet();
            up.run();
        }, GUARD);

        start.ensure();
        start.ensure();
        assertEquals(1, calls.get());
    }
}
