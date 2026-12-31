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
import com.hellblazer.delos.utils.Utils;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.consensus.choam.EntityHistory.Incarnation;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The world of {@link OwnershipSimulation} with each node in a process of its own, so that the nodes can be on different
 * machines. {@code simulation/doc/OWNERSHIP_NODES.md} says how to use it.
 *
 * <pre>
 * prepare DIR nodes=HOST:PORT,HOST:PORT,... [entities=N] [gossip=MS] ...   makes the plan and the nodes' identities
 * run DIR INDEX mode=form|join|resume [others-stopped=INDEX] [settle=SECONDS] [starts=SECONDS] [bind=HOST:PORT]
 *                                                                          is one node, until it is stopped or done
 * check DIR [clocks=MS] [absent=INDEX,...] [RECORDS...]                    puts the nodes' records together
 * </pre>
 *
 * A run ends when a file {@value #UNTIL} is put into the node's directory, which holds the instant at which the entities
 * are to stop. It has to be the same instant on every node. A file {@value #FILL} with the index of a node in it asks for
 * regions for that node, and a file {@value #EMPTY} asks the node to give its regions away. The node deletes these two and
 * writes down how many regions are to go.
 *
 * @author hal.hildebrand
 */
final class OwnershipNodeMain {

    /** The name of the file that says when a run ends. */
    static final String UNTIL = "until";
    static final String FILL  = "fill";
    static final String EMPTY = "empty";

    /** The file in a node's directory that says that it has been in the world. */
    private static final String JOINED = "joined";

    /** The share of ticks that are later than this is reported. */
    private static final long LATE_NANOS = 50_000_000L;

    private OwnershipNodeMain() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            usage();
        }
        var directory = Path.of(args[1]);
        var rest = Arrays.asList(args).subList(2, args.length);
        switch (args[0]) {
            case "prepare" -> prepare(directory, options(rest));
            case "run" -> {
                if (rest.isEmpty()) {
                    usage();
                }
                System.exit(new Running(directory, Integer.parseInt(rest.getFirst()),
                                        options(rest.subList(1, rest.size()))).run());
            }
            case "check" -> System.exit(check(directory, rest) ? 0 : 1);
            default -> usage();
        }
    }

    private static void usage() {
        System.err.println("usage: prepare DIR nodes=HOST:PORT,... [name=value...] | run DIR INDEX mode=form|join|resume"
                           + " [others-stopped=INDEX] [settle=SECONDS] [starts=SECONDS] [bind=HOST:PORT]"
                           + " | check DIR [clocks=MS] [absent=INDEX,...] [RECORDS...]");
        System.exit(64);
    }

    private static Map<String, String> options(List<String> args) {
        return new HashMap<>(args.stream().map(a -> a.split("=", 2)).collect(Collectors.toMap(a -> a[0], a -> {
            if (a.length < 2) {
                throw new IllegalArgumentException("Not name=value: " + a[0]);
            }
            return a[1];
        })));
    }

    private static void nothingLeft(Map<String, String> options) {
        if (!options.isEmpty()) {
            throw new IllegalArgumentException("Unknown options: " + options.keySet());
        }
    }

    private static int number(Map<String, String> options, String name, int otherwise) {
        var given = options.remove(name);
        return given == null ? otherwise : Integer.parseInt(given);
    }

    /**
     * Throws if the member has failed: its CHOAM has, or it could not join again after it was voted out. The node's sample
     * asks, and a task of a node that throws ends the node, as failed and with what was thrown in its records.
     */
    static void requireUp(NetworkNode member) {
        var failure = member.failure();
        if (failure.isDone()) {
            var why = failure.isCompletedExceptionally() ? failure.exceptionNow() : null;
            throw new IllegalStateException(
            "CHOAM, or joining again, failed: " + why + "; " + member.choam().logState(), why);
        }
    }

    static void prepare(Path directory, Map<String, String> options) throws IOException {
        if (WorldPlan.isIn(directory)) {
            throw new IllegalStateException("There is a plan in " + directory);
        }
        var endpoints = List.of(options.remove("nodes").split(","));
        if (endpoints.size() < 4 || endpoints.stream().distinct().count() < endpoints.size()) {
            throw new IllegalArgumentException("At least four nodes, at different endpoints: " + endpoints);
        }
        var usual = WorldPlan.of(List.of(), number(options, "entities", 40 * endpoints.size()));
        var speed = options.remove("speed");
        var flockRadius = options.remove("flockRadius");
        int gossip = number(options, "gossip", usual.gossip());
        var settings = new WorldPlan(List.of(), usual.entities(), speed == null ? usual.speed() : Double.parseDouble(speed),
                                     number(options, "tick", usual.tick()), number(options, "timeout", usual.timeout()),
                                     number(options, "viewGossip", usual.viewGossip()),
                                     gossip, number(options, "broadcast", gossip), number(options, "batch", usual.batch()),
                                     number(options, "epochLength", usual.epochLength()),
                                     number(options, "epochs", usual.epochs()),
                                     number(options, "unitTimeout", usual.unitTimeout()),
                                     number(options, "checkpointDelta", usual.checkpointDelta()),
                                     number(options, "slowestPace", usual.slowestPace()),
                                     number(options, "flocks", usual.flocks()),
                                     flockRadius == null ? usual.flockRadius() : Double.parseDouble(flockRadius),
                                     number(options, "lease", usual.lease()),
                                     usual.name());
        nothingLeft(options);
        Files.createDirectories(directory);
        settings.withSites(WorldPlan.identities(directory, endpoints)).write(directory);
    }

    private static boolean check(Path directory, List<String> rest) throws IOException {
        var plan = WorldPlan.read(directory);
        var named = rest.stream().filter(a -> !a.contains("=")).map(Path::of).toList();
        var options = options(rest.stream().filter(a -> a.contains("=")).toList());
        var clocks = Duration.ofMillis(number(options, "clocks", 100));
        var gone = options.remove("absent");
        var absent = gone == null ? Set.<Integer>of() : Arrays.stream(gone.split(",")).map(Integer::valueOf).collect(Collectors.toSet());
        nothingLeft(options);
        var records = new ArrayList<>(named);
        for (int i = 0; named.isEmpty() && i < plan.sites().size(); i++) {
            records.add(directory.resolve("node-" + i));
        }
        var outcome = RecordCheck.check(plan, records, clocks, absent);
        System.out.println(outcome.report());
        System.out.printf("entities: created=%d run at the end=%d waiting for a node that is not there=%d never moved and gone=%d%n",
                          outcome.created(), outcome.running(), outcome.waiting(), outcome.gone());
        System.out.println("violations: " + outcome.violations().size());
        outcome.violations().stream().limit(20).forEach(v -> System.out.println("  " + v));
        return outcome.violations().isEmpty();
    }

    /** One start of one node. */
    private static final class Running {
        private final WorldPlan                plan;
        private final int                      index;
        private final Path                     directory;
        private final String                   bind;
        private final Duration                 settle;
        private final Duration                 starts;
        private final int                      start;
        /** What the deployment says of this start. */
        private final NodeStart                told;
        private final NodeRecords              records;
        private final Digest                   self;
        private final CountDownLatch           stop     = new CountDownLatch(1);
        private final CountDownLatch           stopped  = new CountDownLatch(1);
        private final ScheduledExecutorService ticker   = Executors.newScheduledThreadPool(2);
        private final AtomicLong               ticks    = new AtomicLong();
        private final AtomicLong               late     = new AtomicLong();
        private final AtomicLong               latest   = new AtomicLong();
        private final AtomicLong               threadLate = new AtomicLong();
        private volatile boolean               moving;
        private volatile NetworkNode           network;
        private volatile MemberReports         reports;
        private volatile boolean               failed;
        /** Why the file that ends the run could not be read the last time, so that it is said once. */
        private       String                   unreadable;
        private       Optional<NetworkNode.Seats> seats = Optional.empty();
        private       long                     sampledAt;
        private       long                     cpuAt;
        private       long[]                   trafficAt;

        private Running(Path world, int index, Map<String, String> options) throws IOException {
            this.plan = WorldPlan.read(world);
            this.index = index;
            this.directory = world.resolve("node-" + index);
            this.self = plan.sites().get(index).id();
            this.told = NodeStart.from(options, plan.sites().size());
            this.bind = options.remove("bind");
            this.settle = Duration.ofSeconds(number(options, "settle", 30));
            this.starts = Duration.ofSeconds(number(options, "starts", 120));
            nothingLeft(options);
            // before anything here is made or opened: with its store set aside, such a node would make its entities again
            if (told.mode() == NetworkNode.StartMode.FORM && Files.exists(directory.resolve(JOINED))) {
                throw new IllegalStateException(
                "Told to form a new world, and node " + index + " has been in this world");
            }
            int past = 0;
            while (Files.exists(directory.resolve("records-" + past + ".jsonl"))) {
                past++;
            }
            this.start = past;
            this.records = new NodeRecords(directory, start);
        }

        /** @return what the process is to end with: 0 if it did what it was told to */
        private int run() throws InterruptedException {
            records.write("start", "node", index, "start", start, "member", self.toString(), "cores",
                          Runtime.getRuntime().availableProcessors());
            Runtime.getRuntime().addShutdownHook(new Thread(this::stopNow));
            try {
                return live();
            } catch (RuntimeException | Error e) {
                e.printStackTrace();
                return 1;
            } finally {
                records.close();
                stopped.countDown();
            }
        }

        /** What a TERM does: the ends of the stints are written, and the process ends as it is. */
        private void stopNow() {
            stop.countDown();
            try {
                stopped.await(NetworkNode.CLOSE_WAITS.plusSeconds(20).toSeconds(), TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private int live() throws InterruptedException {
            // CHOAM's Session keeps what it knows of its transactions in the user's home
            System.setProperty("user.home", directory.toAbsolutePath().toString());
            var files = directory.resolve("executor-" + start);
            try {
                Files.createDirectories(files);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            var log = new ChoamOwnershipLog(files, Duration.ofMillis(plan.timeout()));
            PointNode node = null;
            NetworkNode member = null;
            try {
                node = new PointNode(records, new Incarnation(self, start), log, new SecureRandom().nextLong(),
                                         PointNode.Fault.NONE, this::send, steering(), plan.recovery());
                var receiver = node;
                // the identity first: it holds the directory against a second process of this node
                var identity = DiskIdentity.load(WorldPlan.keys(directory), new SecureRandom(),
                                                 WatchedIdentity.PASSWORD);
                told.prepare(directory);
                member = new NetworkNode(plan.group(), index, identity.member(), directory, bind, told.mode(),
                                         NetworkNode.Rejoin.STANDARD, log, this::viewed,
                                         (from, message) -> sound(() -> receiver.receive(from, message)),
                                         () -> records.write("votedOut"), Clock.system());
                network = member;
                reports = new MemberReports(member::behindTheStores, member::halted,
                                            (what, value) -> records.write(what, "value", value));
                if (begin(node, member)) {
                    end(node);
                }
            } catch (RuntimeException | Error e) {
                records.violation("the node could not go on: " + e); // before the records are closed
                throw e;
            } finally {
                moving = false;
                if (node != null) {
                    node.stop();
                }
                ticker.shutdownNow();
                ticker.awaitTermination(5, TimeUnit.SECONDS);
                records.close();
                if (member != null) {
                    member.close();
                }
            }
            return failed ? 1 : 0;
        }

        /** The node ticks and applies blocks only once there is a network. */
        private void send(Digest from, Digest target, byte[] message) {
            network.send(target, message);
        }

        private void viewed(Set<Digest> members) {
            records.write("view", "nodes", indices(members));
        }

        /** Write down the committee whenever there is a new one. */
        private void committee(NetworkNode member) {
            var now = member.seats();
            if (!now.equals(seats)) {
                seats = now;
                now.ifPresent(s -> records.write("committee", "height", s.height(), "seated", indices(s.seated()),
                                                 "vacant", indices(s.vacant())));
            }
        }

        private List<Integer> indices(Set<Digest> members) {
            return members.stream().map(plan.members()::indexOf).sorted().toList();
        }

        /** @return whether the entities move now; not if the process has been told to stop */
        private boolean begin(PointNode node, NetworkNode member) {
            var all = Set.copyOf(plan.members());
            var forms = told.mode() == NetworkNode.StartMode.FORM; // then it makes its entities
            told.startView(member);
            BooleanSupplier there = () -> (forms ? member.members().equals(all) : member.members().contains(self))
                                          && told.goesOnFrom(member.members().size(), all.size());
            if (!reach("view", there, () -> told.noViewBecause(member.members().size(), all.size()))) {
                return false;
            }
            try {
                Files.writeString(directory.resolve(JOINED), "");
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            told.choamStarts(directory);
            member.choam().start();
            if (!reach("active", () -> member.choam().active())) {
                return false;
            }
            node.attach(member, space());
            tick(node);
            if (!reach("open", node::open)) {
                return false;
            }
            if (forms) {
                records.created(populate(node));
            }
            // before that an entity could leave for a node that has not begun
            if (!reach("moving", () -> node.opened(all))) {
                return false;
            }
            node.beginMeasuring();
            sampledAt = System.nanoTime();
            cpuAt = system().getProcessCpuTime();
            trafficAt = traffic();
            // the first call has nothing to compare with, and the ticks so far were those of a node that starts
            system().getCpuLoad();
            ticks.set(0);
            late.set(0);
            latest.set(0);
            moving = true;
            ticker.scheduleAtFixedRate(() -> sound(() -> sample(node, member)), 5, 5, TimeUnit.SECONDS);
            ticker.scheduleAtFixedRate(() -> sound(() -> committee(member)), 0, 200, TimeUnit.MILLISECONDS);
            ticker.scheduleAtFixedRate(this::probe, 0, 200, TimeUnit.MILLISECONDS);
            ticker.scheduleAtFixedRate(() -> sound(records::sweep), 1, 1, TimeUnit.SECONDS);
            return true;
        }

        private PointNode.Steering steering() {
            return plan.flocks() == 0 ? PointNode.Steering.NONE
                                      : new Flocks(plan.flocks(), plan.flockRadius(), plan.speed(), Clock.system());
        }

        private OwnershipSpace space() {
            return new OwnershipSpace(plan.members());
        }

        /** @return false if the process has been told to stop */
        private boolean reach(String phase, BooleanSupplier condition) {
            return reach(phase, condition, () -> "");
        }

        /** @param why what to add to the failure if the node never gets there */
        private boolean reach(String phase, BooleanSupplier condition, Supplier<String> why) {
            // a node that is behind the others' stores, or has halted, may never get there, and says so meanwhile
            var reached = reports.watching(condition);
            var there = Utils.waitForCondition((int) starts.toMillis(), 20,
                                               () -> stop.getCount() == 0 || reached.getAsBoolean());
            if (!there) {
                throw new IllegalStateException("Not " + phase + " after " + starts + why.get());
            }
            if (stop.getCount() == 0) {
                return false;
            }
            records.phase(phase);
            return true;
        }

        private void tick(PointNode node) {
            var period = Duration.ofMillis(plan.tick()).toNanos();
            var due = new AtomicLong(System.nanoTime());
            ticker.scheduleAtFixedRate(() -> sound(() -> {
                var behind = System.nanoTime() - due.getAndAdd(period);
                ticks.incrementAndGet();
                if (behind > LATE_NANOS) {
                    late.incrementAndGet();
                }
                latest.accumulateAndGet(behind, Math::max);
                node.tick(() -> moving ? period / 1e9 : 0);
            }), 0, period, TimeUnit.NANOSECONDS);
        }

        /** A task that throws is not run again, so the node ends, and its records say why if they can still be written. */
        private void sound(Runnable task) {
            try {
                task.run();
            } catch (Throwable failure) {
                failure.printStackTrace();
                failed = true;
                try {
                    records.violation("a task of the node failed: " + failure);
                } finally {
                    stop.countDown(); // the records are closed after this
                }
                throw failure;
            }
        }

        /** The entities of this node's region. Every node goes through the same ones, and creates its own. */
        private Set<String> populate(PointNode node) {
            var space = space();
            var hosts = new HashMap<Object, Digest>();
            space.placement().forEach(e -> hosts.put(e.cell(), e.node()));
            var random = new Random(7);
            var created = new HashSet<String>();
            for (int i = 0; i < plan.entities(); i++) {
                var at = new Point3d(random.nextDouble(), random.nextDouble(), random.nextDouble());
                at.scale(OwnershipSpace.EDGE - 1);
                var velocity = new Vector3f(speed(random), speed(random), speed(random));
                if (hosts.get(space.cellAt(at)).equals(self)) {
                    created.add(node.create(at, velocity));
                }
            }
            return created;
        }

        private float speed(Random random) {
            return (float) ((2 * random.nextDouble() - 1) * plan.speed() * OwnershipSpace.EDGE);
        }

        private void probe() {
            var asked = System.nanoTime();
            Thread.ofVirtual().start(() -> threadLate.accumulateAndGet(System.nanoTime() - asked, Math::max));
        }

        private void sample(PointNode node, NetworkNode member) {
            reports.look();
            var now = System.nanoTime();
            var cpu = system().getProcessCpuTime();
            var traffic = traffic();
            var seconds = (now - sampledAt) / 1e9;
            var machine = system().getCpuLoad();
            var known = traffic != null && trafficAt != null;
            records.write("sample", "seconds", seconds, "ticks", ticks.getAndSet(0), "late", late.getAndSet(0), "latest",
                          latest.getAndSet(0) / 1_000_000, "threadLate", threadLate.getAndSet(0) / 1_000_000, "cpu",
                          (cpu - cpuAt) / 1e7 / seconds / Runtime.getRuntime().availableProcessors(), "machine",
                          machine < 0 ? null : 100 * machine, "heap",
                          (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) >> 20, "in",
                          known ? traffic[0] - trafficAt[0] : null, "out", known ? traffic[1] - trafficAt[1] : null,
                          "decisions", node.takeDecisions().stream().map(d -> d / 1_000_000).toList(), "undecided",
                          node.movesUndecided());
            sampledAt = now;
            cpuAt = cpu;
            trafficAt = traffic;
            if (node.failure() != null) {
                throw new IllegalStateException("a batch could not be applied: " + node.failure());
            }
            requireUp(member);
        }

        /** The bytes received and sent on all interfaces but the loopback, or null where the system does not tell. */
        private static long[] traffic() {
            var source = Path.of("/proc/net/dev");
            if (!Files.exists(source)) {
                return null;
            }
            try {
                var sum = new long[2];
                Files.readAllLines(source).stream().filter(l -> l.contains(":")).forEach(l -> {
                    var name = l.substring(0, l.indexOf(':')).trim();
                    var fields = l.substring(l.indexOf(':') + 1).trim().split("\\s+");
                    if (!name.equals("lo")) {
                        sum[0] += Long.parseLong(fields[0]);
                        sum[1] += Long.parseLong(fields[8]);
                    }
                });
                return sum;
            } catch (IOException e) {
                return null;
            }
        }

        /** At the end all nodes stop the entities at one moment, and later write at one moment what they hold. */
        private void end(PointNode node) throws InterruptedException {
            var until = until();
            while (until == null) {
                if (stop.await(100, TimeUnit.MILLISECONDS)) {
                    return;
                }
                moveRegions(node.node());
                until = until();
            }
            if (awaitStop(until)) {
                return;
            }
            moving = false;
            records.phase("still");
            // so that every node holds the same maps when it writes them down
            if (awaitStop(until.plus(settle).minusMillis(plan.lease() / 2))) {
                return;
            }
            node.quiet();
            if (awaitStop(until.plus(settle))) {
                return;
            }
            var glance = node.glance();
            var owners = new TreeMap<String, Integer>();
            var awaited = new TreeMap<String, Integer>();
            glance.owned().forEach((id, owned) -> {
                owners.put(id, plan.members().indexOf(owned.owner()));
                if (owned.awaited() != null) {
                    awaited.put(id, plan.members().indexOf(owned.awaited().from()));
                }
            });
            records.write("final", "height", glance.height(), "maps",
                          DigestAlgorithm.DEFAULT.digest(glance.maps()).toString(), "undecided", glance.undecided(),
                          "running", glance.running(), "owners", owners, "awaited", awaited, "outside",
                          glance.outside().stream().map(plan.members()::indexOf).distinct().toList());
            // the others have still to write theirs, and need a group until then
            stop.await(5, TimeUnit.SECONDS);
        }

        /** Do what the files {@link #FILL} and {@link #EMPTY} ask for, once. */
        private void moveRegions(OwnershipNode node) {
            var fill = directory.resolve(FILL);
            var empty = directory.resolve(EMPTY);
            try {
                if (Files.exists(fill)) {
                    var asked = Files.readString(fill).trim();
                    Files.delete(fill);
                    var to = plan.members().get(Integer.parseInt(asked));
                    records.write("fill", "node", plan.members().indexOf(to), "regions", node.fill(to).size());
                }
                if (Files.exists(empty)) {
                    Files.delete(empty);
                    records.write("empty", "regions", node.empty().size());
                }
            } catch (NumberFormatException | IndexOutOfBoundsException e) {
                System.err.println("Going on, as " + fill + " named no node: " + e);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        /** The instant in the file that ends the run, or null while there is none: it may be read as it is written. */
        private Instant until() {
            var file = directory.resolve(UNTIL);
            try {
                return Files.exists(file) ? Instant.parse(Files.readString(file).trim()) : null;
            } catch (IOException | DateTimeParseException e) {
                if (!e.toString().equals(unreadable)) {
                    unreadable = e.toString();
                    System.err.println("Going on, as " + file + " has no instant in it: " + unreadable);
                }
                return null;
            }
        }

        /** Wait until then; returns true at once if the process has been told to stop. */
        private boolean awaitStop(Instant then) throws InterruptedException {
            return stop.await(Math.max(0, Duration.between(Instant.now(), then).toMillis()), TimeUnit.MILLISECONDS);
        }

        private static com.sun.management.OperatingSystemMXBean system() {
            return (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        }
    }
}
