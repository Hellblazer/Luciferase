/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A direct world for the crossing logic: a log that each node reads at its own pace, nodes that hold their entities'
 * states in stores of their own, and backups that the harness makes, takes to be kept, and confirms itself. Node i has
 * the regions from {@code i * perNode} on. Every batch and message goes through its bytes. No takeovers unless a test
 * builds the entries itself.
 */
public final class DirectHarness {

    public static final UUID WORLD = new UUID(0x5eed, 4);

    /** One node: its maps, what it holds, and the backups of its own that it made. */
    public final class Node {
        final   Digest                                  self;
        final   OwnershipMaps                           maps  = new OwnershipMaps(WorldKind.DIRECT);
        final   Map<UUID, TreeMap<String, EntityState>> store = new TreeMap<>();
        final   Map<BaseName, Backup>                   own   = new LinkedHashMap<>();
        private RegionHandovers                         handovers;
        private RegionStates                            states;
        private RegionRecovery                          recovery;
        private long                                    run;
        private long                                    sequence;
        private long                                    tick;
        private int                                     read;

        private Node(Digest self, long run) {
            this.self = self;
            start(run);
        }

        private void start(long run) {
            this.run = run;
            this.sequence = 0;
            this.handovers = new RegionHandovers(self, owedBytes);
            this.states = new RegionStates(self);
            this.recovery = new RegionRecovery(self, handovers::hasLists);
            store.clear();
            own.clear();
        }

        public OwnershipMaps maps() {
            return maps;
        }

        public RegionHandovers handovers() {
            return handovers;
        }

        public RegionRecovery recovery() {
            return recovery;
        }

        public RegionStates states() {
            return states;
        }

        public long run() {
            return run;
        }

        public Digest self() {
            return self;
        }

        /** The live states of a region, which only this harness and its tests change. */
        public TreeMap<String, EntityState> store(UUID region) {
            return store.computeIfAbsent(region, r -> new TreeMap<>());
        }
    }

    /** A backup that was made and is not confirmed, and who is to keep it. */
    public record Pending(int node, Backup backup, List<Integer> keepers) {
    }

    private final int           owedBytes;
    private final int           perNode;
    private final List<Node>    nodes = new ArrayList<>();
    private final OwnershipMaps head  = new OwnershipMaps(WorldKind.DIRECT);
    private final List<byte[]>  log   = new ArrayList<>();

    public DirectHarness(int count, int perNode) {
        this(count, perNode, RegionHandovers.OWED_BYTES);
    }

    public DirectHarness(int count, int perNode, int owedBytes) {
        this.owedBytes = owedBytes;
        this.perNode = perNode;
        for (int i = 0; i < count; i++) {
            nodes.add(new Node(World.digest("N" + i), 100 + i));
        }
        var placement = new ArrayList<PlacementEntry>();
        for (int r = 0; r < count * perNode; r++) {
            placement.add(new PlacementEntry(region(r), World.cell(r + 1), nodes.get(r / perNode).self));
        }
        for (var node : nodes) {
            open(node, node == nodes.getFirst() ? placement : List.of());
        }
        readAll();
    }

    private void open(Node node, List<PlacementEntry> seed) {
        submit(new Batch(Batch.DIRECT_FORMAT, new BatchId(node.self, node.run, 0), false, seed, null, null, 0,
                         List.of(), List.of(), List.of(), List.of(), List.of(), RegionItems.NONE, Batch.Mark.NONE, 0,
                         seed.isEmpty() ? null : WORLD));
    }

    public static UUID region(int r) {
        return new UUID(0, r + 1);
    }

    public int regions() {
        return nodes.size() * perNode;
    }

    public Node node(int i) {
        return nodes.get(i);
    }

    public int size() {
        return nodes.size();
    }

    /** The maps as the log has them. */
    public OwnershipMaps head() {
        return head;
    }

    public int hostIndex(UUID region) {
        var host = head.placement().get(region).orElseThrow().node();
        return indexOf(host);
    }

    public int indexOf(Digest self) {
        for (int i = 0; i < nodes.size(); i++) {
            if (nodes.get(i).self.equals(self)) {
                return i;
            }
        }
        throw new IllegalArgumentException("no node " + self);
    }

    /** The node that the log has as the host of the region. */
    public Node host(UUID region) {
        return nodes.get(hostIndex(region));
    }

