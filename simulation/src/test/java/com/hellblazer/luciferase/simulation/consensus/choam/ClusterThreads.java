/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import java.lang.reflect.InvocationTargetException;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The threads still at work for a cluster: the virtual threads made since it was built, and the platform threads in
 * Delos's code, which may be older than it is (a pool's thread). Two are not seen: a platform thread that was in Delos's
 * code when the cluster was built, even if it goes on to run this cluster's work, and a task queued for a pool and not
 * yet on a thread.
 * <p>
 * Delos starts its virtual threads without names and keeps no handle to most of them, so they are asked of the JDK's
 * thread containers, which list every live thread. Which threads are in Delos's code is read from each one's
 * {@link Thread#getStackTrace}.
 * <p>
 * No thread dump is taken. {@code HotSpotDiagnosticMXBean.dumpThreads} can kill a JDK 25 JVM: a virtual thread which
 * unmounts while its snapshot is being taken leaves HotSpot reading the state of a carrier that is null (SIGSEGV in
 * {@code java_lang_Thread::get_thread_status} under {@code GetThreadSnapshotClosure::do_thread}). It was seen twice here
 * (Oracle GraalVM 25.0.3+9.1, bsd-aarch64). It matches JDK-8364314, fixed in the JDK's main line in August 2025 and not
 * in the 25 update repository when this was written. {@code getStackTrace} does not go that way, by the sources of
 * jdk-25.0.3+9: a platform thread and a mounted virtual thread are walked by {@code GetStackTraceClosure}
 * ({@code javaClasses.cpp}), which looks at a virtual thread's carrier only if it still has that thread mounted, and an
 * unmounted virtual thread is kept from running while its continuation is walked ({@code VirtualThread}).
 * <p>
 * Listing the containers needs {@code --add-exports java.base/jdk.internal.vm=ALL-UNNAMED}, which the module's surefire
 * configuration passes.
 *
 * @author hal.hildebrand
 */
final class ClusterThreads {

    private static final String DELOS = "com.hellblazer.delos.";

    /**
     * What was there when a cluster was built: the threads made later have larger identifiers, and these platform threads
     * were in Delos's code already.
     */
    record Mark(long id, Set<Long> inDelos) {
    }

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

    /** A mark for {@link #startedSince}. */
    static Mark mark() {
        var inDelos = live().filter(t -> !t.isVirtual() && inDelos(t))
                            .map(Thread::threadId)
                            .collect(Collectors.toSet());
        return new Mark(new Thread().threadId(), inDelos);
    }

    /**
     * The threads still at work for a cluster built at the mark: every live virtual thread made since, and every platform
     * thread that is in Delos's code. A platform thread may be older than the mark, as a pool's are, which run one
     * cluster's work after another's; one that was in Delos's code at the mark is left out. An idle pool thread has no
     * Delos frame. Never the calling thread.
     */
    static List<Thread> startedSince(Mark mark) {
        var self = Thread.currentThread();
        return live().filter(t -> t != self)
                     .filter(t -> t.isVirtual() ? t.threadId() > mark.id()
                                                : !mark.inDelos().contains(t.threadId()) && inDelos(t))
                     .toList();
    }

    /** The threads among these that are in Delos's code, with their stacks as they are now. */
    static List<Live> delosAmong(List<Thread> threads) {
        return threads.stream()
                      .map(ClusterThreads::stackOf)
                      .filter(t -> t.stack().stream().anyMatch(f -> f.contains(DELOS)))
                      .toList();
    }

    /** Every live thread with its stack: for the description of a failure. */
    static List<Live> all() {
        return live().map(ClusterThreads::stackOf).toList();
    }

    private static boolean inDelos(Thread thread) {
        return Arrays.stream(thread.getStackTrace()).anyMatch(f -> f.getClassName().startsWith(DELOS));
    }

    private static Live stackOf(Thread thread) {
        return new Live(thread.threadId(), thread.getName(),
                        Arrays.stream(thread.getStackTrace()).map(StackTraceElement::toString).toList());
    }

    private static Stream<Thread> live() {
        return under(container("jdk.internal.vm.ThreadContainers", "root", null)).filter(Thread::isAlive).distinct();
    }

    /** The threads of a container and of all that are under it, as the executors of Delos's are. */
    @SuppressWarnings("unchecked")
    private static Stream<Thread> under(Object container) {
        var own = (Stream<Thread>) container("jdk.internal.vm.ThreadContainer", "threads", container);
        var children = (Stream<Object>) container("jdk.internal.vm.ThreadContainer", "children", container);
        return Stream.concat(own, children.flatMap(ClusterThreads::under));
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
}
