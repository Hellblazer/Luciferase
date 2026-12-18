/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.common.time;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Pins the behaviour of the single {@link TestClock}. It replaced five copies that disagreed; each group below names
 * the copy whose callers rely on that behaviour:
 * <ul>
 * <li>simulation copy: default constructor, nanoTime coupled to milliseconds by 1_000_000, advance and setTime move
 * both;</li>
 * <li>lucien copy (it sat under the simulation package name): {@code advanceNanos} and {@code setNanos} move the
 * nanosecond counter only, a frozen clock returns the same nanoTime on every read;</li>
 * <li>portal copy: {@code advanceNanos} on a millisecond-initialized clock;</li>
 * <li>render copy: negative advance rejected, {@code setTime};</li>
 * <li>lucien-distributed copy: {@code setTime} with a derived nanoTime.</li>
 * </ul>
 * The one behaviour that changed against a copy is named in {@link #advanceMovesNanosToo()}.
 */
class TestClockTest {

    private static final long NANOS_PER_MS = 1_000_000L;

    // ---- simulation copy semantics ----

    @Test
    void defaultConstructorStartsAtSystemTime() {
        var before = System.currentTimeMillis();
        var clock = new TestClock();
        var after = System.currentTimeMillis();

        assertThat(clock.currentTimeMillis()).isBetween(before, after);
        assertThat(clock.nanoTime()).isEqualTo(clock.currentTimeMillis() * NANOS_PER_MS);
    }

    @Test
    void initialTimeFixesBothCounters() {
        var clock = new TestClock(1_000L);

        assertThat(clock.currentTimeMillis()).isEqualTo(1_000L);
        assertThat(clock.nanoTime()).isEqualTo(1_000_000_000L);
    }

    @Test
    void advanceMovesNanosToo() {
        // The lucien copy advanced milliseconds only and left nanoTime at its own counter, which started at 0.
        // No lucien caller depends on that: every lucien test that reads nanoTime sets it with setNanos and
        // leaves the clock frozen. The simulation, portal and render callers need the coupled counters.
        var clock = new TestClock(500L);

        clock.advance(200L);

        assertThat(clock.currentTimeMillis()).isEqualTo(700L);
        assertThat(clock.nanoTime()).isEqualTo(700_000_000L);
    }

    @Test
    void setTimeSetsBothCounters() {
        var clock = new TestClock(1_000L);

        clock.setTime(5_000L);

        assertThat(clock.currentTimeMillis()).isEqualTo(5_000L);
        assertThat(clock.nanoTime()).isEqualTo(5_000L * NANOS_PER_MS);
    }

    @Test
    void zeroAdvanceIsAllowed() {
        var clock = new TestClock(1_000L);

        clock.advance(0L);

        assertThat(clock.currentTimeMillis()).isEqualTo(1_000L);
        assertThat(clock.nanoTime()).isEqualTo(1_000_000_000L);
    }

    @Test
    void multipleAdvancesAccumulate() {
        var clock = new TestClock(0L);

        clock.advance(100L);
        clock.advance(200L);
        clock.advance(300L);

        assertThat(clock.currentTimeMillis()).isEqualTo(600L);
        assertThat(clock.nanoTime()).isEqualTo(600L * NANOS_PER_MS);
    }

    // ---- render copy semantics ----

    @Test
    void negativeAdvanceIsRejectedAndLeavesTheClockUnchanged() {
        var clock = new TestClock(1_000L);

        assertThatThrownBy(() -> clock.advance(-1L)).isInstanceOf(IllegalArgumentException.class)
                                                    .hasMessageContaining("-1");

        assertThat(clock.currentTimeMillis()).isEqualTo(1_000L);
        assertThat(clock.nanoTime()).isEqualTo(1_000_000_000L);
    }

    @Test
    void nanoTimeIsNotTheWallClock() {
        // The render copy fell back to Clock.nanoTime()'s default, System.nanoTime(). A fake clock must not.
        var clock = new TestClock(0L);

        assertThat(clock.nanoTime()).isZero();
        assertThat(clock.nanoTime()).isZero();
    }

    // ---- lucien copy semantics ----

    @Test
    void advanceNanosMovesNanosOnly() {
        var clock = new TestClock(1_000L);

        clock.advanceNanos(1_000L);

        assertThat(clock.currentTimeMillis()).isEqualTo(1_000L);
        assertThat(clock.nanoTime()).isEqualTo(1_000_000_000L + 1_000L);
    }

    @Test
    void negativeAdvanceNanosIsRejectedAndLeavesTheClockUnchanged() {
        var clock = new TestClock(1_000L);

        assertThatThrownBy(() -> clock.advanceNanos(-1L)).isInstanceOf(IllegalArgumentException.class)
                                                         .hasMessageContaining("-1");

        assertThat(clock.nanoTime()).isEqualTo(1_000_000_000L);
    }

    @Test
    void setNanosMovesNanosOnly() {
        var clock = new TestClock(1_000L);

        clock.setNanos(42L);

        assertThat(clock.nanoTime()).isEqualTo(42L);
        assertThat(clock.currentTimeMillis()).isEqualTo(1_000L);
    }

    @Test
    void setNanosToZeroGivesAFrozenZeroElapsedInterval() {
        // OctreeBalancerClockTest: setNanos(0), run the code under test, expect timeTaken == 0.
        var clock = new TestClock(1_000L);
        clock.advanceNanos(5_000_000L);
        clock.setNanos(0L);

        var start = clock.nanoTime();
        var end = clock.nanoTime();

        assertThat(end - start).isZero();
    }

    @Test
    void setTimeAfterSetNanosRestoresTheCoupling() {
        var clock = new TestClock(1_000L);
        clock.setNanos(42L);

        clock.setTime(2_000L);

        assertThat(clock.nanoTime()).isEqualTo(2_000L * NANOS_PER_MS);
    }

    // ---- portal copy semantics ----

    @Test
    void millisecondAndNanosecondAdvanceCompose() {
        // GpuServiceTest.testClockNanoTimeAdvancesCorrectly
        var clock = new TestClock(1_000L);
        assertThat(clock.nanoTime()).isEqualTo(1_000_000_000L);

        clock.advance(500L);
        assertThat(clock.nanoTime()).isEqualTo(1_500_000_000L);

        clock.advanceNanos(1_000L);
        assertThat(clock.nanoTime()).isEqualTo(1_500_001_000L);
        assertThat(clock.currentTimeMillis()).isEqualTo(1_500L);
    }

    // ---- Clock contract ----

    @Test
    void worksAsAClockInjectedIntoCode() {
        Clock clock = new TestClock(10L);

        assertThat(clock.currentTimeMillis()).isEqualTo(10L);
        assertThat(clock.nanoTime()).isEqualTo(10L * NANOS_PER_MS);
    }

    // ---- thread safety ----

    @Test
    void concurrentAdvancesAreNotLost() throws Exception {
        var threads = 8;
        var perThread = 1_000;
        var clock = new TestClock(0L);
        var start = new CountDownLatch(1);
        var done = new CountDownLatch(threads);
        var pool = Executors.newFixedThreadPool(threads);
        try {
            var futures = new ArrayList<java.util.concurrent.Future<?>>();
            for (var t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    for (var i = 0; i < perThread; i++) {
                        clock.advance(1L);
                    }
                    done.countDown();
                    return null;
                }));
            }
            start.countDown();
            assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();
            for (var f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(clock.currentTimeMillis()).isEqualTo((long) threads * perThread);
        assertThat(clock.nanoTime()).isEqualTo((long) threads * perThread * NANOS_PER_MS);
    }
}