    public static EntityState state(String content) {
        return new EntityState(new Point3d(1, 2, 3), new Vector3f(), null, 1f, 0, null, EntityState.ContentKind.STRING,
                               content);
    }

    // The log.

    public ApplyResult submit(Batch batch) {
        var bytes = OwnershipCodec.encode(batch);
        var result = head.apply(OwnershipCodec.decode(bytes, WorldKind.DIRECT), log.size() + 1);
        log.add(bytes);
        return result;
    }

    /** The node applies the next entry of the log. False if it has applied all. */
    public boolean read(int i) {
        var node = nodes.get(i);
        if (node.read == log.size()) {
            return false;
        }
        var result = node.maps.apply(OwnershipCodec.decode(log.get(node.read), WorldKind.DIRECT), node.read + 1);
        node.read++;
        node.states.applied(result, node.maps, node.run, r -> List.of(), new HandoverStates(node.self));
        node.handovers.applied(node.maps, node.run, name -> Optional.ofNullable(node.own.get(name)));
        node.recovery.applied(result, node.maps, node.run);
        return true;
    }

    /** How many entries the log has. */
    public int logSize() {
        return log.size();
    }

    /** The node applies all but the last {@code lag} entries. */
    public void readAllBut(int i, int lag) {
        while (nodes.get(i).read < log.size() - lag) {
            read(i);
        }
    }

    public void readAll() {
        for (int i = 0; i < nodes.size(); i++) {
            while (read(i)) {
                // to the end
            }
        }
    }

    // Entities.

    public void born(UUID region, String id, String content) {
        var node = host(region);
        node.handovers.born(region, id, node.maps);
        node.store(region).put(id, state(content));
    }

    public RegionHandovers.Removed remove(UUID region, String id) {
        var node = host(region);
        var removed = node.handovers.remove(region, id, node.maps);
        if (removed.removed()) {
            node.store(region).remove(id);
        }
        return removed;
    }

    /** The node that has the region takes the entity out of its store and hands it over, if it may. */
    public RegionHandovers.Departure handOver(UUID region, String id, UUID to) {
        var node = host(region);
        var state = node.store(region).get(id);
        var departure = node.handovers.handOver(region, id, state, to, node.maps);
        if (departure.handover() != null) {
            node.store(region).remove(id);
        }
        return departure;
    }

    public Optional<RegionHandovers.Refused> mayHandOver(UUID region, String id, UUID to) {
        var node = host(region);
        return node.handovers.mayHandOver(region, id, node.store(region).get(id), to, node.maps);
    }

    /** What the node owes that counts against its limit, counted afresh from what its regions owe. */
    public long owedAfresh(int i) {
        var node = nodes.get(i);
        var sum = 0L;
        for (int r = 0; r < regions(); r++) {
            for (var owed : node.handovers.records(region(r)).owed().entrySet()) {
                if (!head.placement().hosting(owed.getValue().to()).orElseThrow().isStopped()) {
                    sum += OwnershipCodec.sizeOf(owed.getKey(), owed.getValue());
                }
            }
        }
        return sum;
    }

    /** What the node's crossing logic has of the region. */
    public HandoverRecords records(int i, UUID region) {
        return nodes.get(i).handovers.records(region);
    }

    // Messages.

    /** The message as the receiver reads it. */
    public static NodeMessage wire(NodeMessage message) {
        return OwnershipCodec.decodeMessage(OwnershipCodec.encodeMessage(message, WORLD), WORLD);
    }

    /** Takes a handover to the node that hosts its region, which installs what it accepts. */
    public RegionHandovers.Outcome take(Digest from, Handover handover) {
        var node = host(handover.to());
        var outcome = node.handovers.take(from, handover, node.maps);
        if (outcome == RegionHandovers.Outcome.ACCEPTED && !handover.dead()) {
            node.store(handover.to()).put(handover.crossing().entityId(), handover.state());
        }
        return outcome;
    }

    /** Delivers what a node sends: the outcomes of the handovers, in order. */
    public List<RegionHandovers.Outcome> deliver(int from, Backups.Send send) {
        var target = indexOf(send.target());
        var sender = nodes.get(from).self;
        var outcomes = new ArrayList<RegionHandovers.Outcome>();
        switch (wire(send.message())) {
            case Handovers handovers -> handovers.handovers().forEach(h -> outcomes.add(take(sender, h)));
            case Summaries summaries -> {
                var node = nodes.get(target);
                node.handovers.take(sender, summaries, node.maps);
            }
            default -> throw new AssertionError("not of a crossing: " + send.message());
        }
        return outcomes;
    }

