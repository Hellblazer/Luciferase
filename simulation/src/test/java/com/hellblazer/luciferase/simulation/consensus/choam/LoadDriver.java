/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Submits ledger transactions at a fixed rate from each of a set of nodes and reports how long each took from
 * submission until the last of the nodes under observation had applied it.
 *
 * @author hal.hildebrand
 */
final class LoadDriver implements AutoCloseable {

    /** Decision times in milliseconds of the transactions submitted in a window, and how many never were applied. */
    record Figures(int submitted, int decided, double median, double p95, double longest) {
        @Override
        public String toString() {
            return "submitted=%d decided=%d median=%.0fms p95=%.0fms longest=%.0fms".formatted(submitted, decided,
                                                                                               median, p95, longest);
        }
    }

    private final ChoamCluster                     cluster;
    private final Supplier<List<ChoamCluster.Node>> submitters;
    private final int                              payload;
    private final ScheduledExecutorService         scheduler = Executors.newScheduledThreadPool(2);
    private final Map<Long, Long>                  submitted = new ConcurrentHashMap<>();
    private final Map<Long, Future<?>>             futures   = new ConcurrentHashMap<>();
    private final Map<Long, Integer>               through   = new ConcurrentHashMap<>();
    private final AtomicLong                       nextId;

    /**
     * Start submitting.
     *
     * @param submitters the nodes to submit through, asked at every round
     * @param interval   the time between two submissions of one node
     * @param firstId    the first transaction identifier to use
     */
    LoadDriver(ChoamCluster cluster, Supplier<List<ChoamCluster.Node>> submitters, Duration interval, int payload,
               long firstId) {
        this.cluster = cluster;
        this.submitters = submitters;
        this.payload = payload;
        this.nextId = new AtomicLong(firstId);
        scheduler.scheduleAtFixedRate(this::round, 0, interval.toNanos(), TimeUnit.NANOSECONDS);
    }

    private void round() {
        for (var node : submitters.get()) {
            var id = nextId.getAndIncrement();
            submitted.put(id, System.nanoTime());
            through.put(id, node.index());
            futures.put(id, node.submit(id, payload, Duration.ofSeconds(60)));
        }
    }

    void stop() {
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("The load did not stop");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Every identifier submitted so far, with the nanosecond reading at its submission. */
    Map<Long, Long> submissions() {
        return Map.copyOf(submitted);
    }

    /** What the client was told about each of these submissions: applied, the failure, or nothing so far. */
    Map<String, Integer> answers(Collection<Long> ids) {
        var answers = new TreeMap<String, Integer>();
        for (var id : ids) {
            answers.merge("node " + through.get(id) + " " + answer(id), 1, Integer::sum);
        }
        return answers;
    }

    /** What the client has been told about this submission. */
    String answer(long id) {
        var future = futures.get(id);
        return switch (future.state()) {
            case SUCCESS -> "success";
            case FAILED -> "%s (%s)".formatted(future.exceptionNow().getClass().getSimpleName(),
                                               future.exceptionNow().getMessage());
            case CANCELLED -> "cancelled";
            case RUNNING -> "no answer yet";
        };
    }

    /** Whether the client has been told something about every submission. */
    boolean answered() {
        return futures.values().stream().allMatch(Future::isDone);
    }

    /** The index of the node this was submitted through. */
    int submittedThrough(long id) {
        return through.get(id);
    }

    /**
     * The decision times of the transactions submitted between two nanosecond readings.
     *
     * @param observers the nodes that all have to have applied a transaction for it to count as decided
     */
    Figures figures(List<ChoamCluster.Node> observers, long from, long to) {
        var times = new ArrayList<Double>();
        var count = 0;
        for (var entry : submitted.entrySet()) {
            long at = entry.getValue();
            if (at < from || at >= to) {
                continue;
            }
            count++;
            long last = Long.MIN_VALUE;
            for (var node : observers) {
                var applied = node.ledger().appliedNanos(entry.getKey());
                if (applied == null) {
                    last = Long.MIN_VALUE;
                    break;
                }
                last = Math.max(last, applied);
            }
            if (last != Long.MIN_VALUE) {
                times.add((last - at) / 1_000_000.0);
            }
        }
        var sorted = times.stream().mapToDouble(Double::doubleValue).toArray();
        Arrays.sort(sorted);
        return new Figures(count, sorted.length, percentile(sorted, 0.5), percentile(sorted, 0.95),
                           percentile(sorted, 1.0));
    }

    private static double percentile(double[] sorted, double p) {
        if (sorted.length == 0) {
            return Double.NaN;
        }
        return sorted[Math.max(0, (int) Math.ceil(p * sorted.length) - 1)];
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
