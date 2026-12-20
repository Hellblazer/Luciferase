/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 * Part of Luciferase Simulation Framework. Licensed under AGPL v3.0.
 */

package com.hellblazer.luciferase.simulation.examples;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The shutdown hook of TwoNodeExample halts the JVM when the shutdown it runs hangs
 * (Luciferase-8znoq.85). The tests drive {@link TwoNodeExample#runShutdown} with latches; the
 * grace periods are hang guards, not speed bounds.
 *
 * @author hal.hildebrand
 */
public class TwoNodeExampleShutdownWatchdogTest {

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aShutdownThatHangsIsHalted() throws Exception {
        var halted = new CountDownLatch(1);
        var inspected = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var runner = new Thread(() -> TwoNodeExample.runShutdown("T", () -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, 50, () -> {
            halted.countDown();
            try {
                inspected.await(); // keeps the watchdog thread alive until the test has looked at it
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        runner.setDaemon(true);
        runner.start();

        assertThat(halted.await(30, TimeUnit.SECONDS))
            .as("the watchdog calls onTimeout although the shutdown never returns").isTrue();

        // The shutdown is still hanging here. The watchdog must not keep the JVM alive on its own.
        var watchdog = findWatchdog();
        assertThat(watchdog).as("the watchdog thread exists while the shutdown hangs").isNotNull();
        assertThat(watchdog.isDaemon()).as("the watchdog is a daemon thread").isTrue();
        assertThat(runner.isAlive()).as("the shutdown is still hanging").isTrue();
        inspected.countDown();

        release.countDown();
        runner.join(TimeUnit.SECONDS.toMillis(30));
        assertThat(runner.isAlive()).as("the shutdown thread ends once released").isFalse();
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aShutdownThatFinishesReleasesTheWatchdogWithoutHalting() throws Exception {
        var halts = new AtomicInteger();
        var ran = new AtomicInteger();

        TwoNodeExample.runShutdown("T", ran::incrementAndGet, 600_000, halts::incrementAndGet);

        assertThat(ran.get()).as("the shutdown ran").isEqualTo(1);
        // The watchdog waits on the latch the call released, so it returns at once; find it and wait for it.
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        Thread watchdog;
        while ((watchdog = findWatchdog()) != null && System.nanoTime() < deadline) {
            watchdog.join(100);
        }
        assertThat(findWatchdog()).as("the watchdog thread has ended").isNull();
        assertThat(halts.get()).as("a shutdown that finished in time is never halted").isZero();
    }

    private static Thread findWatchdog() {
        return Thread.getAllStackTraces().keySet().stream()
                     .filter(t -> t.getName().equals("shutdown-watchdog-T") && t.isAlive())
                     .findFirst().orElse(null);
    }
}