    /** All that the node owes, delivered. */
    public List<RegionHandovers.Outcome> send(int from) {
        var outcomes = new ArrayList<RegionHandovers.Outcome>();
        var node = nodes.get(from);
        node.handovers.handovers(node.maps).forEach(s -> outcomes.addAll(deliver(from, s)));
        return outcomes;
    }

    /** The summaries of one node that are for the other, delivered. */
    public void summaries(int from, int to) {
        var node = nodes.get(from);
        node.handovers.summaries(node.maps)
                      .stream()
                      .filter(s -> s.target().equals(nodes.get(to).self))
                      .forEach(s -> deliver(from, s));
    }

    // Backups.

    /**
     * The node that a takeover gave the region gets the backup that the region waits for, through the entry that a node
     * takes a fetched backup by. Here it comes from the node that made it, which still has it.
     */
    public void fetch(int i, UUID region) {
        var node = nodes.get(i);
        var wait = node.maps.placement().hosting(region).orElseThrow().awaited();
        var maker = nodes.get(indexOf(wait.from()));
        node.states.receive(maker.own.get(new BaseName(wait.from(), wait.run(), wait.backup())));
    }

    /** The node restores what it can from the backups that it has fetched. */
    public List<UUID> restore(int i) {
        var node = nodes.get(i);
        return node.handovers.restore(node.maps, node.states::fetched, node.recovery.asked());
    }

    /**
     * The node starts a restored region, every report being taken to be in: the residents go into its store, and its next
     * backup has the region.
     */
    void start(int i, UUID region) {
        var node = nodes.get(i);
        node.handovers.start(region, node.maps, other -> true)
                      .forEach(e -> node.store(region).put(e.entityId(), e.state()));
        node.states.started(region, node.maps);
    }

    /** The next two nodes after this one. */
    public List<Integer> keepers(int i) {
        return List.of((i + 1) % nodes.size(), (i + 2) % nodes.size());
    }

    /** A backup of all that the node has, as at one instant: its stores and its handovers. */
    public Pending backup(int i, List<Integer> keepers) {
        return backup(i, keepers, true);
    }

    /** One with nothing of the handovers, which the node code refuses to make of a region that it has taken over. */
    Pending backupWithoutLists(int i, List<Integer> keepers) {
        return backup(i, keepers, false);
    }

    private Pending backup(int i, List<Integer> keepers, boolean annotated) {
        var node = nodes.get(i);
        node.states.takeUp(node.maps, node.run);
        var backup = node.states.backup(++node.tick, node.maps, node.run,
                                        region -> node.store(region)
                                                      .entrySet()
                                                      .stream()
                                                      .map(e -> new RegionState.Resident(e.getKey(), 0, e.getValue(),
                                                                                         false))
                                                      .toList(), new HandoverStates(node.self));
        if (annotated) {
            backup = node.handovers.annotate(backup);
        }
        backup = (Backup) wire(backup);
        node.own.put(new BaseName(node.self, node.run, backup.name()), backup);
        return new Pending(i, backup, keepers);
    }

    public Pending backup(int i) {
        return backup(i, keepers(i));
    }

    /** The entry that confirms the backup, with the arrivals that rest on it. */
    public ApplyResult confirm(Pending pending) {
        var node = nodes.get(pending.node());
        var backup = pending.backup();
        var keepers = new LinkedHashMap<Digest, Long>();
        pending.keepers().forEach(k -> keepers.put(nodes.get(k).self, nodes.get(k).run));
        var arrivals = new ArrayList<RegionArrival>();
        for (var region : backup.regions()) {
            var hosting = node.maps.placement().hosting(region.region()).orElseThrow();
            if (hosting.awaited() != null) {
                arrivals.add(new RegionArrival(region.region(), region.epoch(), backup.name().tick()));
            }
        }
        var result = say(pending.node(), new RegionItems(backup.name(), new Keepers(keepers), arrivals, null,
                                                         List.of()));
        assertEquals(List.of(), result.regionsSkipped(), "the log takes it");
        return result;
    }

