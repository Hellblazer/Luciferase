/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.*;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Nodes A, B and C, each hosting one bubble, and a padding member P, on one {@link ScriptedLog}. Nothing happens by
 * itself: a test ticks nodes, decides submissions and delivers blocks.
 */
final class World {

    static final Digest A = digest("A");
    static final Digest B = digest("B");
    static final Digest C = digest("C");
    static final Digest P = digest("P");

    /** The wall-clock time, in milliseconds, of tick 0. */
    private static final long EPOCH = 1_800_000_000_000L;

    static final UUID BUBBLE_A = new UUID(0, 1);
    static final UUID BUBBLE_B = new UUID(0, 2);
    static final UUID BUBBLE_C = new UUID(0, 3);

    final ScriptedLog              log;
    final Map<Digest, TestNode>    nodes = new LinkedHashMap<>();
    final Map<Digest, String>      names = new HashMap<>();
    private final Random           runs;
    /** What every node's minter draws from: apart from {@link #runs}, so that runs do not move with creations. */
    private final Random           identifiers;
    /** Every identifier that a minter has given, over all nodes and incarnations. */
    final Set<String>              minted = new HashSet<>();
    long                           tick;
    /** Off while a search replays steps whose invariants it has already checked on the way to the same state. */
    boolean                        checking = true;
    /** Batches that stay in a committee member's queue: {@link #settle} does not decide them. */
    final Set<ScriptedLog.Submission> queued = new HashSet<>();
    /** I1's stated exception (D10): a node an operator reassigned while it was cut off and still running. */
    final Set<Digest> cutOff = new HashSet<>();
    /** Which nodes have made an entity under each identifier, over all their incarnations. */
    private final Map<String, Set<Digest>> creators = new HashMap<>();

    /** The maps the whole log gives: what I2 calls "the map". Replayed as blocks come. */
    private final OwnershipMaps       whole;
    private final CheckpointCache     wholeCheckpoint = new CheckpointCache();
    private int                       replayed;
    private boolean                   unreadable;
    /**
     * Entities the log has moved, with the block that showed each first and the creator it showed. Forgotten when the
     * tombstone is dropped: the identifier may be made again, and nothing in the log shows that entity yet.
     */
    private final Map<String, Shown>  shown    = new HashMap<>();
    /** Every identifier a block has ever shown a move of. */
    private final Set<String>         everMoved = new HashSet<>();
    /** For each identifier the log has removed, the nodes that had made it by then and have not made it since. */
    private final Map<String, Set<Digest>> ended = new HashMap<>();
    /** For each node, the runs that an opening batch has made current, by the height of that batch. */
    private final Map<Digest, TreeMap<Long, Long>> openings = new HashMap<>();
    /** Heights whose batch the log had already, or whose run was closed or not current: what I4 calls repeated or late. */
    private final Set<Long>           dead     = new HashSet<>();
    private final Set<BatchId>        inLog    = new HashSet<>();
    private final Map<BatchId, Long>  firstAt  = new HashMap<>();
    private final Map<Digest, Long>   current  = new HashMap<>();
    private final Map<Digest, Set<Long>> closed = new HashMap<>();

    private record Shown(long height, Digest creator) {
    }

    /**
     * Set by a test that uses identifiers again: the log's moves and removals are then checked to act on the life of the
     * identifier that they were made for. A life is marked by the x of its state's position.
     */
    boolean                           livesKeptApart;
    /** The mark of the life an identifier was last made again with; none for one never made again. */
    private final Map<String, Double> lives = new HashMap<>();
    /** Removals that nodes' behaviours asked for: node, identifier and the mark of the entity asked about. */
    private final Set<String>         asked = new HashSet<>();

    /** A state message on its way. */
    record Mail(Digest from, Digest to, HandoverState message) {
    }

    /**
     * Whether state messages wait in {@link #mail} until the test hands them over. If not, each arrives when it is sent,
     * provided that both nodes are up.
     */
    boolean                           holdMail;
    final List<Mail>                  mail      = new ArrayList<>();
    /** Nodes that no message reaches or leaves. */
    private Set<TestNode>             absent    = Set.of();
    private boolean                   handed;

