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
import com.hellblazer.luciferase.simulation.consensus.choam.MemberReports;
import com.hellblazer.luciferase.simulation.consensus.choam.NetworkNode;
import com.hellblazer.luciferase.simulation.consensus.choam.NodeStart;
import com.hellblazer.luciferase.simulation.consensus.choam.OwnershipNode;
import com.hellblazer.luciferase.simulation.consensus.choam.StateMail;
import com.hellblazer.luciferase.simulation.consensus.ownership.EntityState;
import com.hellblazer.luciferase.simulation.consensus.ownership.PlacementEntry;
import com.hellblazer.luciferase.simulation.consensus.ownership.RegionState;
import com.hellblazer.luciferase.simulation.consensus.ownership.SavePart;
import com.hellblazer.luciferase.simulation.consensus.ownership.SavedWorld;
import com.hellblazer.luciferase.simulation.persistence.SaveRetention;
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
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * One node of the predator/prey world, as a process of its own.
 *
 * <pre>
 * prepare DIR nodes=HOST:PORT,HOST:PORT,... [from=SAVE] [setting=value ...]   makes the plan and the nodes' identities
 * run DIR INDEX mode=form|join|resume [others-stopped=INDEX] [bind=HOST:PORT] [starts=SECONDS] [camera=FILE]
 *                                                                 is one node, until it is stopped
 * check DIR [absent=INDEX,...]                                    whether an animal was lost or doubled
 * complete SAVES [mark=NAME]                                      makes saves of the parts of all nodes
 * clear SAVES                                                     deletes the old ones there ({@link SaveRetention})
 * </pre>
 *
 * A node may be stopped and run again, and each start says which it is ({@link NodeStart}). {@code mode=form} is the first
 * start of a world, and of a node whose first start ended before it had joined the others. {@code mode=resume} is a node
 * that kept its directory. {@code mode=join} is a node whose block store has been set aside ({@code blocks} and
 * {@code blocks.consensus}): it gets the log from the others. When all the nodes have stopped, each is run with
 * {@code others-stopped=INDEX} as well, that once, naming the same node on all of them, one that kept its store: it starts
 * the view again. A node that was stopped after it had joined the others and before it had made its animals cannot be run
 * again: prepare a new world, from a save if there is one.
 * {@code camera} is a socket file, at which a camera server on the same machine can follow the animals of this node.
 * A machine needs the plan and the directory of its own node only. The animals stand still from when a file
 * {@value #REST} is in the node's directory: with that on all nodes, and some seconds later, their records can be checked.
 * With a file {@value #EMPTY} there the node gives its animals to the others, for the machine to be taken out.
 * <p>
 * Every few minutes each node writes its part of a save ({@link AnimalSaves}). A file {@value StopFile#STOP} in the directory
 * of one node stops the whole world with a last save, and it goes on once that file is taken away. To stop a process does
 * neither.
 */
public final class AnimalNodeMain {

    private static final Logger   logger    = LoggerFactory.getLogger(AnimalNodeMain.class);
    static final String           REST      = "rest";
    static final String           EMPTY     = "empty";
    /** As long as the other nodes go on being asked for the regions of one request. */
    private static final Duration ASK_AGAIN = Duration.ofSeconds(30);
    private static final String   ANIMALS   = "luciferase.simulation.Animals";
    private static final int      CELL_EDGE = 512;
    /** As in RDR-025, "Distance limit", for cells of 512. */
    private static final float    DISTANCE_LIMIT = 74;
    private static final Duration TICK      = Duration.ofMillis(PredatorPreyGridSimulation.TICK_MS);

    /** What a TERM waits for the node to end: for {@link NetworkNode#close}, for its ticks and its saves, with room. */
    private static final Duration ENDS      = NetworkNode.CLOSE_WAITS.plusSeconds(20);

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
    private final NodeStart                told;
    private final boolean                  again;
    private final AnimalRecords            records;
    /** What the world begins from, or null. */
    private final SavedWorld               save;
    private final Config                   config;
    private final AnimalSaves              saves;
    private final StopFile                 stopFile;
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
    /** The world stood still after a last save when this was last looked at. */
    private          boolean               stood;
    private volatile MemberReports         reports;
    /** The regions that were in this node's part of the newest save. */
    private volatile Set<UUID>             inPart = Set.of();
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
        this.told = NodeStart.from(options, plan.members().size());
        this.bind = options.remove("bind");
        this.starts = Duration.ofSeconds(Long.parseLong(options.getOrDefault("starts", "120")));
        options.remove("starts");
        var file = options.remove("camera");
        this.camera = file == null ? null : Path.of(file);
        refuse(options);
        var home = AnimalPlan.node(world, index);
        // read before anything there is made, deleted or opened, so that a start that is refused leaves it as it was
        this.again = AnimalRecords.again(home);
        if (again && told.mode() == NetworkNode.StartMode.FORM) {
            throw new IllegalStateException("Told to form a new world, and node " + index + " has been in this one");
        }
        this.records = new AnimalRecords(home, clock);
        this.save = plan.save(world).orElse(null);
        this.config = plan.config(Optional.ofNullable(save), world);
        this.saves = new AnimalSaves(AnimalPlan.node(world, index),
                                     PredatorPreyGridSimulation.recordOf(config).toByteString(), records::note, clock);
        this.stopFile = new StopFile(AnimalPlan.node(world, index), clock);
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
                var from = options.remove("from");
                Files.createDirectories(directory);
                AnimalPlan.prepare(directory, List.of(nodes.split(",")), options, from == null ? null : Path.of(from));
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
                var plan = AnimalPlan.read(directory);
                var first = plan.save(directory).map(s -> s.entities().keySet()).orElse(Set.of());
                var outcome = AnimalRecords.check(directory, plan.members().size(), without, first);
                System.out.println(outcome);
                System.exit(outcome.sound() ? 0 : 1);
            }
            case "complete" -> {
                var options = options(rest);
                var mark = options.remove("mark");
                refuse(options);
                System.exit(complete(directory, mark) ? 0 : 1);
            }
            case "clear" -> {
                refuse(options(rest));
                SaveRetention.clear(directory).forEach(name -> System.out.println("cleared " + name));
            }
            default -> usage();
        }
    }

    /** @return whether that mark is a save now, or the newest if none is named */
    private static boolean complete(Path directory, String mark) throws IOException {
        var found = AnimalSaves.complete(directory);
        found.forEach((name, it) -> System.out.println((it.save() ? "save " : "no save ") + name + " " + it.what()));
        var asked = mark != null ? found.get(mark) : found.isEmpty() ? null : found.lastEntry().getValue();
        if (asked == null) {
            System.out.println("no part of " + (mark == null ? "any save" : mark) + " in " + directory);
        }
        return asked != null && asked.save();
    }

    private static void usage() {
        System.err.println("usage: prepare DIR nodes=HOST:PORT,... [from=SAVE] [setting=value...]"
                           + " | run DIR INDEX mode=form|join|resume [others-stopped=INDEX] [bind=HOST:PORT]"
                           + " [starts=SECONDS] [camera=FILE] | check DIR [absent=INDEX,...] | complete SAVES [mark=NAME]"
                           + " | clear SAVES");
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
            ended.await(ENDS.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void live() throws InterruptedException {
        var home = AnimalPlan.node(directory, index);
        // CHOAM's Session keeps what it knows of its transactions in the user's home
        System.setProperty("user.home", home.toAbsolutePath().toString());
        Path blocks;
        try {
            blocks = Files.createDirectories(home.resolve("executor-" + records.start()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        var log = new ChoamOwnershipLog(blocks, plan.time("timeout"));
        var settings = new AnimalWorld.Settings(config.seed(), config.worldSize(), config.ecology(), TICK.toMillis() / 1000f,
                                                DemoScale.HUNTER_BURST, DISTANCE_LIMIT, plan.number("lag"), plan.number("patience"));
        long run = clock.currentTimeMillis();
        animals = new AnimalNode(self, run, 0, settings,
                                     PredatorPreyGridSimulation.behaviours(config), regions, this::tell, this::stepped);
        var node = new OwnershipNode(self, log, animals, (from, to, message) -> network.send(to, message), plan.recovery(),
                                     plan.saves(), new SecureRandom().nextLong(), clock, new OwnershipNode.Watch() {
            @Override
            public void over(Digest gone, long run) {
                records.note("over", plan.members().indexOf(gone));
            }

            @Override
            public void saved(SavePart part) {
                inPart = part.held().regions().stream().map(RegionState::region).collect(Collectors.toSet());
                saves.write(part);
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
            // the identity first: it holds the directory against a second process of this node
            var identity = AnimalPlan.identity(directory, index);
            told.prepare(home);
            member = new NetworkNode(plan.group(), index, identity.member(), home, bind, told.mode(),
                                     NetworkNode.Rejoin.STANDARD, log,
                                     this::viewed, (from, message) -> sound(() -> node.receive(from, message)),
                                     () -> records.note("votedOut", ""), clock);
            network = member;
            reports = new MemberReports(member::behindTheStores, member::halted, records::note);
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
            saves.close();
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
        told.startView(member);
        BooleanSupplier there = () -> (again ? member.members().contains(self) : member.members().equals(all))
                                      && told.goesOnFrom(member.members().size(), all.size());
        if (!reach("view", there, () -> told.noViewBecause(member.members().size(), all.size()))) {
            return false;
        }
        if (save != null) {
            records.peopled(); // the others would take them from the save in its stead
        }
        records.joined();
        told.choamStarts(AnimalPlan.node(directory, index));
        member.choam().start();
        if (!reach("active", () -> member.choam().active())) {
            return false;
        }
        log.attach(member);
        node.attach(() -> GroupMember.members(member.view().getContext()), regions.placement(plan.members()), save);
        tick(node);
        if (!reach("open", node::open)) {
            return false;
        }
        if (save != null) {
            if (!reach("loaded", () -> !node.loading())) {
                return false;
            }
        } else if (!again) {
            populate(node);
            records.peopled();
        }
        // before that an animal could leave for a node that has not begun
        if (!reach("moving", () -> node.opened(all))) {
            return false;
        }
        if (!node.standing()) {
            saves.goesOn(); // it may have gone on while this node was down
        }
        moving = true;
        ticker.scheduleAtFixedRate(() -> sound(() -> sample(log, node, animals, member)), 1, 1, TimeUnit.SECONDS);
        return true;
    }

    private boolean reach(String phase, BooleanSupplier condition) {
        return reach(phase, condition, () -> "");
    }

    /** @param why what to add to the failure if the node never gets there */
    private boolean reach(String phase, BooleanSupplier condition, Supplier<String> why) {
        var deadline = clock.nanoTime() + starts.toNanos();
        // a node that is behind the others' stores, or has halted, may never get there, and says so meanwhile
        var reached = reports.watching(condition);
        try {
            while (!reached.getAsBoolean()) {
                if (clock.nanoTime() > deadline) {
                    throw new IllegalStateException("Not " + phase + " after " + starts + why.get());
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

    private void stopOrGoOn(OwnershipNode node, boolean stands) {
        try {
            switch (stopFile.look(stands)) {
                case STAND_STILL -> {
                    records.note("phase", "stopping");
                    node.standStill();
                }
                case GO_ON -> {
                    records.note("phase", "goingOn");
                    node.goOnAgain();
                }
                case COMPLAIN -> records.note("notStopped", "the log has not taken the stop in: does it have a majority?");
                case NOTHING -> {
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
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
        reports.look();
        boolean stands = node.standing();
        if (stands != stood) {
            stood = stands;
            records.note("phase", stands ? "standing" : "going");
            if (!stands) {
                saves.goesOn();
                records.moving();
            }
        }
        stopOrGoOn(node, stands);
        if (stands && node.open() && !inPart.containsAll(node.regions())) {
            // A node died before the stop, or after it. That save may lack what this one has now, so there has to be another.
            records.note("phase", "savingAgain");
            node.save();
        }
        if (moving && !stands) {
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
        if (resting || stands) {
            log.lock().lock();
            try {
                records.held(animals.ids());
            } finally {
                log.lock().unlock();
            }
        }
    }
}