    /** The entry that confirms the backup and applies an arrival of this region, whatever the backup has. */
    public ApplyResult confirmAndArrive(Pending pending, UUID region) {
        var keepers = new LinkedHashMap<Digest, Long>();
        pending.keepers().forEach(k -> keepers.put(nodes.get(k).self, nodes.get(k).run));
        var arrival = new RegionArrival(region, head.placement().hosting(region).orElseThrow().epoch(),
                                        pending.backup().name().tick());
        var result = say(pending.node(), new RegionItems(pending.backup().name(), new Keepers(keepers),
                                                         List.of(arrival), null, List.of()));
        assertEquals(List.of(), result.regionsSkipped(), "the log takes it");
        return result;
    }

    /** The entry that confirms the backup and applies no arrival. */
    public ApplyResult confirmWithoutArrivals(Pending pending) {
        var keepers = new LinkedHashMap<Digest, Long>();
        pending.keepers().forEach(k -> keepers.put(nodes.get(k).self, nodes.get(k).run));
        var items = new RegionItems(pending.backup().name(), new Keepers(keepers), List.of(), null, List.of());
        var result = say(pending.node(), items);
        assertEquals(List.of(), result.regionsSkipped(), "the log takes it");
        return result;
    }

    private ApplyResult say(int i, RegionItems items) {
        var node = nodes.get(i);
        return submit(new Batch(Batch.DIRECT_FORMAT, new BatchId(node.self, node.run, ++node.sequence), false,
                                List.of(), null, 0, List.of(), List.of(), List.of(), List.of(), List.of(), items,
                                node.maps.height()));
    }

    // Failures

    /** The node starts again: a new run, which has nothing. */
    public void restart(int i) {
        var node = nodes.get(i);
        node.start(node.run + 100);
        open(node, List.of());
    }

    /** The others say that the node is silent, until the log has put it out. */
    public void evict(int dead) {
        var node = nodes.get(dead);
        var silent = new Silent(node.self, node.run, head.ownership().node(node.self).orElseThrow().beats());
        for (var witness : nodes) {
            if (witness != node && !head.ownership().isEvicted(node.self)) {
                submit(new Batch(Batch.DIRECT_FORMAT, new BatchId(witness.self, witness.run, ++witness.sequence), false,
                                 List.of(), null, 0, List.of(), List.of(), List.of(), List.of(), List.of(silent),
                                 RegionItems.NONE, head.height()));
            }
        }
        assertTrue(head.ownership().isEvicted(node.self));
    }

    /** The target takes all regions of the run that is out. */
    public void takeOver(int dead, int target) {
        var taking = Takeovers.of(new Takeovers.Due(nodes.get(dead).self, nodes.get(dead).run), head, null,
                                  List.of(nodes.get(target).self));
        var result = say(target, new RegionItems(null, Keepers.NONE, List.of(), null, List.of(taking)));
        assertEquals(List.of(), result.regionsSkipped(), "the log takes it");
    }

    /** The region's host asks for its stop, every other node having said that it has no copy. */
    public void stop(UUID region) {
        var hosting = head.placement().hosting(region).orElseThrow();
        var wait = hosting.awaited();
        var host = host(region);
        var answered = new LinkedHashMap<Digest, Long>();
        head.ownership().nodes().forEach((member, known) -> {
            if (!member.equals(host.self) && head.ownership().isCurrent(member, known.run())) {
                answered.put(member, known.run());
            }
        });
        var stop = new RegionStop(region, hosting.epoch(), new BaseName(wait.from(), wait.run(), wait.backup()),
                                  answered);
        var result = say(indexOf(host.self), new RegionItems(null, Keepers.NONE, List.of(), null, List.of(), List.of(stop),
                                                             List.of(), List.of()));
        assertEquals(List.of(), result.regionsSkipped(), "the log takes it");
    }

    /** The node submits the stop that it asks for; whether the log takes it is in the result. */
    ApplyResult submit(int i, RegionStop stop) {
        return say(i, new RegionItems(null, Keepers.NONE, List.of(), null, List.of(), List.of(stop), List.of(),
                                      List.of()));
    }

    /** The operator's restart of a stopped region, through the node. */
    ApplyResult submit(int i, RegionRestart restart) {
        return say(i, new RegionItems(null, Keepers.NONE, List.of(), null, List.of(), List.of(), List.of(restart),
                                      List.of()));
    }

    /** A backup of the node, confirmed, and all nodes up to date. */
    public Backup confirmed(int i) {
        var pending = backup(i);
        confirm(pending);
        readAll();
        return pending.backup();
    }

    /** Every node has a confirmed backup, and with it every region has arrived. */
    public void backupAll() {
        for (int i = 0; i < nodes.size(); i++) {
            confirmed(i);
        }
    }
}