    /**
     * Whether running an entity changes it: the y of its position counts the ticks for which it has run, on any node.
     * Each tick then has to begin where the last one ended, wherever that was.
     */
    boolean                           ageing;
    private final Map<String, Double> ages      = new HashMap<>();
    /**
     * For each entity, the age in the state that was handed over under each handover version. By version, because a node
     * that starts again may keep a late message of an older handover while the entity is long past it.
     */
    private final Map<String, TreeMap<Long, Double>> sentAt = new HashMap<>();
    /**
     * Entities that may begin again at their snapshot, or at the state their last source sent and still holds: a node
     * that had them has stopped, or restored a checkpoint.
     */
    private final Set<String>         goBack    = new HashSet<>();
    /** How often one did. */
    int                               wentBack;
    /** Entities that never moved and left the world when the undecided move that held their removal was skipped. */
    final Set<String>                 departed  = new HashSet<>();

    /** Entities that were in no map and in no backup when the run that held them ended. */
    final Set<String>                 goneWithARun = new HashSet<>();

    /**
     * Entities that never moved and that their node deleted. One is in the world again if the node's run then ends and its
     * last backup, from before that, still has it: what a run did since its last backup is lost with it.
     */
    final Set<String>                 deleted = new HashSet<>();

    /** Whether nodes make a backup every tick, which others keep: without it a node that stops loses what never moved. */
    boolean                           backups;
    private final Map<Digest, TreeMap<Long, Backup>> kept = new HashMap<>();

    /** Takes every block for a save mark and checks what is saved; or null. A copy of the world has none. */
    SaveCheck                       saves;

    static String wait(String entityId, OwnershipMap.Wait wait) {
        return entityId + "|" + wait.version() + "|" + wait.from();
    }

    /** What the node owes goes on its way; the same message is not there twice. */
    void send(TestNode node) {
        for (var send : node.states.toSend(node.maps)) {
            var letter = new Mail(node.self, send.target(), send.message());
            if (holdMail) {
                if (!mail.contains(letter)) {
                    mail.add(letter);
                }
            } else if (!absent.contains(node) && !absent.contains(node(send.target()))) {
                hand(letter);
            }
        }
        sendRegions(node);
    }

    /** The regions that the node gave away go on their way too, and are not held back. */
    private void sendRegions(TestNode node) {
        for (var send : node.regions.toSend(node.maps)) {
            var to = node(send.target());
            if (!absent.contains(node) && !absent.contains(to) && to.alive && to.failure == null) {
                handed |= to.receive(node.self, node.outbox.run(), send.state());
            }
        }
    }

    /**
     * Appends a batch with which {@code from} gives the region to {@code to}, as phase 6's node will submit one. Nobody
     * has applied it yet.
     */
    void give(UUID region, TestNode from, Digest to, long sequence) {
        var epoch = from.maps.placement().hosting(region).orElseThrow().epoch();
        log.append(OwnershipCodec.encode(
        new Batch(Batch.FORMAT, new BatchId(from.self, from.outbox.run(), sequence), false, List.of(), null, 0,
                  List.of(), List.of(), List.of(), List.of(), List.of(),
                  new RegionItems(null, List.of(), new RegionMove(to, List.of(new RegionMove.Given(region, epoch)),
                                                                  from.corrections()), List.of()), 0)));
    }

    /** The message arrives, if its receiver is up; whether it was kept. */
    boolean hand(Mail letter) {
        mail.remove(letter);
        var to = node(letter.to());
        if (!to.alive || to.failure != null) {
            return false;
        }
        var had = to.got.size();
        var kept = to.receive(letter.from(), OwnershipCodec.decodeState(OwnershipCodec.encode(letter.message())));
        if (kept && !letter.message().removed()) {
            var m = letter.message();
            var age = m.state().position().y;
            var was = sentAt.computeIfAbsent(m.entityId(), id -> new TreeMap<>()).put(m.version(), age);
            assertTrue(repeated(m.entityId()) || was == null || was == age,
                       () -> "two states of " + m.entityId() + " under handover version " + m.version() + ": " + was
                             + " and " + age);
        }
        // One that comes again changes nothing: the receiver may not be able to say yet that it has the state.
        handed |= to.got.size() > had;
        return kept;
    }

    void mayGoBack(Collection<String> entityIds) {
        if (saves != null) {
            saves.note(ages, goBack);
            saves.mayGoBack(entityIds);
        }
        goBack.addAll(entityIds);
    }

    /** The states a node had go with it; those that the log still waits for count. */
    void mayGoBackIfAwaited(Set<String> waits) {
        replay();
        var map = whole.ownership();
        map.waiting().stream().filter(id -> waits.contains(wait(id, map.awaited(id).orElseThrow())))
           .forEach(id -> mayGoBack(List.of(id)));
    }

