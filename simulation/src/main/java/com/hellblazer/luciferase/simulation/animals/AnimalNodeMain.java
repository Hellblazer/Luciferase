/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.animals;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.behavior.DemoScale;
import com.hellblazer.luciferase.simulation.viz.camera.CameraFeed;
import com.hellblazer.luciferase.simulation.viz.camera.CameraFrame;
import com.hellblazer.luciferase.simulation.consensus.choam.ChoamOwnershipLog;
import com.hellblazer.luciferase.simulation.consensus.choam.GroupMember;
import com.hellblazer.luciferase.simulation.consensus.choam.NetworkNode;
import com.hellblazer.luciferase.simulation.consensus.choam.OwnershipNode;
import com.hellblazer.luciferase.simulation.consensus.choam.StateMail;
import com.hellblazer.luciferase.simulation.consensus.ownership.EntityState;
import com.hellblazer.luciferase.simulation.consensus.ownership.PlacementEntry;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.Config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3d;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * One node of the predator/prey world, as a process of its own.
 *
 * <pre>
 * prepare DIR nodes=HOST:PORT,HOST:PORT,... [setting=value ...]   makes the plan and the nodes' identities
 * run DIR INDEX [bind=HOST:PORT] [starts=SECONDS] [camera=FILE]   is one node, until it is stopped
 * check DIR [absent=INDEX,...]                                    whether an animal was lost or doubled
 * </pre>
 *
 * A node may be stopped and run again. If the first start fails on some nodes after they have all seen each other, or if all
 * nodes stop, the group does not form again: prepare a new world.
 * {@code camera} is a socket file, at which a camera server on the same machine can follow the animals of this node.
 * A machine needs the plan and the directory of its own node only. The animals stand still from when a file
 * {@value #REST} is in the node's directory: with that on all nodes, and some seconds later, their records can be checked.
 * With a file {@value #EMPTY} there the node gives its animals to the others, for the machine to be taken out.
 */
public final class AnimalNodeMain {

    private static final Logger   logger    = LoggerFactory.getLogger(AnimalNodeMain.class);
    static final String           REST      = "rest";
    static final String           EMPTY     = "empty";
    /** As long as the other nodes go on being asked for the regions of one request. */
    private static final Duration ASK_AGAIN = Duration.ofSeconds(30);
    private static final String   ANIMALS   = "luciferase.simulation.Animals";
    private static final int      CELL_EDGE = 512;
    private static final int      GROUPS    = 12;
    /** As in RDR-025, "Distance limit", for cells of 512. */
    private static final float    DISTANCE_LIMIT = 74;
    private static final Duration TICK      = Duration.ofMillis(PredatorPreyGridSimulation.TICK_MS);

    /** A tick that is so late is left out. */
    private static final Duration MISSED    = TICK.multipliedBy(2);

    /** The log has the lock for itself for one part of this many of the time of a step, at least, before the next. */
    private static final int      LOG_SHARE = 3;

    private final Clock                    clock = Clock.system();
    private final Path                     directory;
    private final AnimalPlan               plan;
    private final int                      index;
    private final Digest                   self;
    private final String                   bind;
    private final Duration                 starts;
    private final Path                     camera;
    private final boolean                  again;
    private final AnimalRecords            records;
    private final Config                   config;
    private final AnimalRegions            regions;
    private final CountDownLatch           stop   = new CountDownLatch(1);
    private final CountDownLatch           ended  = new CountDownLatch(1);
    private final ScheduledExecutorService ticker = Executors.newScheduledThreadPool(2);
    private final AtomicLong               ticks  = new AtomicLong();
    private final AtomicLong               skipped = new AtomicLong();
    private final AtomicLong               busy   = new AtomicLong();
    private final AtomicLong               latest = new AtomicLong();
    private volatile NetworkNode           network;
    private volatile StateMail             mail;
    private volatile CameraFeed            feed;
    private volatile AnimalNode            animals;
    /** The regions that the cameras know. */
    private          List<PlacementEntry>  mapped = List.of();
    /** The node gives its regions away, for its machine to be taken out. */
    private          boolean               emptying;
    private          boolean               emptied;
    /** When the node last asked for regions, or null. */
    private          Long                  asked;
    private volatile boolean               moving;
    /** Told to rest, and not stopped. */
    private volatile boolean               resting;
    private volatile boolean               failed;
    private volatile AnimalRecords.Counts  counts = AnimalRecords.Counts.NONE;

    private AnimalNodeMain(Path world, int index, Map<String, String> options) throws IOException {
        this.plan = AnimalPlan.read(world);
        this.index = index;
        this.directory = world;
        this.self = plan.members().get(index);
        this.bind = options.remove("bind");
        this.starts = Duration.ofSeconds(Long.parseLong(options.getOrDefault("starts", "120")));
        options.remove("starts");
        var file = options.remove("camera");
        this.camera = file == null ? null : Path.of(file);
        refuse(options);
        this.records = new AnimalRecords(AnimalPlan.node(world, index), clock);
        this.again = records.again();
        this.config = config(plan);
        this.regions = new AnimalRegions(config.worldSize(), CELL_EDGE);
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            usage();
        }
        var directory = Path.of(args[1]);
        var rest = Arrays.asList(args).subList(2, args.length);
        switch (args[0]) {
            case "prepare" -> {
                var options = options(rest);
                var nodes = options.remove("nodes");
                if (nodes == null) {
                    usage();
                }
                Files.createDirectories(directory);
                AnimalPlan.prepare(directory, List.of(nodes.split(",")), options);
            }
            case "run" -> {
                if (rest.isEmpty()) {
                    usage();
                }
                System.exit(new AnimalNodeMain(directory, Integer.parseInt(rest.getFirst()),
                                               options(rest.subList(1, rest.size()))).run());
            }
            case "check" -> {
                var options = options(rest);
                var absent = options.getOrDefault("absent", "");
                options.remove("absent");
                refuse(options);
                var without = new HashSet<Integer>();
                Arrays.stream(absent.split(",")).filter(s -> !s.isEmpty()).map(Integer::valueOf).forEach(without::add);
                var outcome = AnimalRecords.check(directory, AnimalPlan.read(directory).members().size(), without);
                System.out.println(outcome);
                System.exit(outcome.sound() ? 0 : 1);
            }
            default -> usage();
        }
    }

    private static void usage() {
        System.err.println("usage: prepare DIR nodes=HOST:PORT,... [setting=value...] | run DIR INDEX [bind=HOST:PORT]"
                           + " [starts=SECONDS] [camera=FILE] | check DIR [absent=INDEX,...]");
        System.exit(64);
    }

    private static void refuse(Map<String, String> unknown) {
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("Unknown options: " + unknown.keySet());
        }
    }

    private static Map<String, String> options(List<String> args) {
        var options = new HashMap<String, String>();
        for (var arg : args) {
            var parts = arg.split("=", 2);
            if (parts.length < 2) {
                throw new IllegalArgumentException("Not name=value: " + arg);
            }
            options.put(parts[0], parts[1]);
        }
        return options;
    }

    private static Config config(AnimalPlan plan) {
        var demo = Config.defaults();
        return new Config(plan.seed(), demo.worldSize(), GROUPS, plan.number("prey"), demo.groupSpread(),
                          plan.number("scattered"), plan.number("hunters"), demo.splitThreshold(), demo.collapseThreshold(),
                          demo.topologyCheckInterval(), demo.minAgeTicks(), demo.maxRefinementLevels());
    }

    /** @return what the process is to end with */
    private int run() throws InterruptedException {
        Runtime.getRuntime().addShutdownHook(new Thread(this::stopNow));
        try {
            live();
            return failed ? 1 : 0;
        } catch (RuntimeException | Error e) {
            logger.error("Node {} ends", index, e);
            records.note("failed", e.toString());
            return 1;
        } finally {
            records.close();
            ended.countDown();
        }
    }

    /** What a TERM does. */
    private void stopNow() {
        stop.countDown();
        try {
            ended.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void live() throws InterruptedException {
        var home = AnimalPlan.node(directory, index);
        Path blocks;
        try {
            blocks = Files.createDirectories(home.resolve("executor-" + records.start()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        var log = new ChoamOwnershipLog(blocks, plan.time("timeout"));
        var settings = new AnimalWorld.Settings(plan.seed(), config.worldSize(), config.ecology(), TICK.toMillis() / 1000f,
                                                DemoScale.HUNTER_BURST, DISTANCE_LIMIT, plan.number("lag"), plan.number("patience"));
        long run = clock.currentTimeMillis();
        animals = new AnimalNode(self, run, 0, settings,
                                     PredatorPreyGridSimulation.behaviours(config), regions, this::tell, this::stepped);
        var node = new OwnershipNode(self, log, animals, (from, to, message) -> network.send(to, message), plan.recovery(),
                                     new SecureRandom().nextLong(), clock, new OwnershipNode.Watch() {
            @Override
            public void over(Digest gone, long run) {
                records.note("over", plan.members().indexOf(gone));
            }
        });
        NetworkNode member = null;
        try {
            if (camera != null) {
                try {
                    feed = CameraFeed.open(camera, config.worldSize(), Integer.toString(index), run);
                } catch (IOException e) {
                    throw new UncheckedIOException("No camera feed at " + camera, e);
                }
            }
            member = new NetworkNode(plan.group(), index, AnimalPlan.identity(directory, index).member(), home, bind, log,
                                     this::viewed, (from, message) -> sound(() -> node.receive(from, message)),
                                     () -> records.note("votedOut", ""), clock);
            network = member;
            mail = member.open(ANIMALS, (from, message) -> sound(() -> animals.receive(from, message)));
            if (begin(log, node, animals, member)) {
                stop.await();
            }
        } finally {
            moving = false;
            node.stop();
            ticker.shutdownNow();
            ticker.awaitTermination(5, TimeUnit.SECONDS);
            if (member != null) {
                member.close();
            }
            if (feed != null) {
                feed.close();
            }
        }
    }

    /** To the animals of another node, over a connection that the log does not use. */
    private void tell(Digest to, byte[] message) {
        var member = network.view().getContext().getMember(to);
        if (member != null) {
            mail.send(member, message);
        }
    }

    private void stepped(long tick, AnimalWorld world, AnimalWorld.Step step) {
        step.born().forEach(b -> records.note("born", b.id()));
        step.eaten().forEach(g -> records.note("eaten", g.id()));
        step.starved().forEach(g -> records.note("starved", g.id()));
        if (feed != null) {
            if (!animals.placement().equals(mapped)) {
                mapped = animals.placement();
                feed.map(AnimalRegions.forCameras(plan.members(), mapped));
            }
            if (feed.wanted()) {
                feed.publish(CameraFrame.of(tick, world.shown()));
            }
        }
        counts = new AnimalRecords.Counts(tick, world.ids().size(), step.moved().size());
    }

    private void viewed(Set<Digest> members) {
        records.note("view", members.stream().map(plan.members()::indexOf).sorted().toList());
    }

    /** @return false if the process has been told to stop */
    private boolean begin(ChoamOwnershipLog log, OwnershipNode node, AnimalNode animals, NetworkNode member) {
        var all = Set.copyOf(plan.members());
        member.startView(again);
        if (!reach("view", () -> again ? member.members().contains(self) : member.members().equals(all))) {
            return false;
        }
        records.joined();
        member.choam().start();
        if (!reach("active", () -> member.choam().active())) {
            return false;
        }
        log.attach(member);
        node.attach(() -> GroupMember.members(member.view().getContext()), regions.placement(plan.members()));
        tick(node);
        if (!reach("open", node::open)) {
            return false;
        }
        if (!again) {
            populate(node);
            records.peopled();
        }
        // before that an animal could leave for a node that has not begun
        if (!reach("moving", () -> node.opened(all))) {
            return false;
        }
        moving = true;
        ticker.scheduleAtFixedRate(() -> sound(() -> sample(log, node, animals, member)), 1, 1, TimeUnit.SECONDS);
        return true;
    }

    private boolean reach(String phase, BooleanSupplier condition) {
        var deadline = clock.nanoTime() + starts.toNanos();
        try {
            while (!condition.getAsBoolean()) {
                if (clock.nanoTime() > deadline) {
                    throw new IllegalStateException("Not " + phase + " after " + starts);
                }
                if (stop.await(20, TimeUnit.MILLISECONDS)) {
                    return false;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        records.note("phase", phase);
        return true;
    }

    /** A node that cannot keep up leaves ticks out, so that its animals go slower and it does nothing in a rush later. */
    private void tick(OwnershipNode node) {
        var due = new AtomicLong(clock.nanoTime());
        ticker.scheduleAtFixedRate(() -> sound(() -> {
            var began = clock.nanoTime();
            var late = began - due.getAndAdd(TICK.toNanos());
            latest.accumulateAndGet(late, Math::max);
            if (late > MISSED.toNanos()) {
                skipped.incrementAndGet();
                return;
            }
            node.tick(() -> moving ? TICK.toMillis() / 1000.0 : 0);
            ticks.incrementAndGet();
            var took = clock.nanoTime() - began;
            busy.addAndGet(took);
            rest(pause(took));
        }), 0, TICK.toNanos(), TimeUnit.NANOSECONDS);
    }

    /**
     * How long to wait after a step that took so long, in ns. A step holds the lock that the log needs to take in a block.
     * With one long step after another the log falls behind, the node's lease runs out, and all its animals stand still.
     */
    static long pause(long took) {
        return Math.max(0, took / LOG_SHARE - Math.max(0, TICK.toNanos() - took));
    }

    private void rest(long nanos) {
        try {
            if (nanos > 0) {
                stop.await(nanos, TimeUnit.NANOSECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** A task that throws is not run again, so the node ends. */
    private void sound(Runnable task) {
        try {
            task.run();
        } catch (Throwable failure) {
            logger.error("Node {} ends", index, failure);
            failed = true;
            try {
                records.note("failed", failure.toString());
            } finally {
                stop.countDown();
            }
            throw failure;
        }
    }

    /** Every node makes the same animals, and creates those of its own regions. */
    private void populate(OwnershipNode node) {
        var hosts = new HashMap<Object, Digest>();
        regions.placement(plan.members()).forEach(e -> hosts.put(e.cell(), e.node()));
        var simulation = new PredatorPreyGridSimulation(config);
        try {
            for (var bubble : simulation.grid().getAllBubbles()) {
                for (var r : bubble.getAllEntityRecords()) {
                    var at = new Point3d(r.position());
                    if (self.equals(hosts.get(regions.cellAt(at)))) {
                        var state = new EntityState(at, r.velocity(), r.type(), r.sensingRadius(), r.addedBucket(), r.memory(),
                                                    EntityState.ContentKind.TYPE, r.type().name());
                        records.note("born", node.create(state).orElseThrow());
                    }
                }
            }
        } finally {
            simulation.close();
        }
    }

    /**
     * A node without a region asks for its share of them, as after a restart, or when it was so slow that the others took it
     * for dead. One that is to be taken out of the world gives all it has to the others instead.
     */
    private void share(OwnershipNode node) {
        if (Files.exists(AnimalPlan.node(directory, index).resolve(EMPTY))) {
            if (!emptying) {
                emptying = true;
                records.note("phase", "empty");
            }
            var left = node.regions();
            if (!left.isEmpty() && node.giving().isEmpty()) {
                records.note("giving", node.empty().size());
            } else if (left.isEmpty() && !emptied) {
                records.note("phase", "emptied");
            }
            emptied = left.isEmpty();
        } else {
            emptying = false;
            var now = clock.nanoTime();
            if (node.regions().isEmpty() && (asked == null || now - asked > ASK_AGAIN.toNanos())) {
                asked = now;
                records.note("filling", node.fill(self).size());
            }
        }
    }

    private void sample(ChoamOwnershipLog log, OwnershipNode node, AnimalNode animals, NetworkNode member) {
        CompletableFuture<Void> failure = member.failure();
        if (failure.isDone()) {
            throw new IllegalStateException("the log, or joining again, failed: "
                                            + (failure.isCompletedExceptionally() ? failure.exceptionNow() : null));
        }
        if (node.failure() != null) {
            throw new IllegalStateException("a block could not be applied: " + node.failure());
        }
        if (moving) {
            share(node);
        }
        if (moving && Files.exists(AnimalPlan.node(directory, index).resolve(REST))) {
            moving = false;
            resting = true;
            records.note("phase", "rest");
        }
        var made = Math.max(1, ticks.getAndSet(0));
        var now = counts;
        var decisions = node.takeDecisions().stream().sorted().toList();
        records.note("sample", "tick=" + now.tick() + " ticks=" + made + " skipped=" + skipped.getAndSet(0) + " held=" + now.held() + " ran=" + now.ran() + " tickMicros="
                               + busy.getAndSet(0) / made / 1_000 + " latestMs=" + latest.getAndSet(0) / 1_000_000
                               + " decisionMs=" + (decisions.isEmpty() ? "-" : decisions.get(decisions.size() / 2) / 1_000_000)
                               + " vacant=" + member.seats().map(s -> s.vacant().size()).orElse(-1));
        if (resting) {
            log.lock().lock();
            try {
                records.held(animals.ids());
            } finally {
                log.lock().unlock();
            }
        }
    }
}
