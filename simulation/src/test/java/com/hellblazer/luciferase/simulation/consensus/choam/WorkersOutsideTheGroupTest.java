/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.simulation.consensus.choam.EntityHistory.Incarnation;
import com.hellblazer.luciferase.simulation.consensus.ownership.BackupTimes;
import com.hellblazer.luciferase.simulation.consensus.ownership.LeaseTimes;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Entities run on workers that are no members of the group: five members have the log and run nothing, and each worker
 * reaches the log through one of them ({@link LogGate}). The workers' rules are those of {@link OwnershipNode} as it is,
 * given a list of the workers that the log has heard from lately where a member has its Fireflies view.
 * <p>
 * An experiment of RDR-027. {@code -Drelay.workers}, {@code -Drelay.entities} and {@code -Drelay.handovers} change its
 * size; the times that it logs are those of one machine that does everything.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class WorkersOutsideTheGroupTest {

    private static final Logger   log     = LoggerFactory.getLogger(WorkersOutsideTheGroupTest.class);
    private static final Duration WAIT    = Duration.ofSeconds(30);
    private static final int      MEMBERS = 5;
    private static final int      WORKERS = Integer.getInteger("relay.workers", 8);
    private static final int      SPACE   = Integer.getInteger("relay.entities", 200);
    private static final int      HANDOVERS = Integer.getInteger("relay.handovers", 150);
    private static final Duration TICK    = Duration.ofMillis(50);
    /** Short, so that a takeover does not take long: a worker stops 5 s after its last word and is given up after 7. */
    private static final OwnershipNode.Recovery RECOVERY = new OwnershipNode.Recovery(
    new LeaseTimes(Duration.ofMillis(500), Duration.ofSeconds(5), Duration.ofSeconds(7), Duration.ofSeconds(1)),
    BackupTimes.DEFAULT);

    @BeforeAll
    static void warmUp() throws Exception {
        ChoamCluster.warmUp();
    }

    private static final class World implements AutoCloseable {
        /** What the members have: the log, and the gate to it. */
        private final Map<Digest, ChoamOwnershipLog> logsOf = new ConcurrentHashMap<>();
        private final Map<Digest, LogGate>         gates   = new ConcurrentHashMap<>();
        private final ChoamCluster                 cluster;
        private final EntityHistory                history = new EntityHistory();
        private final List<Digest>                 ids;
        private final OwnershipSpace               space;
        private final Map<Digest, PointNode>       workers = new ConcurrentHashMap<>();
        private final Map<Digest, RelayedLog>      logs    = new ConcurrentHashMap<>();
        private final Map<Digest, ScheduledFuture<?>> ticks = new ConcurrentHashMap<>();
        private final ConcurrentLinkedQueue<Throwable> broken = new ConcurrentLinkedQueue<>();
        private final ScheduledExecutorService     ticker  = Executors.newScheduledThreadPool(4);
        private volatile boolean                   moving;
        private       int                          created;
        private       long                         begunAt;
        private       long                         cpuAtBegin;

        World(Path directory, int workers) throws InterruptedException {
            cluster = ChoamCluster.builder(directory).members(MEMBERS).executors((member, files) -> {
                var choam = new ChoamOwnershipLog(files, Duration.ofSeconds(5));
                try {
                    gates.put(member, new LogGate(choam, 1_000));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                logsOf.put(member, choam);
                return choam;
            }).build();
            ids = IntStream.range(0, workers).mapToObj(i -> DigestAlgorithm.DEFAULT.digest("worker " + i)).toList();
            space = new OwnershipSpace(ids);
        }

        void start() throws InterruptedException {
            cluster.startViews(WAIT);
            cluster.startChoam();
            cluster.requireActive(WAIT);
            cluster.nodes().forEach(n -> logsOf.get(n.member().getId()).attach(n));
            for (int i = 0; i < ids.size(); i++) {
                begin(i);
            }
            require("the workers' runs to open", () -> workers.values().stream().allMatch(PointNode::open));
            var random = new Random(7);
            for (int i = 0; i < SPACE; i++) {
                var at = new Point3d(random.nextDouble(), random.nextDouble(), random.nextDouble());
                at.scale(OwnershipSpace.EDGE - 1);
                var cell = space.cellAt(at);
                var host = space.placement().stream().filter(e -> e.cell().equals(cell)).findFirst().orElseThrow().node();
                workers.get(host).create(at, new Vector3f(speed(random), speed(random), speed(random)));
                created++;
            }
            workers.values().forEach(PointNode::beginMeasuring);
            begunAt = System.nanoTime();
            cpuAtBegin = cpu();
            moving = true;
        }

        private static long cpu() {
            return ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime();
        }

        private static float speed(Random random) {
            return (float) ((2 * random.nextDouble() - 1) * 0.1 * OwnershipSpace.EDGE);
        }

        private void begin(int index) {
            var id = ids.get(index);
            var addresses = new ArrayList<InetSocketAddress>();
            cluster.nodes().forEach(n -> addresses.add(gates.get(n.member().getId()).address()));
            Collections.rotate(addresses, -(index % MEMBERS));
            var relayed = new RelayedLog(addresses, cluster.nodes().stream().map(n -> n.member().getId())
                                                           .collect(Collectors.toSet()));
            var worker = new PointNode(history, new Incarnation(id, 0), relayed, 42 + index, PointNode.Fault.NONE,
                                       this::carry, PointNode.Steering.NONE, RECOVERY);
            logs.put(id, relayed);
            workers.put(id, worker);
            relayed.start();
            worker.attach(() -> relayed.heardWithin(RECOVERY.lease().silence()), space, null);
            ticks.put(id, ticker.scheduleAtFixedRate(() -> {
                try {
                    worker.tick(() -> moving ? TICK.toNanos() / 1e9 : 0);
                } catch (Throwable failure) {
                    broken.add(failure);
                    throw failure;
                }
            }, TICK.toNanos() * index / ids.size(), TICK.toNanos(), TimeUnit.NANOSECONDS));
        }

        private void carry(Digest from, Digest target, byte[] message) {
            Thread.ofVirtual().start(() -> {
                var worker = workers.get(target);
                if (worker != null) {
                    worker.receive(from, message);
                }
            });
        }

        void kill(int index) {
            var id = ids.get(index);
            ticks.remove(id).cancel(false);
            workers.remove(id).stop();
            logs.remove(id).close();
        }

        int handovers() {
            return history.pauses().size();
        }

        void handOver(int more) {
            var enough = handovers() + more;
            require(more + " handovers", () -> handovers() >= enough);
        }

        /** Every entity runs on just one worker, and nothing waits for the log. */
        void settle() {
            moving = false;
            require("every entity to run on one worker", () -> {
                var runs = new HashMap<String, Integer>();
                var undecided = 0;
                for (var worker : workers.values()) {
                    var glance = worker.glance();
                    glance.running().forEach(id -> runs.merge(id, 1, Integer::sum));
                    undecided += glance.outside().size();
                }
                return runs.size() == created && Set.copyOf(runs.values()).equals(Set.of(1)) && undecided == 0;
            });
            assertEquals(List.of(), history.violations());
            assertEquals(List.of(), List.copyOf(broken));
            workers.values().forEach(w -> assertEquals(null, w.failure()));
        }

        void require(String what, BooleanSupplier condition) {
            assertTrue(OwnershipSimulation.await(WAIT, condition), () -> "waited in vain for " + what + ": "
            + workers.values().stream().map(w -> "%n%s open=%s running=%d undecided=%d outside=%d connections=%d failure=%s".formatted(
            w.incarnation(), w.open(), w.glance().running().size(), w.glance().undecided(), w.glance().outside().size(),
            logs.get(w.incarnation().node()).connections(), w.failure())).toList() + broken);
        }

        String report() {
            var decisions = new ArrayList<Long>();
            workers.values().forEach(w -> decisions.addAll(w.decisions()));
            return "workers=%d handovers=%d batches=%d decision %s pause %s, CPU %.0f%%".formatted(
            workers.size(), handovers(), decisions.size(), quantiles(decisions), quantiles(history.pauses()),
            100.0 * (cpu() - cpuAtBegin) / (System.nanoTime() - begunAt) / Runtime.getRuntime().availableProcessors());
        }

        private static String quantiles(List<Long> nanos) {
            var sorted = nanos.stream().mapToLong(Long::longValue).sorted().toArray();
            return sorted.length == 0 ? "none" : "p50=%d p95=%d max=%d ms".formatted(
            sorted[sorted.length / 2] / 1_000_000, sorted[(int) (sorted.length * 0.95)] / 1_000_000,
            sorted[sorted.length - 1] / 1_000_000);
        }

        @Override
        public void close() {
            ticker.shutdownNow();
            workers.values().forEach(PointNode::stop);
            logs.values().forEach(RelayedLog::close);
            gates.values().forEach(LogGate::close);
            cluster.close();
        }
    }

    @Test
    void entitiesCrossBetweenWorkers(@WorkDirectory Path dir) throws Exception {
        try (var world = new World(dir, WORKERS)) {
            world.start();
            world.handOver(HANDOVERS);
            log.info("{}", world.report());
            world.settle();
        }
    }

    /** The member that some workers reach the log through dies: they go on through another. */
    @Test
    void workersGoOnThroughAnotherMemberWhenTheirsDies(@WorkDirectory Path dir) throws Exception {
        try (var world = new World(dir, WORKERS)) {
            world.start();
            world.handOver(100);
            var gate = world.cluster.node(0).member().getId();
            var with = world.logs.get(world.ids.getFirst());
            world.gates.get(gate).close();
            world.cluster.stop(0);
            world.require("the worker to go to another gate", () -> with.connections() > 1);
            world.handOver(100);
            world.settle();
        }
    }

    /** A worker dies: the others take over what it had, by the leases in the log alone. */
    @Test
    void theOthersTakeOverFromAWorkerThatDies(@WorkDirectory Path dir) throws Exception {
        try (var world = new World(dir, WORKERS)) {
            world.start();
            world.handOver(100);
            world.kill(1);
            var died = System.nanoTime();
            world.require("the entities to run elsewhere", () -> world.workers.values().stream().mapToInt(
            w -> w.glance().running().size()).sum() == world.created);
            log.info("taken over after {} ms", (System.nanoTime() - died) / 1_000_000);
            world.handOver(50);
            world.settle();
        }
    }
}