    /** The node's tick runs what it may run: see {@link #ageing}. */
    void run(TestNode node) {
        if (saves != null) {
            saves.note(ages, goBack);
        }
        if (!ageing) {
            return;
        }
        for (var id : node.running()) {
            if (repeated(id) || cutOff.contains(node.self)) {
                continue;
            }
            var resident = node.store.get(id);
            var state = resident.state();
            var last = ages.get(id);
            if (last != null && last != state.position().y) {
                var entry = node.maps.ownership().owned(id).orElse(null);
                var snapshot = entry == null ? null : entry.state().position().y;
                // The newest handover up to the entry: an arrival leaves the version as it is.
                var newest = sentAt.getOrDefault(id, new TreeMap<>()).floorEntry(entry == null ? 0 : entry.version());
                var sent = newest == null ? null : newest.getValue();
                Double age = state.position().y;
                assertTrue(goBack.contains(id) && (age.equals(snapshot) || age.equals(sent) || isBackedUp(id, age)),
                           () -> id + " stopped at " + last + " and goes on at " + state.position().y + " on " + node
                                 + ", where the snapshot has " + snapshot + " and its last source sent " + sent);
                wentBack++;
            }
            goBack.remove(id);
            var position = state.position();
            position.y += 1;
            ages.put(id, position.y);
            node.store.put(id, new TestNode.Resident(resident.cell(),
                                                     new EntityState(position, state.velocity(), state.type(),
                                                                     state.sensingRadius(), state.addedBucket(),
                                                                     state.memory(), state.contentKind(),
                                                                     state.content())));
        }
    }

    /** Whether the last backup of some run has the entity at that age. */
    private boolean isBackedUp(String entityId, double age) {
        return kept.values()
                   .stream()
                   .flatMap(runs -> runs.values().stream())
                   .flatMap(b -> Stream.concat(b.regions().stream(), b.given().stream()))
                   .flatMap(r -> r.entities().stream())
                   .anyMatch(e -> e.entityId().equals(entityId) && e.state().position().y == age);
    }

    static double mark(EntityState state) {
        return state.position().x;
    }

    /** The identifier is about to be made again, with a state of this mark. */
    void madeAgain(String entityId, double mark) {
        lives.put(entityId, mark);
        // No node counts as having a state of the new life because it had one of the earlier.
        nodes.values().forEach(n -> n.got.removeIf(w -> w.startsWith(entityId + "|")));
        ages.remove(entityId);
        sentAt.remove(entityId);
        mail.removeIf(m -> m.message().entityId().equals(entityId));
    }

    /** Whether the identifier has been made again since the entity of this mark was. */
    boolean madeAgainSince(String entityId, double mark) {
        var latest = lives.get(entityId);
        return latest != null && latest != mark;
    }

    void asked(Digest node, String entityId, double mark) {
        asked.add(node + "|" + entityId + "|" + mark);
        if (saves != null) {
            saves.asked(entityId);
        }
    }

    /**
     * Whether the log has removed the node's entity of this identifier and dropped the tombstone since, and no node has
     * anything left of its state. What one has could be taken for the next life's ({@link HandoverStates}).
     */
    boolean forgotten(String entityId, Digest node) {
        replay();
        return ended.getOrDefault(entityId, Set.of()).contains(node) && whole.ownership().creator(entityId).isEmpty()
               && nodes.values().stream().noneMatch(n -> n.states.knows(entityId));
    }

    static Digest digest(String name) {
        return DigestAlgorithm.DEFAULT.digest(name.getBytes());
    }

    /** A cell at level 1; the cells of different {@code i} are disjoint. */
    static TetreeKey<?> cell(int i) {
        return TetreeKey.create((byte) 1, i, 0);
    }

    /** The region that the seed gives the node. */
    static UUID home(Digest node) {
        return node.equals(A) ? BUBBLE_A : node.equals(B) ? BUBBLE_B : BUBBLE_C;
    }

    /** A move out of {@code source}'s region of the seed, as long as that has not changed hands. */
    static Move moveFrom(Digest source, String entityId, long version, UUID target, EntityState state) {
        return new Move(entityId, version, home(source), 1, target, state);
    }

    /** A removal in {@code owner}'s region of the seed, as long as that has not changed hands. */
    static Removal removalAt(Digest owner, String entityId, long version) {
        return new Removal(entityId, version, home(owner), 1);
    }

