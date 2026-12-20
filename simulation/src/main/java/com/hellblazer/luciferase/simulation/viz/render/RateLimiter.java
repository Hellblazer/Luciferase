/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import com.hellblazer.luciferase.common.time.Clock;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import java.time.Duration;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Simple sliding window rate limiter.
 * <p>
 * Tracks requests per IP address using a sliding window of 1 minute.
 * Thread-safe using a Caffeine cache and ConcurrentLinkedQueue.
 * <p>
 * The set of tracked addresses is bounded: an address that makes no request for a window and a second is dropped,
 * and at {@value #MAX_TRACKED_CLIENTS} addresses Caffeine drops one to admit the next, which can be the newcomer
 * itself. An address that is dropped restarts its window on its next request, so it gets a full allowance again.
 * That is what a flood of {@value #MAX_TRACKED_CLIENTS} distinct addresses buys, and a sender with that many
 * addresses already has that many allowances; no real client is refused for want of room. (Behind a trusted proxy
 * the key is the forwarded client, which the proxy chooses.)
 * <p>
 * Uses injected Clock for deterministic testing.
 *
 * @author hal.hildebrand
 */
public class RateLimiter {
    /** Most addresses tracked at once. */
    static final int MAX_TRACKED_CLIENTS = 10_000;

    private final Cache<String, ConcurrentLinkedQueue<Long>> requestTimestamps;
    private final int maxRequestsPerMinute;
    private final long windowMs = 60_000L;  // 1 minute window
    private final Clock clock;
    private final AtomicLong rejectionCount = new AtomicLong(0);

    /**
     * Create a rate limiter with the given maximum requests per minute.
     *
     * @param maxRequestsPerMinute Maximum requests allowed per IP per minute
     * @param clock Clock for time tracking (use Clock.system() for production, TestClock for tests)
     */
    public RateLimiter(int maxRequestsPerMinute, Clock clock) {
        this(maxRequestsPerMinute, clock, MAX_TRACKED_CLIENTS);
    }

    RateLimiter(int maxRequestsPerMinute, Clock clock, int maxTrackedClients) {
        this.maxRequestsPerMinute = maxRequestsPerMinute;
        this.clock = clock;
        // Expiry and eviction run on the injected clock and in the calling thread, so the bound is deterministic.
        this.requestTimestamps = Caffeine.newBuilder()
            .maximumSize(maxTrackedClients)
            .expireAfterAccess(Duration.ofMillis(windowMs + 1_000L))
            .ticker(() -> TimeUnit.MILLISECONDS.toNanos(this.clock.currentTimeMillis()))
            .executor(Runnable::run)
            .build();
    }

    /** Number of addresses currently tracked, after expired and surplus ones are dropped. */
    long trackedClients() {
        requestTimestamps.cleanUp();
        return requestTimestamps.estimatedSize();
    }

    /**
     * Check if request from given IP should be allowed.
     *
     * @param ip Client IP address
     * @return true if allowed, false if rate limit exceeded
     */
    public boolean allowRequest(String ip) {
        long now = clock.currentTimeMillis();  // Use injected clock
        var timestamps = requestTimestamps.get(ip, k -> new ConcurrentLinkedQueue<>());

        // The prune-check-offer sequence must be atomic per IP. Each individual
        // ConcurrentLinkedQueue op is thread-safe, but under a concurrent flood
        // from one IP multiple threads could all observe size < max between
        // their own checks and all offer(), letting the window grow to
        // N * maxRequestsPerMinute (Luciferase-0frcy.121). Synchronizing on the
        // per-IP queue serializes the critical section for that IP only.
        synchronized (timestamps) {
            // Remove timestamps outside the sliding window
            timestamps.removeIf(timestamp -> now - timestamp > windowMs);

            // Check if under limit
            if (timestamps.size() < maxRequestsPerMinute) {
                timestamps.offer(now);
                return true;
            }

            rejectionCount.incrementAndGet();  // Track rejection
            return false;  // Rate limit exceeded
        }
    }

    /**
     * Get total number of requests rejected due to rate limiting.
     * <p>
     * This counter never resets and is useful for operator tuning.
     *
     * @return Total rejection count since server start
     */
    public long getRejectionCount() {
        return rejectionCount.get();
    }
}
