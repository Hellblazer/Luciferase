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
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The threads a cluster started. Delos starts its virtual threads without names and keeps no handle to most of them, so
 * whether they have ended is asked of the JDK's thread containers, which list every virtual thread without a look at its
 * stack, and which of them are Delos's is read from a thread dump.
 * <p>
 * A thread dump walks the stack of every thread, and on JDK 25 that can kill the JVM: a virtual thread which unmounts
 * while its snapshot is being taken leaves HotSpot reading the state of a carrier that is null (SIGSEGV in
 * {@code java_lang_Thread::get_thread_status} under {@code GetThreadSnapshotClosure::do_thread}). It was seen twice here
 * (Oracle GraalVM 25.0.3+9.1, bsd-aarch64). It matches JDK-8364314, fixed in the JDK's main line in August 2025 and not
 * in the 25 update repository when this was written. So a dump is taken only to describe a failure, once, never to
 * decide whether a wait is over.
 * <p>
 * Listing the containers needs {@code --add-exports java.base/jdk.internal.vm=ALL-UNNAMED}, which the module's surefire
 * configuration passes.
 *
 * @author hal.hildebrand
 */
final class ClusterThreads {

    private static final String        DELOS  = "com.hellblazer.delos.";
    private static final Pattern       HEADER = Pattern.compile("^#(\\d+) \"(.*)\".*$");
    /** The one platform thread Delos names; it writes checkpoints. */
    private static final String        CHECKPOINTS = "checkpoint-creator-";
    private static final AtomicInteger DUMPS  = new AtomicInteger();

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

    /** A mark for {@link #startedSince}: the threads made from now on have larger identifiers. */
    static long mark() {
        return new Thread().threadId();
    }

    /**
     * The threads made after the mark that are still running: every live virtual thread, and Delos's checkpoint writer
     * while it is at work. Never the calling thread. No stack is looked at.
     */
    static List<Thread> startedSince(long mark) {
        var self = Thread.currentThread();
        return all(container("jdk.internal.vm.ThreadContainers", "root", null))
        .filter(t -> t != self && t.threadId() > mark && t.isAlive())
        .filter(t -> t.isVirtual() || atWork(t))
        .toList();
    }

    /** Whether this is Delos's checkpoint writer and it is not waiting for something to write. */
    private static boolean atWork(Thread thread) {
        return thread.getName().startsWith(CHECKPOINTS)
        && (thread.getState() == Thread.State.RUNNABLE || thread.getState() == Thread.State.BLOCKED);
    }

    /** The Delos threads among these, with their stacks as they are now. One thread dump. */
    static List<Live> delosAmong(List<Thread> threads) {
        var ids = threads.stream().map(Thread::threadId).collect(Collectors.toSet());
        return all().stream()
                    .filter(t -> ids.contains(t.id()))
                    .filter(t -> t.stack().stream().anyMatch(f -> f.contains(DELOS)))
                    .toList();
    }

    /** How many thread dumps have been taken. */
    static int dumps() {
        return DUMPS.get();
    }

    /** Every live thread, from one thread dump: for the description of a failure. */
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

    /** The threads of a container and of all that are under it, as the executors of Delos's are. */
    @SuppressWarnings("unchecked")
    private static Stream<Thread> all(Object container) {
        var own = (Stream<Thread>) container("jdk.internal.vm.ThreadContainer", "threads", container);
        var under = (Stream<Object>) container("jdk.internal.vm.ThreadContainer", "children", container);
        return Stream.concat(own, under.flatMap(ClusterThreads::all));
    }

    private static Object container(String type, String method, Object on) {
        try {
            return Class.forName(type).getMethod(method).invoke(on);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(
            "Run the JVM with --add-exports java.base/jdk.internal.vm=ALL-UNNAMED to list its virtual threads", e);
        } catch (ClassNotFoundException | NoSuchMethodException | InvocationTargetException e) {
            throw new IllegalStateException("Cannot list the threads of this JDK", e);
        }
    }

    private static List<String> dump() {
        DUMPS.incrementAndGet();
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
