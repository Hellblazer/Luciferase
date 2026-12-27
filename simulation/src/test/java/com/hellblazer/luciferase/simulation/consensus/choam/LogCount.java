/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.hellblazer.delos.cryptography.Digest;
import org.slf4j.LoggerFactory;

import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * How often CHOAM logged each message pattern while one member was watched, by level and by who logged it: the member,
 * another one naming the member, or another one not naming it. It takes DEBUG and passes nothing on to the configured
 * appenders until closed.
 *
 * @author hal.hildebrand
 */
final class LogCount implements AutoCloseable {

    private record Key(boolean high, String who, String pattern) {
    }

    private final Logger                              logger = (Logger) LoggerFactory.getLogger(
    "com.hellblazer.delos.choam");
    private final Map<Key, AtomicInteger>             counts = new ConcurrentHashMap<>();
    private final Level                               previous;
    private final boolean                             additive;
    private final AppenderBase<ILoggingEvent>         appender;

    LogCount(Digest member) {
        var id = member.toString();
        this.appender = new AppenderBase<>() {
            @Override
            protected void append(ILoggingEvent event) {
                var message = event.getFormattedMessage();
                var who = message.contains("on: " + id) ? "it" : message.contains(id) ? "another naming it" : "another";
                var high = event.getLevel().isGreaterOrEqual(Level.WARN);
                counts.computeIfAbsent(new Key(high, who, event.getMessage()), k -> new AtomicInteger())
                      .incrementAndGet();
            }
        };
        this.previous = logger.getLevel();
        this.additive = logger.isAdditive();
        logger.setLevel(Level.DEBUG);
        logger.setAdditive(false);
        appender.start();
        logger.addAppender(appender);
    }

    /** Every pattern logged at WARN or above, and the patterns the member itself logged most below that. */
    String report() {
        return "warnings: %s; its own below that: %s; others naming it below that: %s".formatted(
        top(true, null, 12), top(false, "it", 10), top(false, "another naming it", 5));
    }

    private String top(boolean high, String who, int most) {
        return counts.entrySet()
                     .stream()
                     .filter(e -> e.getKey().high() == high && (who == null || e.getKey().who().equals(who)))
                     .sorted(Comparator.comparingInt((Map.Entry<Key, AtomicInteger> e) -> e.getValue().get())
                                       .reversed()
                                       .thenComparing(e -> e.getKey().pattern()))
                     .limit(most)
                     .map(e -> "%dx %s'%s'".formatted(e.getValue().get(),
                                                      who == null ? e.getKey().who() + " " : "",
                                                      shortened(e.getKey().pattern())))
                     .collect(Collectors.joining(", ", "[", "]"));
    }

    private static String shortened(String pattern) {
        var line = pattern.replaceAll("\\s+", " ");
        return line.length() > 90 ? line.substring(0, 90) : line;
    }

    @Override
    public void close() {
        logger.detachAppender(appender);
        appender.stop();
        logger.setLevel(previous);
        logger.setAdditive(additive);
    }
}
