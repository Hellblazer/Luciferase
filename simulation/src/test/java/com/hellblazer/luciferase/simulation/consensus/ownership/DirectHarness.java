/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.common.time.TestClock;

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
        private DirectBackups                           backups;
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
            this.handovers = new RegionHandovers(self, owedBytes, messageLimit, leftOut);
            this.states = new RegionStates(self);
            this.recovery = new RegionRecovery(self, handovers::hasLists);
            this.backups = new DirectBackups(self, BackupTimes.DEFAULT, new TestClock(1000L));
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

        DirectBackups backups() {
            return backups;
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
    public record Pending(int node, Backup backup, List<Integer> keepers, RegionHandovers.Annotated annotated) {
    }

    private final int           owedBytes;
    private final int           messageLimit;
    private final int           perNode;
    private final java.util.Set<RegionHandovers.Rule> leftOut;
    private final List<Node>    nodes = new ArrayList<>();
    private final OwnershipMaps head  = new OwnershipMaps(WorldKind.DIRECT);
    /** Every backup that was made, for {@link #fetch}. */
    private final Map<BaseName, Backup> made = new LinkedHashMap<>();
    private final List<byte[]>  log   = new ArrayList<>();

    public DirectHarness(int count, int perNode) {
        this(count, perNode, RegionHandovers.OWED_BYTES);
    }

    public DirectHarness(int count, int perNode, int owedBytes) {
        this(count, perNode, owedBytes, DirectBackups.ONE_CALL);
    }

    /** With messages cut at {@code messageLimit}, so that a test needs little to have them split. */
    public DirectHarness(int count, int perNode, int owedBytes, int messageLimit) {
        this(count, perNode, owedBytes, messageLimit, java.util.Set.of());
    }

    /** With crossing logic that leaves these rules out. */
    DirectHarness(int count, int perNode, java.util.Set<RegionHandovers.Rule> leftOut) {
        this(count, perNode, RegionHandovers.OWED_BYTES, DirectBackups.ONE_CALL, leftOut);
    }

    private DirectHarness(int count, int perNode, int owedBytes, int messageLimit,
                          java.util.Set<RegionHandovers.Rule> leftOut) {
        this.leftOut = leftOut;
        this.messageLimit = messageLimit;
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
        if (!apply(node)) {
            return false;
        }
        tellHandovers(node);
        return true;
    }

    /**
     * The node reads all entries, and its crossing logic sees only what the maps are after the last one, as on a node
     * that takes a checkpoint.
     */
    void readAsOne(int i) {
        var node = nodes.get(i);
        while (apply(node)) {
            // to the end
        }
        tellHandovers(node);
    }

    /** The next entry, into all of the node but its crossing logic. */
    private boolean apply(Node node) {
        if (node.read == log.size()) {
            return false;
        }
        var result = node.maps.apply(OwnershipCodec.decode(log.get(node.read), WorldKind.DIRECT), node.read + 1);
        node.read++;
        node.states.applied(result, node.maps, node.run, r -> List.of(), new HandoverStates(node.self));
        node.recovery.applied(result, node.maps, node.run);
        node.backups.applied(node.maps);
        return true;
    }

    /**
     * The node reads all entries, and its search for backups and its crossing logic are told only what the maps are after
     * the last one, as on a node that takes a checkpoint.
     */
    void checkpoint(int i) {
        var node = nodes.get(i);
        while (node.read < log.size()) {
            var result = node.maps.apply(OwnershipCodec.decode(log.get(node.read), WorldKind.DIRECT), node.read + 1);
            node.read++;
            node.states.applied(result, node.maps, node.run, r -> List.of(), new HandoverStates(node.self));
        }
        node.recovery.applied(ApplyResult.ignored(ApplyResult.Status.APPLIED), node.maps, node.run);
        node.backups.applied(node.maps);
        tellHandovers(node);
    }

    private static void tellHandovers(Node node) {
        node.handovers.applied(node.maps, node.run, name -> Optional.ofNullable(node.own.get(name)));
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
        born(hostIndex(region), region, id, content);
    }

    /** Born at this node, whatever the log has as the region's host. */
    void born(int i, UUID region, String id, String content) {
        var node = nodes.get(i);
        node.handovers.born(region, id, node.maps);
        node.store(region).put(id, state(content));
    }

    public RegionHandovers.Removed remove(UUID region, String id) {
        return remove(hostIndex(region), region, id);
    }

    RegionHandovers.Removed remove(int i, UUID region, String id) {
        var node = nodes.get(i);
        var removed = node.handovers.remove(region, id, node.maps);
        if (removed.removed()) {
            node.store(region).remove(id);
        }
        return removed;
    }

    /** The node that has the region takes the entity out of its store and hands it over, if it may. */
    public RegionHandovers.Departure handOver(UUID region, String id, UUID to) {
        return handOver(hostIndex(region), region, id, to);
    }

    RegionHandovers.Departure handOver(int i, UUID region, String id, UUID to) {
        var node = nodes.get(i);
        var state = node.store(region).get(id);
        var departure = node.handovers.handOver(region, id, state, to, node.maps);
        if (departure.handover() != null) {
            node.store(region).remove(id);
        }
        return departure;
    }

    public Optional<RegionHandovers.Refused> mayHandOver(UUID region, String id, UUID to) {
        return mayHandOver(hostIndex(region), region, id, to);
    }

    Optional<RegionHandovers.Refused> mayHandOver(int i, UUID region, String id, UUID to) {
        var node = nodes.get(i);
        return node.handovers.mayHandOver(region, id, node.store(region).get(id), to, node.maps);
    }

    /** What the node owes that counts against its limit, counted afresh from what its regions owe. */
    public long owedAfresh(int i) {
        var node = nodes.get(i);
        var sum = 0L;
        var faulted = node.handovers.faults().stream().map(RecoveryFault.Contradiction::region).toList();
        for (int r = 0; r < regions(); r++) {
            if (faulted.contains(region(r))) {
                continue; // what it owes is never sent
            }
            for (var owed : node.handovers.records(region(r)).owed().entrySet()) {
                if (!node.maps.placement().hosting(owed.getValue().to()).orElseThrow().isStopped()) {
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
        return take(hostIndex(handover.to()), from, handover);
    }

    /** The handover arrives at this node, whether or not it still hosts the region that it is for. */
    public RegionHandovers.Outcome take(int to, Digest from, Handover handover) {
        var node = nodes.get(to);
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
            case Reports reports -> {
                var node = nodes.get(target);
                node.handovers.take(sender, reports, node.maps);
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

    /**
     * All the summaries of the node, each delivered to the one that it is for, if that one's run is open. A call makes
     * all of them at once, and each says only once what the node has been told that others remember.
     */
    void summaries(int from) {
        var node = nodes.get(from);
        node.handovers.summaries(node.maps)
                      .stream()
                      .filter(s -> isOpen(indexOf(s.target())))
                      .forEach(s -> deliver(from, s));
    }

    /** What the regions of the node report, as it would send it now. */
    public List<Backups.Send> reports(int from) {
        var node = nodes.get(from);
        return node.handovers.reports(node.maps, (region, id) -> node.store(region).get(id));
    }

    /** The node's reports, delivered. */
    public void report(int from) {
        reports(from).forEach(s -> deliver(from, s));
    }

    /** The reports of every node whose run is open, delivered. */
    public void reportAll() {
        for (int i = 0; i < nodes.size(); i++) {
            if (head.ownership().isCurrent(nodes.get(i).self, nodes.get(i).run)) {
                report(i);
            }
        }
    }

    // Backups.

    /**
     * The node that a takeover gave the region gets the backup that the region waits for, through the entry that a node
     * takes a fetched backup by. Here it comes from the harness, whether or not a member still has it, so that a course
     * which takes it this way cannot see a backup that every holder has lost. {@link #copy} says who has it.
     */
    public void fetch(int i, UUID region) {
        var node = nodes.get(i);
        var wait = node.maps.placement().hosting(region).orElseThrow().awaited();
        node.states.receive(made.get(new BaseName(wait.from(), wait.run(), wait.backup())));
    }

    /** The backup, as a member with an open run has it: one that keeps it, or has fetched it. Empty if none has. */
    Optional<Backup> copy(BaseName name) {
        for (int i = 0; i < nodes.size(); i++) {
            if (!isOpen(i)) {
                continue;
            }
            var member = nodes.get(i);
            var held = member.backups.kept(name.node(), name.run(), name.name().tick())
                                     .filter(b -> b.name().equals(name.name()))
                                     .or(() -> member.states.fetched(name));
            if (held.isPresent()) {
                return held;
            }
        }
        return Optional.empty();
    }

    /** The backup that the region waits for by the maps of this node, if the node hosts it. */
    public Optional<BaseName> waitsFor(int i, UUID region) {
        var node = nodes.get(i);
        return node.maps.placement()
                        .hosting(region)
                        .filter(h -> node.maps.placement().hostedBy(node.self, node.run).contains(region))
                        .map(Hosting::awaited)
                        .filter(wait -> wait.held() && !wait.isNoBackupYet())
                        .map(wait -> new BaseName(wait.from(), wait.run(), wait.backup()));
    }

    /**
     * Every region whose host's run is over goes to the node, which restores what it then can: so that all of those that
     * owe a report can make one.
     */
    void takeOverTheRest(int target) {
        var due = new java.util.LinkedHashSet<Takeovers.Due>();
        for (var entry : head.placement().entries()) {
            var hosting = head.placement().hosting(entry.bubble()).orElseThrow();
            var run = hosting.run().run();
            if (!hosting.isStopped() && run.isPresent()
                && !head.ownership().isCurrent(entry.node(), run.getAsLong())) {
                due.add(new Takeovers.Due(entry.node(), run.getAsLong()));
            }
        }
        for (var over : due) {
            var taking = Takeovers.of(over, head, null, List.of(nodes.get(target).self));
            var result = say(target, new RegionItems(null, Keepers.NONE, List.of(), null, List.of(taking)));
            assertEquals(List.of(), result.regionsSkipped(), "the log takes it");
        }
        readAll();
        var node = nodes.get(target);
        for (var id : node.maps.placement().hostedBy(node.self, node.run)) {
            var wait = node.maps.placement().hosting(id).orElseThrow().awaited();
            if (wait != null && wait.held() && !wait.isNoBackupYet() && !node.handovers.hasLists(id)) {
                fetch(target, id);
            }
        }
        restore(target);
    }

    /** The node restores what it can from the backups that it has fetched. */
    public List<UUID> restore(int i) {
        var node = nodes.get(i);
        return node.handovers.restore(node.maps, node.states::fetched, node.recovery.asked());
    }

    /**
     * Every node reports, and the node starts the restored region: the residents go into its store, and its next backup
     * has the region.
     */
    void start(int i, UUID region) {
        reportAll();
        assertTrue(tryStart(i, region), "a fault keeps " + region + " from its start");
    }

    /**
     * The node starts the restored region with the reports that it has. False for a fault. After each start the sum of
     * what the node owes is the one that a fresh count gives.
     */
    public boolean tryStart(int i, UUID region) {
        var node = nodes.get(i);
        var residents = node.handovers.start(region, node.maps);
        residents.ifPresent(all -> {
            node.store(region).clear(); // they replace what the store has
            all.forEach(e -> node.store(region).put(e.entityId(), e.state()));
            node.states.started(region, node.maps);
            assertEquals(owedAfresh(i), node.handovers.owedBytes(node.maps), "what node " + i + " owes");
        });
        return residents.isPresent();
    }

    /** Whether the node may start the restored region with the reports that it has. */
    public boolean mayStart(int i, UUID region) {
        var node = nodes.get(i);
        return node.handovers.mayStart(region, node.maps);
    }

    /** Whether the node's run is the one that the log has open. */
    boolean isOpen(int i) {
        return head.ownership().isCurrent(nodes.get(i).self, nodes.get(i).run);
    }

    /**
     * Every node restores what it can from fetched backups, every node reports, and every restored region that may start
     * does. All are up to date afterwards. The regions that started.
     */
    List<UUID> recover() {
        readAll();
        for (int i = 0; i < nodes.size(); i++) {
            if (!isOpen(i)) {
                continue;
            }
            var node = nodes.get(i);
            for (var id : node.maps.placement().hostedBy(node.self, node.run)) {
                var wait = node.maps.placement().hosting(id).orElseThrow().awaited();
                if (wait != null && wait.held() && !wait.isNoBackupYet() && !node.handovers.hasLists(id)) {
                    fetch(i, id);
                }
            }
            restore(i);
        }
        reportAll();
        var started = new ArrayList<UUID>();
        for (int i = 0; i < nodes.size(); i++) {
            var node = nodes.get(i);
            if (!isOpen(i)) {
                continue;
            }
            for (var id : node.maps.placement().hostedBy(node.self, node.run)) {
                if (node.handovers.mayStart(id, node.maps)) {
                    assertTrue(tryStart(i, id), "a fault keeps " + id + " from its start");
                    started.add(id);
                }
            }
        }
        return started;
    }

    /** The node gets from a keeper the backup that a region waits for: the keeper's own copy, not the harness's. */
    void fetchFrom(int keeper, int i, UUID region) {
        var node = nodes.get(i);
        var wait = node.maps.placement().hosting(region).orElseThrow().awaited();
        var copy = nodes.get(keeper).backups.kept(wait.from(), wait.run(), wait.backup().tick()).orElseThrow();
        node.states.receive((Backup) wire(copy));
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
        RegionHandovers.Annotated listed = null;
        if (annotated) {
            listed = node.handovers.annotate(backup);
            backup = listed.backup();
        }
        backup = (Backup) wire(backup);
        node.own.put(new BaseName(node.self, node.run, backup.name()), backup);
        made.put(new BaseName(node.self, node.run, backup.name()), backup);
        return new Pending(i, backup, keepers, listed);
    }

    public Pending backup(int i) {
        return backup(i, keepers(i));
    }

    /**
     * The node makes a backup and does with it what a node does, by its {@link DirectBackups}: sends it to the keepers
     * that those name, takes their answers, and submits the confirmation only if those say that this backup is to be
     * confirmed. All nodes are up to date afterwards. Whether the log has confirmed it.
     */
    boolean backUpOnItsOwn(int i) {
        var node = nodes.get(i);
        var view = nodes.stream()
                        .filter(n -> head.ownership().isCurrent(n.self, n.run))
                        .map(n -> n.self)
                        .toList();
        var pending = backup(i, List.of());
        var backup = pending.backup();
        for (var send : node.backups.made(pending.annotated(), node.maps, view)) {
            var keeper = nodes.get(indexOf(send.target()));
            for (var answer : keeper.backups.keep(node.self, (Backup) wire(send.message()), keeper.run, keeper.maps)) {
                node.backups.kept(keeper.self, (BackupKept) wire(answer.message()), node.maps);
            }
        }
        node.backups.confirmation(node.maps)
                    .filter(entry -> backup.name().equals(entry.confirmed()))
                    .ifPresent(entry -> say(i, entry));
        readAll();
        return head.ownership().confirmed(node.self, node.run).equals(Optional.of(backup.name()));
    }

    /**
     * The node gives the backup to its {@link DirectBackups}, as a node does, which sends it to those of the named
     * keepers that it chooses. They keep it and answer.
     */
    void sendBackup(Pending pending) {
        var node = nodes.get(pending.node());
        var view = new ArrayList<Digest>();
        view.add(node.self);
        pending.keepers().forEach(k -> view.add(nodes.get(k).self));
        node.backups.made(pending.annotated(), node.maps, view)
                    .forEach(send -> keepAt(pending.node(), indexOf(send.target()), (Backup) send.message()));
    }

    /** The keeper gets the backup and keeps it, and the node gets its answer. */
    private void keepAt(int from, int to, Backup backup) {
        var node = nodes.get(from);
        var keeper = nodes.get(to);
        for (var answer : keeper.backups.keep(node.self, (Backup) wire(backup), keeper.run, keeper.maps)) {
            node.backups.kept(keeper.self, (BackupKept) wire(answer.message()), node.maps);
        }
    }

    /** The entry that confirms the backup, with the arrivals that rest on it. */
    public ApplyResult confirm(Pending pending) {
        var result = say(pending.node(), entryFor(pending));
        assertEquals(List.of(), result.regionsSkipped(), "the log takes it");
        return result;
    }

    /**
     * The entry of {@link #confirm}, of a node that may not have read that a region of its backup has arrived already: the
     * log then leaves that arrival out, and takes the confirmation.
     */
    public void confirmAsItStands(Pending pending) {
        var node = nodes.get(pending.node());
        var backup = pending.backup();
        say(pending.node(), entryFor(pending));
        assertEquals(Optional.of(backup.name()), head.ownership().confirmed(node.self, backup.run()),
                     "the log takes it");
    }

    /** What the node's entry says once the keepers have answered for this backup. */
    private RegionItems entryFor(Pending pending) {
        var node = nodes.get(pending.node());
        sendBackup(pending);
        var entry = node.backups.confirmation(node.maps).orElseThrow();
        assertEquals(pending.backup().name(), entry.confirmed(), "the keepers have answered for it");
        return entry;
    }

    /**
     * The entry for a course that names the keepers itself and submits at once, also while the node's maps are behind,
     * where a node would wait. The named keepers get the backup, and the arrivals are those of the one rule
     * ({@link SubmitRule.Confirmed#arrivals}). What a course does with it sees nothing of the keepers that a node chooses
     * and of what it waits for.
     */
    public void confirmNamed(Pending pending) {
        assertEquals(List.of(), sayNamed(pending).regionsSkipped(), "the log takes it");
    }

    /** {@link #confirmNamed}, as {@link #confirmAsItStands} is to {@link #confirm}. */
    public void confirmNamedAsItStands(Pending pending) {
        var node = nodes.get(pending.node());
        var backup = pending.backup();
        sayNamed(pending);
        assertEquals(Optional.of(backup.name()), head.ownership().confirmed(node.self, backup.run()),
                     "the log takes it");
    }

    private ApplyResult sayNamed(Pending pending) {
        var node = nodes.get(pending.node());
        var backup = pending.backup();
        var keepers = send(pending);
        var rule = new SubmitRule.Confirmed(backup.name(), SubmitRule.Confirmed.of(backup).regions(), keepers);
        return say(pending.node(), new RegionItems(backup.name(), keepers,
                                                   rule.arrivals(node.maps), null, List.of()));
    }

    /** The backup to each of the named keepers, whatever the node would choose: who they are, in their present runs. */
    private Keepers send(Pending pending) {
        var keepers = new LinkedHashMap<Digest, Long>();
        pending.keepers().forEach(k -> {
            keepAt(pending.node(), k, pending.backup());
            keepers.put(nodes.get(k).self, nodes.get(k).run);
        });
        return new Keepers(keepers);
    }

    /**
     * An entry that no node can make by its {@link DirectBackups}: it names these keepers, which get the backup, and
     * these arrivals, whatever the backup has.
     */
    private ApplyResult madeUp(Pending pending, List<RegionArrival> arrivals) {
        var result = say(pending.node(), new RegionItems(pending.backup().name(), send(pending), arrivals, null,
                                                         List.of()));
        assertEquals(List.of(), result.regionsSkipped(), "the log takes it");
        return result;
    }

    /** The entry that confirms the backup and applies an arrival of this region, whatever the backup has. */
    public ApplyResult confirmAndArrive(Pending pending, UUID region) {
        return madeUp(pending, List.of(new RegionArrival(region, head.placement().hosting(region).orElseThrow().epoch(),
                                                         pending.backup().name().tick())));
    }

    /** The entry that confirms the backup and applies no arrival. */
    public ApplyResult confirmWithoutArrivals(Pending pending) {
        return madeUp(pending, List.of());
    }

    /**
     * Submits the confirmation that the node's {@link DirectBackups} has ready, if the log does not have it. The backup
     * that it confirmed, if the log took it. Nobody reads the log here.
     */
    Optional<Backup> submitConfirmation(int i) {
        var node = nodes.get(i);
        var entry = node.backups.confirmation(node.maps).orElse(null);
        if (entry == null
            || head.ownership().confirmed(node.self, node.run).equals(Optional.of(entry.confirmed()))) {
            return Optional.empty();
        }
        say(i, entry);
        return head.ownership().confirmed(node.self, node.run).equals(Optional.of(entry.confirmed()))
               ? Optional.of(node.own.get(new BaseName(node.self, node.run, entry.confirmed()))) : Optional.empty();
    }

    /** Puts the node out, if two others are there to call it silent. */
    boolean tryEvict(int dead) {
        var self = nodes.get(dead).self;
        var witnesses = nodes.stream()
                             .filter(n -> n != nodes.get(dead) && head.ownership().isCurrent(n.self, n.run))
                             .count();
        if (witnesses < 2 || !head.ownership().isCurrent(self, nodes.get(dead).run)) {
            return false;
        }
        evict(dead);
        return true;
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

    /**
     * The regions of the node's run go each to the node that is named for it, in one entry. All are up to date
     * afterwards.
     */
    void takeOver(int dead, Map<Integer, Integer> to) {
        submitTakeover(dead, to);
        readAll();
    }

    /** The same entry, which nobody has read yet. */
    void submitTakeover(int dead, Map<Integer, Integer> to) {
        submitTakeover(dead, nodes.get(dead).run, to);
    }

    /** The same of a run of the node's that may be an earlier one. */
    public void submitTakeover(int dead, long run, Map<Integer, Integer> to) {
        var node = nodes.get(dead);
        var taken = new ArrayList<Takeover.Taken>();
        to.forEach((region, target) -> taken.add(new Takeover.Taken(region(region), nodes.get(target).self, false)));
        var taking = new Takeover(node.self, run, head.ownership().confirmed(node.self, run).orElse(null), taken,
                                  List.of(), List.of());
        var result = say(to.values().iterator().next(),
                         new RegionItems(null, Keepers.NONE, List.of(), null, List.of(taking)));
        assertEquals(List.of(), result.regionsSkipped(), "the log takes it");
    }

    /** The operator has the stopped region started again at this node. All are up to date afterwards. */
    void startAgain(UUID region, int target) {
        var stopped = head.placement().hosting(region).orElseThrow();
        var base = head.base(region).orElseThrow().backup();
        var result = submit(target, new RegionRestart(region, stopped.epoch(), base, nodes.get(target).self));
        assertEquals(List.of(), result.regionsSkipped(), "the log takes it");
        readAll();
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

    /** The batch in which the node asks for the stop, for a test that submits it late, or twice. */
    public Batch asking(int i, RegionStop stop) {
        var node = nodes.get(i);
        return new Batch(Batch.DIRECT_FORMAT, new BatchId(node.self, node.run, ++node.sequence), false, List.of(), null,
                         0, List.of(), List.of(), List.of(), List.of(), List.of(),
                         new RegionItems(null, Keepers.NONE, List.of(), null, List.of(), List.of(stop), List.of(),
                                         List.of()), node.maps.height());
    }

    /** The operator's restart of a stopped region, through the node. */
    public ApplyResult submit(int i, RegionRestart restart) {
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
