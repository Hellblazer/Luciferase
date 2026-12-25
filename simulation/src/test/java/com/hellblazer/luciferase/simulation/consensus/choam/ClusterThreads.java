/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.sun.management.HotSpotDiagnosticMXBean;
import com.sun.management.HotSpotDiagnosticMXBean.ThreadDumpFormat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The live threads of the JVM, virtual ones included, from the JDK's thread dump. Delos starts its virtual threads
 * without names, all in one group, and keeps no handle to most of them, so a thread is known as Delos's by the Delos
 * frames on its stack.
 *
 * @author hal.hildebrand
 */
final class ClusterThreads {

    private static final String  DELOS  = "com.hellblazer.delos.";
    private static final Pattern HEADER = Pattern.compile("^#(\\d+) \"(.*)\".*$");

    /** One live thread and its stack, the innermost frame first. */
    record Live(long id, String name, List<String> stack) {
        @Override
        public String toString() {
            var delos = stack.stream().filter(f -> f.contains(DELOS)).findFirst();
            return "#%d \"%s\" %s".formatted(id, name, delos.orElse(stack.isEmpty() ? "(no stack)" : stack.getFirst()));
        }
    }

    private ClusterThreads() {
    }

    /** Every live thread. */
    static List<Live> all() {
        var threads = new ArrayList<Live>();
        List<String> stack = null;
        for (var line : dump()) {
            var header = HEADER.matcher(line);
            if (header.matches()) {
                stack = new ArrayList<>();
                threads.add(new Live(Long.parseLong(header.group(1)), header.group(2), stack));
            } else if (line.isBlank()) {
                stack = null;
            } else if (stack != null) {
                stack.add(line.strip());
            }
        }
        if (threads.isEmpty()) {
            throw new IllegalStateException("No thread was read from the thread dump");
        }
        return threads;
    }

    /** The identifiers of every live thread. */
    static Set<Long> ids() {
        return all().stream().map(Live::id).collect(Collectors.toSet());
    }

    /** The threads with a Delos frame that were not among {@code before}; never the calling thread. */
    static List<Live> delosStartedSince(Set<Long> before) {
        var self = Thread.currentThread().threadId();
        return all().stream()
                    .filter(t -> t.id() != self && !before.contains(t.id()))
                    .filter(t -> t.stack().stream().anyMatch(f -> f.contains(DELOS)))
                    .toList();
    }

    /*
     * A forked JVM has once died with SIGSEGV while taking this dump (Oracle GraalVM 25.0.3, bsd-aarch64), in
     * java_lang_Thread::get_thread_status under GetThreadSnapshotClosure::do_thread. That is consistent with HotSpot
     * not checking a virtual thread's carrier for null there. Nothing here can prevent it, only take fewer dumps.
     */
    private static List<String> dump() {
        try {
            var directory = Files.createTempDirectory("threads-");
            var file = directory.resolve("dump.txt");
            try {
                ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class)
                                 .dumpThreads(file.toString(), ThreadDumpFormat.TEXT_PLAIN);
                return Files.readAllLines(file);
            } finally {
                Files.deleteIfExists(file);
                Files.delete(directory);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