    static List<PlacementEntry> seed() {
        return List.of(new PlacementEntry(BUBBLE_A, cell(1), A), new PlacementEntry(BUBBLE_B, cell(2), B),
                       new PlacementEntry(BUBBLE_C, cell(3), C));
    }

    private World(long seed) {
        this.log = new ScriptedLog();
        this.whole = new OwnershipMaps();
        this.runs = new Random(seed);
        this.identifiers = new Random(~seed);
    }

    private World(World from) {
        var twins = new HashMap<ScriptedLog.Submission, ScriptedLog.Submission>();
        log = from.log.copy(twins);
        whole = from.whole.copy();
        runs = copy(from.runs);
        identifiers = copy(from.identifiers);
        from.nodes.forEach((digest, node) -> nodes.put(digest, new TestNode(this, node)));
        names.putAll(from.names);
        minted.addAll(from.minted);
        tick = from.tick;
        checking = from.checking;
        from.queued.forEach(s -> queued.add(twins.computeIfAbsent(s, log::twin)));
        cutOff.addAll(from.cutOff);
        from.creators.forEach((id, of) -> creators.put(id, new HashSet<>(of)));
        replayed = from.replayed;
        unreadable = from.unreadable;
        shown.putAll(from.shown);
        everMoved.addAll(from.everMoved);
        from.ended.forEach((id, of) -> ended.put(id, new HashSet<>(of)));
        from.openings.forEach((node, at) -> openings.put(node, new TreeMap<>(at)));
        dead.addAll(from.dead);
        inLog.addAll(from.inLog);
        firstAt.putAll(from.firstAt);
        current.putAll(from.current);
        from.closed.forEach((node, runs) -> closed.put(node, new HashSet<>(runs)));
        livesKeptApart = from.livesKeptApart;
        lives.putAll(from.lives);
        asked.addAll(from.asked);
        holdMail = from.holdMail;
        mail.addAll(from.mail);
        handed = from.handed;
        ageing = from.ageing;
        ages.putAll(from.ages);
        from.sentAt.forEach((id, by) -> sentAt.put(id, new TreeMap<>(by)));
        goBack.addAll(from.goBack);
        wentBack = from.wentBack;
        departed.addAll(from.departed);
        goneWithARun.addAll(from.goneWithARun);
        deleted.addAll(from.deleted);
        backups = from.backups;
        from.kept.forEach((node, runs) -> kept.put(node, new TreeMap<>(runs)));
    }

    /**
     * An independent copy of the world as it stands, between two steps: what is done to either leaves the other as it
     * is. {@link OwnershipCopyTest} fails when a field is added here, or to a class copied with it, and not copied.
     */
    World copy() {
        return new World(this);
    }

    private static Random copy(Random source) {
        try {
            var bytes = new ByteArrayOutputStream();
            try (var out = new ObjectOutputStream(bytes)) {
                out.writeObject(source);
            }
            try (var in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
                return (Random) in.readObject();
            }
        } catch (IOException | ClassNotFoundException e) {
            throw new AssertionError(e);
        }
    }

    long freshRun() {
        return runs.nextLong();
    }

    /**
     * A minter for one incarnation of a node: the production one, on the world's ticks and the seeded source, which a
     * restart does not rewind. An identifier that the world's minters have given twice fails the test.
     */
    EntityIdMinter minter() {
        var production = new RandomEntityIdMinter(() -> EPOCH + tick, identifiers);
        return () -> {
            var id = production.mint();
            assertTrue(minted.add(id), () -> "minted twice: " + id);
            return id;
        };
    }

    String name(Digest node) {
        return names.getOrDefault(node, node.toString());
    }

    TestNode node(Digest digest) {
        return nodes.get(digest);
    }

    TestNode a() {
        return node(A);
    }

    TestNode b() {
        return node(B);
    }

    TestNode c() {
        return node(C);
    }

    TestNode p() {
        return node(P);
    }

    private TestNode add(String name, Digest digest, boolean padding, List<PlacementEntry> seed) {
        names.put(digest, name);
        var node = new TestNode(this, digest, padding);
        node.seed = seed;
        nodes.put(digest, node);
        return node;
    }

