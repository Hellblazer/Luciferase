/*
 * Copyright (c) 2025 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.portal.overlay;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.esvo.gpu.beam.metrics.MetricsSnapshot;
import javafx.animation.AnimationTimer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Manages the lifecycle of metrics overlay updates.
 * Uses AnimationTimer for smooth, frame-synchronized updates.
 *
 * @author hal.hildebrand
 */
public class MetricsOverlayController {

    private static final Logger log = LoggerFactory.getLogger(MetricsOverlayController.class);
    private static final long UPDATE_INTERVAL_NS = 500_000_000L;  // 500ms (2 Hz)

    private final Supplier<MetricsSnapshot> metricsSource;
    private final Clock clock;
    private AnimationTimer updateTimer;
    private Consumer<MetricsSnapshot> updateCallback;
    private long lastUpdate = 0;

    /**
     * Creates a new metrics overlay controller.
     *
     * @param metricsSource Supplier that provides current metrics
     */
    public MetricsOverlayController(Supplier<MetricsSnapshot> metricsSource) {
        this(metricsSource, Clock.system());
    }

    /**
     * Creates a new metrics overlay controller whose update baseline is read from the given clock.
     * The animation timer's pulse time is a JavaFX nanosecond value that agrees with the system clock only,
     * so a non-system clock is meant for tests that call {@link #onPulse(long)} directly.
     *
     * @param metricsSource Supplier that provides current metrics
     * @param clock         Clock that stamps the start of the update interval
     */
    public MetricsOverlayController(Supplier<MetricsSnapshot> metricsSource, Clock clock) {
        if (metricsSource == null) {
            throw new IllegalArgumentException("metricsSource cannot be null");
        }
        if (clock == null) {
            throw new IllegalArgumentException("clock cannot be null");
        }
        this.metricsSource = metricsSource;
        this.clock = clock;
    }

    /**
     * Sets the callback for metrics updates.
     *
     * @param callback Consumer that receives metrics snapshots
     */
    public void setUpdateCallback(Consumer<MetricsSnapshot> callback) {
        this.updateCallback = callback;
    }

    /**
     * Starts the metrics update timer.
     * Safe to call multiple times - will stop existing timer first.
     */
    public void start() {
        // Stop existing timer if running
        if (updateTimer != null) {
            updateTimer.stop();
        }

        // Create new timer
        updateTimer = new AnimationTimer() {
            @Override
            public void handle(long now) {
                onPulse(now);
            }
        };

        // Start timer
        updateTimer.start();
        lastUpdate = clock.nanoTime();
    }

    /**
     * Handles one animation pulse: updates the metrics when at least {@code UPDATE_INTERVAL_NS} has passed
     * since the last update.
     *
     * @param now pulse time in nanoseconds
     */
    void onPulse(long now) {
        // Update at fixed interval
        if (now - lastUpdate >= UPDATE_INTERVAL_NS) {
            updateMetrics();
            lastUpdate = now;
        }
    }

    /**
     * Starts the update interval at the clock's current time without creating an animation timer.
     */
    void startInterval() {
        lastUpdate = clock.nanoTime();
    }

    /**
     * Stops the metrics update timer.
     * Safe to call multiple times.
     */
    public void stop() {
        if (updateTimer != null) {
            updateTimer.stop();
            updateTimer = null;
        }
    }

    /**
     * Checks if the controller is currently running.
     *
     * @return true if running, false otherwise
     */
    public boolean isRunning() {
        return updateTimer != null;
    }

    /**
     * Fetches metrics from source and invokes callback.
     */
    private void updateMetrics() {
        try {
            // Get metrics from source
            var snapshot = metricsSource.get();

            // Invoke callback if set and snapshot is non-null
            if (updateCallback != null && snapshot != null) {
                updateCallback.accept(snapshot);
            }
        } catch (Exception e) {
            // Log error (with stack trace) but don't crash the timer
            log.error("Error updating metrics", e);
        }
    }
}
