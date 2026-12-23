// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.bubble;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertTrue;

class SimulationExecutionEngineFailureTest {

    @Test
    void theTickScheduleSurvivesATickThatThrows() throws Exception {
        var ticks = new AtomicInteger();
        var later = new CountDownLatch(1);
        try (var engine = new SimulationExecutionEngine()) {
            engine.start(() -> {
                if (ticks.incrementAndGet() == 1) {
                    throw new IllegalStateException("injected");
                }
                later.countDown();
            });

            assertTrue(later.await(10, TimeUnit.SECONDS), "the tick after the one that threw");
        }
    }
}