    /** The four nodes, not yet opened: nothing is submitted. */
    static World unopened(long randomSeed) {
        var world = new World(randomSeed);
        world.add("A", A, false, seed());
        world.add("B", B, false, seed());
        world.add("C", C, false, seed());
        world.add("P", P, true, null);
        var all = List.of(A, B, C, P);
        world.log.members(all);
        world.nodes.values().forEach(n -> n.view.addAll(all));
        return world;
    }

    /** The four nodes, seeded and opened: every map holds four runs and three bubbles. */
    static World open() {
        return open(true);
    }

    /** @param checking whether {@link #check} does anything: not in a replay of what has been checked */
    static World open(boolean checking) {
        var world = unopened(1);
        world.checking = checking;
        world.settle();
        world.nodes.values().forEach(n -> {
            assertTrue(n.outbox.isOpen(n.self, n.maps), () -> n + " is not open");
            assertTrue(n.maps.placement().isSeeded());
        });
        return world;
    }

    void tickAll() {
        tick++;
        nodes.values().forEach(TestNode::tick);
        check();
    }

    /** Delivers the node's next block. I4: a batch that is repeated, or comes late, leaves its maps as they were. */
    void deliver(TestNode node) {
        replay();
        byte[] before = null;
        var height = node.log.height() + 1;
        if (node.alive && node.log.behind() && dead.contains(height)) {
            before = node.checkpoint();
        }
        node.log.deliver();
        if (before != null) {
            assertArrayEquals(before, node.checkpoint(),
                              () -> "I4: " + node + " changed on the batch at height " + height);
        }
        check();
    }

    void created(String entityId, Digest node) {
        replay();
        creators.computeIfAbsent(entityId, id -> new HashSet<>()).add(node);
        ended.getOrDefault(entityId, new HashSet<>()).remove(node);
    }

    /** Whether the node has made an entity under the identifier, in any of its incarnations. */
    boolean madeBy(String entityId, Digest node) {
        return creators.getOrDefault(entityId, Set.of()).contains(node);
    }

    /** Whether a block has shown a move of the identifier. */
    boolean moved(String entityId) {
        replay();
        return everMoved.contains(entityId);
    }

    /**
     * Whether the node's run is open: the run that the log makes current for it, at the height the node has applied, is
     * one this incarnation opened. From the identifiers in the log and the node's own submissions, not from its maps.
     */
    boolean open(TestNode node) {
        replay();
        var current = currentRun(node);
        return current != null && node.openedRuns.contains(current);
    }

    /** Whether two nodes have made an entity under the identifier. */
    boolean repeated(String entityId) {
        return creators.getOrDefault(entityId, Set.of()).size() > 1;
    }

    private void replay() {
        while (!unreadable && replayed < log.height()) {
            long height = replayed + 1;
            try {
                var batches = log.batches(height);
                int late = 0;
                for (var batch : batches) {
                    late += noteWhetherDead(batch, height) ? 1 : 0;
                    replay(batch, height);
                }
                if (!batches.isEmpty() && late == batches.size()) {
                    dead.add(height);
                }
                replayed++;
            } catch (UnknownBatchFormatException e) {
                unreadable = true;
            }
        }
    }

    private void replay(Batch batch, long height) {
        var buried = List.copyOf(whole.ownership().tombstones().keySet());
        var marks = new HashMap<String, Double>();
        Stream.concat(batch.moves().stream().map(Move::entityId), batch.removals().stream().map(Removal::entityId))
              .forEach(id -> whole.ownership().owned(id).ifPresent(e -> marks.put(id, mark(e.state()))));
        var result = whole.apply(batch, height);
        if (livesKeptApart) {
            sameLife(batch, result, marks);
        }
        result.moved().forEach(m -> {
            everMoved.add(m.move().entityId());
            shown.putIfAbsent(m.move().entityId(), new Shown(height, m.now().creator()));
        });
        result.removed()
              .forEach(r -> ended.computeIfAbsent(r.entityId(), id -> new HashSet<>())
                                 .addAll(creators.getOrDefault(r.entityId(), Set.of())));
        buried.stream().filter(id -> !whole.ownership().tombstones().containsKey(id)).forEach(shown::remove);
    }

