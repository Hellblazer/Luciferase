/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.utils.Utils;
import com.hellblazer.luciferase.simulation.consensus.choam.EntityHistory.Incarnation;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipMap;
import com.hellblazer.luciferase.simulation.consensus.ownership.SavePart;
import com.hellblazer.luciferase.simulation.consensus.ownership.SavedWorld;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * A world of moving entities on the nodes of a {@link ChoamCluster}: Fireflies views, one CHOAM log, and on each node
 * the ownership maps and rules of RDR-025. Entities that walk into another node's region change owner through the log.
 * All nodes share one JVM, so times are those of this machine under this load; {@link #report} has figures for both.
 * What a node leaves out is in {@link PointNode}. A node starts again only after the others have left it out.
 *
 * @author hal.hildebrand
 */
final class OwnershipSimulation implements AutoCloseable {

    /**
     * @param nodes     how many nodes, at least four
     * @param entities  how many entities, over all nodes
     * @param speed     the most an entity moves in a second, as a part of the world's edge
     * @param tick      the time between two ticks of a node
     * @param roundTrip the time added to each call between two nodes
     * @param timeout   how long one submission may take before it is made again
     * @param start     how long the views, the chain and the nodes' runs may each take to start
     * @param choam     the settings of CHOAM
     * @param fault     what every node does wrong
     * @param recovery  how the nodes take over from one that dies; null if they do not
     */
    record Settings(int nodes, int entities, double speed, Duration tick, Duration roundTrip, Duration timeout,
                    Duration start, ChoamSettings choam, PointNode.Fault fault, OwnershipNode.Recovery recovery) {

        static Settings of(int nodes, int entities) {
            return new Settings(nodes, entities, 0.1, Duration.ofMillis(50), Duration.ZERO, Duration.ofSeconds(5),
                                Duration.ofSeconds(30), ChoamSettings.standard(), PointNode.Fault.NONE, null);
        }

        Settings withRoundTrip(Duration roundTrip) {
            return new Settings(nodes, entities, speed, tick, roundTrip, timeout, start, choam, fault, recovery);
        }

        Settings withStart(Duration start) {
            return new Settings(nodes, entities, speed, tick, roundTrip, timeout, start, choam, fault, recovery);
        }

        Settings withRecovery(OwnershipNode.Recovery recovery) {
            return new Settings(nodes, entities, speed, tick, roundTrip, timeout, start, choam, fault, recovery);
        }

        Settings withFault(PointNode.Fault fault) {
            return new Settings(nodes, entities, speed, tick, roundTrip, timeout, start, choam, fault, recovery);
        }
    }

    /**
     * What the entities came to, once nothing waits for the log.
     *
     * @param waitingForAStoppedNode those whose owner has stopped, or the node that still owes their state
     */
    record Tally(int created, int inMap, int run, int waitingForAStoppedNode, int neverMovedAndGone) {
    }

    private final Settings                    settings;
    /** What the world begins from, or null. */
    private final SavedWorld                  load;
    private final EntityHistory               history    = new EntityHistory();
    private final PartitionableRouters        network    = new PartitionableRouters();
    private final DelayedRouters              delays;
    /** The present incarnation of each node; written by {@link ChoamCluster} as it makes a node. */
    private final Map<Digest, PointNode>  nodes      = new ConcurrentHashMap<>();
    private final List<PointNode>         past       = new ArrayList<>();
    /** Each entity and the incarnation that created it. */
    private final Map<String, Incarnation>    creators   = new HashMap<>();
    private final ConcurrentLinkedQueue<Long> late       = new ConcurrentLinkedQueue<>();
    /** How long new virtual threads waited before they ran: Delos's servers and submissions run on such threads. */
    private final ConcurrentLinkedQueue<Long> waits      = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Double> loads    = new ConcurrentLinkedQueue<>();
    private final Map<PointNode, ScheduledFuture<?>> ticking = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Throwable> broken = new ConcurrentLinkedQueue<>();
    private final ScheduledExecutorService    ticker;
    private final AtomicLong                  seeds      = new AtomicLong(42);
    private final OwnershipSpace              space;
    private final ChoamCluster                cluster;
    private volatile boolean                  moving;
    private       long                        startNanos;
    private       long                        begunAt;
    private       long                        cpuAtBegin;

    static OwnershipSimulation start(Path directory, Settings settings) throws InterruptedException {
        return start(directory, settings, null);
    }

    /** The same with the entities of a save; its other settings are those given. */
    static OwnershipSimulation start(Path directory, Settings settings, SavedWorld load) throws InterruptedException {
        return ChoamCluster.startOrClose(new OwnershipSimulation(directory, settings, load), OwnershipSimulation::start);
    }

    private OwnershipSimulation(Path directory, Settings settings, SavedWorld load) {
        this.settings = settings;
        this.load = load;
        this.delays = new DelayedRouters(network, settings.roundTrip());
        this.cluster = ChoamCluster.builder(directory)
                                   .members(settings.nodes())
                                   .settings(settings.choam())
                                   .routers(delays)
                                   .executors(this::executor)
                                   .build();
        this.space = new OwnershipSpace(cluster.nodes().stream().map(n -> n.member().getId()).toList());
        this.ticker = Executors.newScheduledThreadPool(Math.min(settings.nodes(),
                                                                Runtime.getRuntime().availableProcessors()));
    }

    private ClusterExecutor executor(Digest member, Path files) {
        var log = new ChoamOwnershipLog(files, settings.timeout());
        var before = nodes.get(member);
        var incarnation = new Incarnation(member, before == null ? 0 : before.incarnation().start() + 1);
        nodes.put(member, new PointNode(history, incarnation, log, seeds.getAndIncrement(),
                                            settings.fault(), this::carry, PointNode.Steering.NONE,
                                            settings.recovery()));
        return log;
    }

    /**
     * Brings a state message to the node that runs as the target when it arrives, half a round trip later. A split loses
     * it, as does a target that has stopped. Messages are not kept in order.
     */
    private void carry(Digest from, Digest target, byte[] message) {
        if (network.separates(from, target)) {
            return;
        }
        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(settings.roundTrip().dividedBy(2));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            try {
                nodes.get(target).receive(from, message);
            } catch (Throwable failure) {
                broken.add(failure);
            }
        });
    }

    private void start() throws InterruptedException {
        var starting = System.nanoTime();
        if (load != null) {
            // as if each had made its last step where the save has it: it must go on from there, whoever runs it
            load.entities().forEach((id, saved) -> {
                var at = saved.state().position();
                var by = nodes.get(host(at)).incarnation();
                creators.put(id, by);
                history.step(id, by, 0, at, at, starting);
            });
        }
        cluster.startViews(settings.start());
        cluster.startChoam();
        cluster.requireActive(settings.start());
        cluster.nodes().forEach(this::attach);
        require(await(settings.start(), () -> running().stream().allMatch(PointNode::open)),
                "The nodes' runs did not open");
        if (load == null) {
            populate();
        } else {
            require(await(settings.start(), () -> running().stream().noneMatch(PointNode::loading)),
                    "The world was not loaded");
        }
        nodes.values().forEach(PointNode::beginMeasuring);
        late.clear();
        ticker.scheduleAtFixedRate(this::sample, 0, 200, TimeUnit.MILLISECONDS);
        begunAt = System.nanoTime();
        startNanos = begunAt - starting;
        cpuAtBegin = processCpu();
        moving = true;
    }

    private void sample() {
        var load = system().getCpuLoad();
        if (load >= 0) {
            loads.add(load);
        }
        var asked = System.nanoTime();
        Thread.ofVirtual().start(() -> waits.add(System.nanoTime() - asked));
    }

    /** Begin the ticks of a node, spread over the length of one tick so that they do not all fall together. */
    private void attach(ChoamCluster.Node made) {
        var node = nodes.get(made.member().getId());
        node.attach(made, space, load);
        var period = settings.tick().toNanos();
        var first = period * made.index() / settings.nodes();
        var due = new AtomicLong(System.nanoTime() + first);
        ticking.put(node, ticker.scheduleAtFixedRate(() -> {
            late.add(System.nanoTime() - due.getAndAdd(period));
            try {
                node.tick(() -> moving ? period / 1e9 : 0);
            } catch (Throwable failure) {
                broken.add(failure);
                throw failure;
            }
        }, first, period, TimeUnit.NANOSECONDS));
    }

    /** Creates the entities at seeded places, each on the node whose region it is in. */
    private void populate() {
        var random = new Random(7);
        var hosts = new HashMap<Object, Digest>();
        space.placement().forEach(e -> hosts.put(e.cell(), e.node()));
        for (int i = 0; i < settings.entities(); i++) {
            var at = new Point3d(random.nextDouble(), random.nextDouble(), random.nextDouble());
            at.scale(OwnershipSpace.EDGE - 1);
            var node = nodes.get(hosts.get(space.cellAt(at)));
            creators.put(node.create(at, new Vector3f(speed(random), speed(random), speed(random))),
                         node.incarnation());
        }
    }

    private Digest host(Point3d at) {
        var cell = space.cellAt(at);
        return space.placement().stream().filter(e -> e.cell().equals(cell)).findFirst().orElseThrow().node();
    }

    /** Has the world stop with a last save, and returns the parts of the running nodes. */
    List<SavePart> standStill(Duration within) {
        running().getFirst().standStill();
        require(await(within, () -> running().stream().allMatch(PointNode::standing)), "The world did not stop: " + describe());
        return running().stream().flatMap(n -> n.parts().stream()).toList();
    }

    private float speed(Random random) {
        return (float) ((2 * random.nextDouble() - 1) * settings.speed() * OwnershipSpace.EDGE);
    }

    EntityHistory history() {
        return history;
    }

    ChoamCluster cluster() {
        return cluster;
    }

    /** The present node of the member at the index. */
    PointNode node(int index) {
        return nodes.get(cluster.node(index).member().getId());
    }

    /** The nodes that have not been stopped. */
    List<PointNode> running() {
        return cluster.running().stream().map(n -> nodes.get(n.member().getId())).toList();
    }

    /** Stop a node as a process that dies: what it holds in memory is gone. */
    void stop(int index) {
        var node = node(index);
        node.stop();
        ticking.remove(node).cancel(false);
        past.add(node);
        cluster.stop(index);
    }

    /** As {@link #stop}, at a moment at which a move of the node's waits for the log. */
    void stopWhileCrossing(int index, Duration within) {
        require(await(within, node(index)::stopWhileCrossing), "No entity was leaving the node");
        stop(index);
    }

    /**
     * Start a stopped node again under the same identity, with its block store kept, once the views of the others have
     * left it out. Returns when it is in their views again and its new run is open.
     */
    void restart(int index, Duration within) throws InterruptedException {
        awaitLeftOut(index, within);
        attach(cluster.restartFromStores(index, cluster.node(index).member()));
        require(cluster.awaitViews(within), "The node was not admitted again: " + describe());
        require(await(within, node(index)::open), "The node did not open a new run: " + describe());
    }

    /** Whether each entity runs on a node that is up, on any but the one at the index. */
    boolean allRunWithout(int index) {
        var without = node(index).incarnation().node();
        var run = new HashSet<String>();
        glances().forEach((node, glance) -> {
            if (!node.equals(without)) {
                run.addAll(glance.running());
            }
        });
        return run.containsAll(creators.keySet());
    }

    /** Wait until the views of the other running nodes have left out this one, which is stopped or cut off. */
    void awaitLeftOut(int index, Duration within) {
        var others = cluster.running().stream().filter(n -> n.index() != index).toList();
        require(cluster.awaitViews(others, within), "The others did not leave out the node: " + describe());
    }

    /**
     * Each other running node keeps one batch of moves to this one from the log, until {@link #submitTheBatchesKept}.
     * Returns when one of them has.
     */
    void keepMovesToFromTheLog(int index, Duration within) {
        var target = cluster.node(index).member().getId();
        var others = running().stream().filter(n -> !n.incarnation().node().equals(target)).toList();
        others.forEach(n -> n.keepOneBatchOfMovesTo(target));
        require(await(within, () -> others.stream().anyMatch(PointNode::keptABatch)),
                "No node had a move to keep: " + describe());
    }

    void submitTheBatchesKept() {
        running().forEach(PointNode::submitTheBatchKept);
    }

    /** How many withdrawals the running nodes have seen take effect. */
    int withdrawn() {
        return running().stream().mapToInt(PointNode::withdrawn).sum();
    }

    /** Cut these nodes off from the others. A node that has been left out joins again only by {@link #restart}. */
    void split(int... indices) {
        network.split(Arrays.stream(indices).mapToObj(i -> cluster.node(i).member().getId()).toList());
    }

    void heal() {
        network.heal();
    }

    /** How many calls between nodes have been held up by the round-trip time. */
    long delayedCalls() {
        return delays.delayed();
    }

    /** How often an entity has gone from one node to another. */
    int handovers() {
        return history.pauses().size();
    }

    static boolean await(Duration within, BooleanSupplier condition) {
        return Utils.waitForCondition((int) within.toMillis(), 5, condition::getAsBoolean);
    }

    /**
     * Stop the entities, and wait until the running nodes have applied the same log and nothing waits for it. Then every
     * entity that was ever created has to be accounted for: run by the node the map names, or by its creator if the map
     * has never held it, and by no other node.
     *
     * @throws AssertionError if the nodes do not settle in time, or an entity is not where it has to be
     */
    Tally settle(Duration within) {
        moving = false;
        // with leases the nodes go on submitting, so what is counted is the glance at which they had settled
        var settled = new AtomicReference<Map<Digest, OwnershipNode.Glance>>();
        require(await(within, () -> {
            var glances = glances();
            if (settled(glances)) {
                settled.set(glances);
            }
            return settled.get() != null;
        }), "The nodes did not settle: " + describe());
        return tally(settled.get());
    }

    private Map<Digest, OwnershipNode.Glance> glances() {
        var glances = new HashMap<Digest, OwnershipNode.Glance>();
        running().forEach(n -> glances.put(n.incarnation().node(), n.glance()));
        return glances;
    }

    private boolean settled(Map<Digest, OwnershipNode.Glance> glances) {
        var first = glances.values().iterator().next();
        return (settings.recovery() == null || glances.keySet().containsAll(first.hosts())) && running().stream().allMatch(PointNode::open) && glances.values()
                                                                          .stream()
                                                                          .allMatch(g -> g.undecided() == 0 && g.ticked()
                                                                                         && Arrays.equals(g.maps(),
                                                                                                          first.maps()))
               // the state that a stopped node owes, or is owed, comes when it has started again
               && first.owned().values().stream()
                       .map(OwnershipSimulation::between)
                       .noneMatch(b -> !b.isEmpty() && glances.keySet().containsAll(b))
               // an entity in the region of a stopped node stays with its source
               && glances.values().stream().noneMatch(g -> g.outside().stream().anyMatch(glances::containsKey));
    }

    /** The nodes between which the state of an entity is on its way; none if no state is awaited. */
    private static List<Digest> between(OwnershipMap.Owned owned) {
        return owned.awaited() == null ? List.of() : List.of(owned.awaited().from(), owned.owner());
    }

    private Tally tally(Map<Digest, OwnershipNode.Glance> glances) {
        var runners = new HashMap<String, List<Digest>>();
        glances.forEach((node, glance) -> glance.running()
                                                .forEach(id -> runners.computeIfAbsent(id, k -> new ArrayList<>(1))
                                                                      .add(node)));
        var map = glances.values().iterator().next().owned();
        var wrong = new ArrayList<String>();
        int waiting = 0, gone = 0;
        for (var each : creators.entrySet()) {
            var id = each.getKey();
            var by = each.getValue();
            var owned = map.get(id);
            var owner = owned == null ? by.node() : owned.owner();
            if (settings.recovery() != null) {
                // the others have taken over from every node that stopped, so each entity runs somewhere
                var on = runners.getOrDefault(id, List.of());
                if (on.size() != 1 || owned != null && !on.contains(owner)) {
                    wrong.add("%s runs on %s, and the map says %s".formatted(id, on, owned));
                }
                continue;
            }
            var held = glances.containsKey(owner) && (owned == null || glances.keySet().containsAll(between(owned)));
            List<Digest> expected;
            if (owned == null && !by.equals(nodes.get(by.node()).incarnation()) || owned == null && !held) {
                expected = List.of(); // it never moved, and its creator has stopped since (D6)
                gone++;
                if (history.moved(id)) {
                    wrong.add(id + " changed nodes and is in no map");
                }
            } else if (!held) {
                expected = List.of();
                waiting++;
            } else {
                expected = List.of(owner);
            }
            var actual = runners.getOrDefault(id, List.of());
            if (!actual.equals(expected)) {
                wrong.add("%s runs on %s and not on %s".formatted(id, actual, expected));
            }
        }
        var strangers = new HashSet<>(runners.keySet());
        strangers.addAll(map.keySet());
        strangers.removeAll(creators.keySet());
        strangers.forEach(id -> wrong.add(id + " was never created"));
        require(wrong.isEmpty(), wrong.size() + " entities are not where they have to be: " + wrong);
        return new Tally(creators.size(), map.size(), runners.size(), waiting, gone);
    }

    /** Fails if an entity was run twice, jumped, or a node could not go on. */
    void requireSound() {
        require(broken.isEmpty(), "A tick failed: " + broken);
        Stream.concat(past.stream(), nodes.values().stream())
              .forEach(n -> require(n.failure() == null, "A node could not apply a batch: " + n.failure()));
        cluster.running().forEach(n -> require(!n.failure().isDone(), "CHOAM failed: " + n.choam().logState()));
        var violations = history.violations();
        require(violations.isEmpty(), violations.size() + " violations: " + violations.stream().limit(10).toList());
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private String describe() {
        var lines = new StringBuilder();
        running().forEach(n -> {
            var glance = n.glance();
            lines.append("%n%s open=%s height=%d undecided=%d outside=%s running=%d".formatted(
            n.incarnation(), n.open(), glance.height(), glance.undecided(), glance.outside(),
            glance.running().size()));
            lines.append(" awaited=").append(glance.owned().values().stream().filter(o -> o.awaited() != null).count());
        });
        return lines + cluster.states();
    }

    /**
     * The times and the load since the entities began to move.
     * <p>
     * A decision runs from a batch's first submission to its being applied by the node that submitted it, and "untimed"
     * counts the batches for which that has not happened, or never will, their node having stopped. A pause is the time
     * between an entity's last step on one node and its first on the next, with any time for which either was away.
     * <p>
     * The times are those of the log, and not of the machine, only if the machine kept up: the ticks and new virtual
     * threads, on which Delos's servers run, were late by little, and there was CPU to spare. "This process" is its share
     * of the cores it has, and "the machine" the load of all that runs there, as the JVM sees it.
     */
    String report() {
        var seconds = (System.nanoTime() - begunAt) / 1e9;
        var decisions = new ArrayList<Long>();
        past.forEach(n -> decisions.addAll(n.decisions()));
        nodes.values().stream().filter(n -> !past.contains(n)).forEach(n -> decisions.addAll(n.decisions()));
        var cores = Runtime.getRuntime().availableProcessors();
        return ("nodes=%d committee=%d entities=%d roundTrip=%dms tick=%dms cores=%d started in %.1fs, seconds=%.1f handovers=%d (%.1f/s) "
        + "rewound=%d motion lost %s batches=%d untimed=%d decision %s pause %s tick late by %s virtual thread late by %s "
        + "cpu: this process %.0f%%, the machine %.0f%%, heap=%dMB").formatted(
        settings.nodes(), cluster.founding().founders().size(), settings.entities(), settings.roundTrip().toMillis(),
        settings.tick().toMillis(), cores, startNanos / 1e9, seconds, handovers(), handovers() / seconds, history.rewound(), quantiles(history.undone()),
        decisions.size(), Stream.concat(past.stream(), nodes.values().stream()).distinct().mapToInt(PointNode::untimed).sum(),
        quantiles(decisions), quantiles(history.pauses()), quantiles(new ArrayList<>(late)),
        quantiles(new ArrayList<>(waits)), 100 * (processCpu() - cpuAtBegin) / 1e9 / seconds / cores,
        100 * loads.stream().mapToDouble(Double::doubleValue).average().orElse(Double.NaN),
        (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) >> 20);
    }

    private static String quantiles(List<Long> nanos) {
        if (nanos.isEmpty()) {
            return "none";
        }
        var sorted = nanos.stream().mapToLong(Long::longValue).sorted().toArray();
        return "p50=%.0fms p95=%.0fms max=%.0fms".formatted(sorted[sorted.length / 2] / 1e6,
                                                            sorted[(int) (sorted.length * 0.95)] / 1e6,
                                                            sorted[sorted.length - 1] / 1e6);
    }

    private static long processCpu() {
        return system().getProcessCpuTime();
    }

    private static com.sun.management.OperatingSystemMXBean system() {
        return (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    }

    @Override
    public void close() {
        moving = false;
        nodes.values().forEach(PointNode::stop);
        ticker.shutdownNow();
        try {
            ticker.awaitTermination(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        cluster.close();
    }
}