    /**
     * A move takes the life that the map holds, or, the first of an identifier, the one made last; a removal takes a
     * life whose removal its node was asked for. Not of an identifier that two nodes have made.
     */
    private void sameLife(Batch batch, ApplyResult result, Map<String, Double> before) {
        for (var moved : result.moved()) {
            var id = moved.move().entityId();
            var expected = before.containsKey(id) ? before.get(id) : lives.get(id);
            if (!repeated(id) && expected != null) {
                assertEquals(expected, mark(moved.move().state()),
                             () -> "a move of another life of " + id + " took effect: " + batch);
            }
        }
        for (var removed : result.removed()) {
            var id = removed.entityId();
            if (!repeated(id)) {
                assertTrue(asked.contains(batch.id().node() + "|" + id + "|" + before.get(id)),
                           () -> "a removal of another life of " + id + " took effect: " + batch);
            }
        }
    }

    /** The height of the first block with the batch, or 0 if the log does not hold it. */
    long heightOf(BatchId id) {
        replay();
        return firstAt.getOrDefault(id, 0L);
    }

    /** Batches that came out of the log again, or too late to count. */
    int repeatedOrLate() {
        replay();
        return dead.size();
    }

    /** From the identifiers in the log alone, not from the maps: which run of a node is current at each block. */
    private boolean noteWhetherDead(Batch batch, long height) {
        firstAt.putIfAbsent(batch.id(), height);
        var node = batch.id().node();
        var run = batch.id().run();
        var past = closed.computeIfAbsent(node, n -> new HashSet<>());
        if (!inLog.add(batch.id()) || past.contains(run)) {
            return true;
        } else if (batch.opens()) {
            openings.computeIfAbsent(node, n -> new TreeMap<>()).put(height, run);
            var previous = current.put(node, run);
            if (previous != null) {
                past.add(previous);
            }
        } else if (!Long.valueOf(run).equals(current.get(node))) {
            inLog.remove(batch.id());
            return true;
        }
        return false;
    }

    /** Delivers every block the node has not seen. */
    void catchUp(TestNode node) {
        while (node.alive && node.log.behind()) {
            deliver(node);
        }
    }

    void deliverAll() {
        nodes.values().forEach(this::catchUp);
    }

    long decide(ScriptedLog.Submission submission) {
        return log.decide(submission);
    }

    /**
     * Puts into the log a batch 0 of another run of {@code node}, as a late opening of an older run would be: the
     * node's current run is closed by it. Nobody has applied it yet.
     */
    void closeRun(Digest node) {
        log.append(OwnershipCodec.encode(new Batch(Batch.FORMAT, new BatchId(node, freshRun(), 0), false, List.of(),
                                                   null, 0, List.of(), List.of(), 0)));
    }

    /** The one submission of {@code node} that is pending. */
    ScriptedLog.Submission only(Digest node) {
        var pending = log.pendingFrom(node);
        assertEquals(1, pending.size(), () -> name(node) + " has pending " + pending);
        return pending.getFirst();
    }

    /**
     * Ticks, decides everything in the order submitted and delivers to every node, until a round submits nothing. The
     * first {@code skip} nodes of {@code absent} get nothing and do nothing.
     */
    void settle(TestNode... absent) {
        var out = Set.of(absent);
        this.absent = out;
        try {
            settle(out);
        } finally {
            this.absent = Set.of();
        }
    }

    private void settle(Set<TestNode> out) {
        for (int round = 0; round < 200; round++) {
            handed = false;
            tick++;
            nodes.values().stream().filter(n -> !out.contains(n)).forEach(TestNode::tick);
            var mine = log.pending()
                          .stream()
                          .filter(s -> !queued.contains(s) && out.stream().noneMatch(n -> n.self.equals(s.from)))
                          .toList();
            mine.forEach(log::decide);
            var delivered = false;
            for (var node : nodes.values()) {
                if (!out.contains(node) && node.alive) {
                    while (node.log.behind()) {
                        delivered = true;
                        deliver(node);
                    }
                }
            }
            List.copyOf(mail)
                .stream()
                .filter(m -> !out.contains(node(m.from())) && !out.contains(node(m.to())))
                .forEach(this::hand);
            check();
            if (mine.isEmpty() && !delivered && !handed) {
                return;
            }
        }
        throw new AssertionError("the world does not settle: " + log.pending());
    }

    /**
     * The node's run ends with what it holds. An entity that never moved, or whose move was not decided, is in no map:
     * it goes with the run, unless the run's last backup has it.
     */
    void runGone(TestNode node, Collection<String> entityIds) {
        var backup = kept(node.self, node.outbox.run());
        var backedUp = new HashSet<String>();
        if (backup != null) {
            Stream.concat(backup.regions().stream(), backup.given().stream()).forEach(r -> r.entities().forEach(e -> {
                backedUp.add(e.entityId());
                if (e.version() == 0 && e.removing() && entityIds.contains(e.entityId())) {
                    deleted.add(e.entityId()); // not taken up from there
                }
            }));
        }
        for (var id : entityIds) {
            if (node.maps.ownership().creator(id).isEmpty() && !backedUp.contains(id)) {
                goneWithARun.add(id);
            }
        }
    }

    /** The others keep the backup, unless the log has closed the run: what may be named by then must stay as it is. */
    boolean keep(Backup backup) {
        replay();
        if (!whole.ownership().isCurrent(backup.node(), backup.run())) {
            return false;
        }
        kept.computeIfAbsent(backup.node(), n -> new TreeMap<>()).put(backup.run(), backup);
        return true;
    }

    /** The newest backup of the run, or null. */
    Backup kept(Digest node, long run) {
        return kept.getOrDefault(node, new TreeMap<>()).get(run);
    }

    /** The live nodes that run the entity. */
    List<TestNode> runners(String entityId) {
        return nodes.values().stream().filter(n -> n.running().contains(entityId)).toList();
    }

    /**
     * The invariants of RDR-025's "Test Plan" that hold between any two steps. I1: at most one node runs an entity.
     * I2: an entity is run, or there is a listed reason why not; that a move of it is undecided is none. I5: a node
     * that applied the whole log has the maps the log gives. I6: a node whose run is not open runs nothing: one that
     * has not applied its first batch, and one whose run a late opening closed and that has not applied the batch 0 of
     * its new run. I4 is checked in {@link #deliver}.
     * <p>
     * Which batches a node has applied, whether its run is open and what it has asked for come from the world's own
     * record ({@link #open}, {@link TestNode#appliedIds} and the fields beside it), not from the functions under test.
     */
    void check() {
        if (!checking) {
            return;
        }
        replay();
        var runner = new HashMap<String, TestNode>();
        var run = new HashSet<String>();
        for (var node : nodes.values()) {
            if (!node.alive) {
                continue;
            }
            var running = node.running();
            if (!open(node)) {
                assertTrue(running.isEmpty(), () -> "I6: " + node + " runs " + running + " while its run is not open");
            }
            for (var id : running) {
                // Unless the map makes it the owner: the entity it then runs is the other one, moved to it.
                assertTrue(!node.rejected.contains(id) || node.self.equals(owner(node, id)),
                           () -> node + " runs " + id + ", which it has rejected");
                run.add(id);
                var other = runner.put(id, node);
                if (other == null || cutOff.contains(node.self) || cutOff.contains(other.self)) {
                    continue;
                }
                assertTrue(repeated(id) && (hasNotSeenTheRepeat(node, id) || hasNotSeenTheRepeat(other, id)),
                           () -> "I1: " + id + " runs on " + other + " and on " + node);
            }
        }
        if (!unreadable) {
            checkNothingIsDropped(run);
        }
    }

    /**
     * The window in which two nodes may run one identifier: a node that made an entity under it has not yet applied the
     * block that shows another node's, or no block shows any.
     */
    private boolean hasNotSeenTheRepeat(TestNode node, String entityId) {
        if (!creators.getOrDefault(entityId, Set.of()).contains(node.self)) {
            return false;
        }
        var first = shown.get(entityId);
        return first == null || !first.creator.equals(node.self) && node.log.height() < first.height;
    }

    private void checkNothingIsDropped(Set<String> run) {
        var map = whole.ownership();
        for (var node : nodes.values()) {
            if (node.alive && node.failure == null && !node.log.behind()) {
                // Maps are equal when their checkpoints are; assertEquals is left to say how they are not.
                if (!Arrays.equals(wholeCheckpoint.of(whole), node.checkpoint())) {
                    assertEquals(whole, node.maps, () -> "I5: " + node + " differs from a replay of the log");
                }
            }
        }
        if (whole.isStanding() || nodes.values().stream().anyMatch(n -> n.maps.isStanding())) {
            return; // nothing is to run, or not everywhere
        }
        // In the map and not removed: run, or waited for, or frozen at the owner, or the owner cannot run it now.
        map.entities().forEach((id, entry) -> {
            var owner = node(entry.owner());
            if (run.contains(id) || owner == null || !owner.alive || owner.failure != null || owner.log.behind()
                || !open(owner) || map.isPadding(owner.self)) {
                return;
            }
            var waits = entry.awaited() != null && !owner.got.contains(wait(id, entry.awaited()));
            assertTrue(waits || waitsForTheLog(owner, id, entry.version()) || lacksRegion(whole, owner, id),
                       () -> "I2: " + id + " is owned by " + owner + ", which does not run it and has no listed reason");
        });
        // Never in the map: run or frozen by its creator, held there by a padding member, or waiting for its run to open.
        // A node that has not caught up may know of a change of placement that the log has since undone.
        for (var node : nodes.values()) {
            if (!node.alive || node.failure != null || !open(node) || map.isPadding(node.self)) {
                continue;
            }
            for (var id : node.creations.snapshot().ids()) {
                if (shown.containsKey(id) || ended.getOrDefault(id, Set.of()).contains(node.self) || run.contains(id)) {
                    continue;
                }
                assertTrue(waitsForTheLog(node, id, 0) || lacksRegion(whole, node, id)
                           || node.log.behind() && lacksRegion(node.maps, node, id),
                           () -> "I2: " + id + " is in no map and " + node + ", its creator, does not run it");
            }
        }
    }

    /**
     * Whether the node has a removal for the entity at this version that has not taken effect in its maps, or the entity
     * stands at the distance limit and a batch with a move of it has not.
     */
    private static boolean waitsForTheLog(TestNode node, String entityId, long version) {
        return Long.valueOf(version).equals(node.askedRemovals.get(entityId)) || node.submitted.stream()
        .filter(b -> !node.appliedIds.contains(b.id()))
        .anyMatch(b -> node.atLimit.contains(entityId) && b.moves()
                                                                  .stream()
                                                                  .anyMatch(m -> m.entityId().equals(entityId)
                                                                                 && m.version() == version)
                       || b.removals()
                           .stream()
                           .anyMatch(r -> r.entityId().equals(entityId) && r.version() == version));
    }

    /** The run that the log makes current for the node, at the height that the node has applied; or null. */
    private Long currentRun(TestNode node) {
        var runs = openings.get(node.self);
        var current = runs == null ? null : runs.floorEntry((long) node.log.height());
        return current == null ? null : current.getValue();
    }

    /**
     * Whether, by {@code maps}, the run that the node has open does not host the region that the entity is in, or that region
     * waits for its state. By both places: that in the map, and that in the node's store.
     */
    private boolean lacksRegion(OwnershipMaps maps, TestNode node, String entityId) {
        var resident = node.store.get(entityId);
        return Stream.concat(maps.ownership().owned(entityId).map(OwnershipMap.Owned::bubble).stream(),
                             resident == null ? Stream.empty()
                                              : maps.placement().entries().stream()
                                                    .filter(e -> e.cell().equals(resident.cell()))
                                                    .map(PlacementEntry::bubble))
                     .anyMatch(region -> {
                         var hosting = maps.placement().hosting(region).orElseThrow();
                         return !maps.placement().get(region).orElseThrow().node().equals(node.self)
                                || !hosting.run().run().stream().boxed().toList().equals(
                         Stream.ofNullable(currentRun(node)).toList())
                                || hosting.awaited() != null;
                     });
    }

    /** I5: the live nodes that applied the whole log have maps with equal bytes. */
    void assertMapsEqual() {
        var caught = nodes.values().stream().filter(n -> n.alive && !n.log.behind()).toList();
        assertTrue(caught.size() > 1, "fewer than two nodes caught up");
        for (var node : caught) {
            assertEquals(caught.getFirst().maps, node.maps, () -> caught.getFirst() + " and " + node + " differ");
        }
    }

    /**
     * Creates an entity on A under an identifier of the test's choice, past the minter
     * ({@link TestNode#createPastTheMinter}), and moves it to B, applied everywhere.
     */
    void moveToB(String entityId) {
        a().createPastTheMinter(entityId, cell(1));
        a().cross(entityId, BUBBLE_B);
        settle();
        assertEquals(List.of(b()), runners(entityId));
    }

    /** The same under the identifier that A mints. */
    String moveToB() {
        var entityId = a().create(cell(1));
        a().cross(entityId, BUBBLE_B);
        settle();
        assertEquals(List.of(b()), runners(entityId));
        return entityId;
    }

    /** The entity's owner in {@code node}'s map, or null. */
    static Digest owner(TestNode node, String entityId) {
        return node.maps.ownership().owned(entityId).map(OwnershipMap.Owned::owner).orElse(null);
    }
}
