/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;

import java.util.*;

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

    static final UUID BUBBLE_A = new UUID(0, 1);
    static final UUID BUBBLE_B = new UUID(0, 2);
    static final UUID BUBBLE_C = new UUID(0, 3);

    final ScriptedLog              log   = new ScriptedLog();
    final Map<Digest, TestNode>    nodes = new LinkedHashMap<>();
    final Map<Digest, String>      names = new HashMap<>();
    private final Random           runs;
    long                           tick;
    /** Batches that stay in a committee member's queue: {@link #settle} does not decide them. */
    final Set<ScriptedLog.Submission> queued = new HashSet<>();
    /** I1's stated exception (D10): a node an operator reassigned while it was cut off and still running. */
    final Set<Digest> cutOff = new HashSet<>();
    /** Identifiers two nodes made: until the second applies the block that shows it, both entities run. */
    final Set<String> repeatedIds = new HashSet<>();

    /** The maps the whole log gives: what I2 calls "the map". Replayed as blocks come. */
    private final OwnershipMaps whole = new OwnershipMaps();
    private int                 replayed;
    /** Entities the log has ever moved: once one is gone from the map again, it was removed. */
    private final Set<String>   mapped = new HashSet<>();
    private boolean             unreadable;

    static Digest digest(String name) {
        return DigestAlgorithm.DEFAULT.digest(name.getBytes());
    }

    /** A cell at level 1; the cells of different {@code i} are disjoint. */
    static TetreeKey<?> cell(int i) {
        return TetreeKey.create((byte) 1, i, 0);
    }

    static List<PlacementEntry> seed() {
        return List.of(new PlacementEntry(BUBBLE_A, cell(1), A), new PlacementEntry(BUBBLE_B, cell(2), B),
                       new PlacementEntry(BUBBLE_C, cell(3), C));
    }

    private World(long seed) {
        this.runs = new Random(seed);
    }

    long freshRun() {
        return runs.nextLong();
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
        var world = unopened(1);
        world.settle();
        world.nodes.values().forEach(n -> {
            assertTrue(n.outbox.firstBatchApplied(n.self, n.maps), () -> n + " is not open");
            assertTrue(n.maps.placement().isSeeded());
        });
        return world;
    }

    void tickAll() {
        tick++;
        nodes.values().forEach(TestNode::tick);
        check();
    }

    /** Delivers the node's next block. I4: a batch the node has had before leaves its maps as they were. */
    void deliver(TestNode node) {
        byte[] before = null;
        if (node.alive && node.log.behind() && isRepeat(node.log.height() + 1)) {
            before = node.maps.checkpoint();
        }
        node.log.deliver();
        if (before != null) {
            assertArrayEquals(before, node.maps.checkpoint(), () -> "I4: " + node + " changed on a repeat");
        }
        check();
    }

    private boolean isRepeat(long height) {
        replay();
        if (height > replayed) {
            return false;
        }
        var id = log.block(height).id();
        for (long h = 1; h < height; h++) {
            if (log.block(h).id().equals(id)) {
                return true;
            }
        }
        return false;
    }

    private void replay() {
        while (!unreadable && replayed < log.height()) {
            try {
                whole.apply(log.block(replayed + 1), replayed + 1)
                     .moved()
                     .forEach(m -> mapped.add(m.move().entityId()));
                replayed++;
            } catch (UnknownBatchFormatException e) {
                unreadable = true;
            }
        }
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
        for (int round = 0; round < 50; round++) {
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
            check();
            if (mine.isEmpty() && !delivered) {
                return;
            }
        }
        throw new AssertionError("the world does not settle: " + log.pending());
    }

    /** The live nodes that run the entity. */
    List<TestNode> runners(String entityId) {
        return nodes.values().stream().filter(n -> n.running().contains(entityId)).toList();
    }

    /**
     * The invariants of RDR-025's "Test Plan" that hold between any two steps. I1: at most one node runs an entity.
     * I2: an entity is run, or there is a listed reason why not. I5: a node that applied the whole log has the maps the
     * log gives. I6: a node that has not applied its first batch runs nothing. I4 is checked in {@link #deliver}.
     */
    void check() {
        var seen = new HashMap<String, TestNode>();
        for (var node : nodes.values()) {
            if (!node.alive) {
                continue;
            }
            var running = node.running();
            if (!node.outbox.firstBatchApplied(node.self, node.maps)) {
                assertTrue(running.isEmpty(), () -> "I6: " + node + " runs " + running + " before its first batch");
            }
            for (var id : running) {
                if (cutOff.contains(node.self) || repeatedIds.contains(id)) {
                    continue;
                }
                var other = seen.put(id, node);
                assertTrue(other == null, () -> "I1: " + id + " runs on " + other + " and on " + node);
            }
        }
        replay();
        if (!unreadable) {
            checkNothingIsDropped(seen.keySet());
        }
    }

    private void checkNothingIsDropped(Set<String> run) {
        var map = whole.ownership();
        for (var node : nodes.values()) {
            if (node.alive && node.failure == null && !node.log.behind()) {
                assertEquals(whole, node.maps, () -> "I5: " + node + " differs from a replay of the log");
            }
        }
        // In the map and not removed: run, or frozen at the owner, or the owner cannot run it now.
        map.entities().forEach((id, entry) -> {
            var owner = node(entry.owner());
            if (run.contains(id) || repeatedIds.contains(id) || owner == null || !owner.alive || owner.failure != null
                || owner.log.behind() || !owner.outbox.firstBatchApplied(owner.self, owner.maps)
                || map.isPadding(owner.self)) {
                return;
            }
            var verdict = owner.verdict(id);
            assertTrue(verdict == RunRule.Verdict.RUN || verdict == RunRule.Verdict.UNDECIDED
                       || verdict == RunRule.Verdict.PLACED_ELSEWHERE,
                       () -> "I2: " + id + " is owned by " + owner + ", which says " + verdict);
        });
        // Never in the map: run or frozen by its creator, or held there by a padding member.
        for (var node : nodes.values()) {
            if (!node.alive || node.failure != null) {
                continue;
            }
            for (var id : node.created) {
                if (mapped.contains(id) || repeatedIds.contains(id)) {
                    continue;
                }
                var verdict = node.verdict(id);
                assertTrue(verdict == RunRule.Verdict.RUN || verdict == RunRule.Verdict.UNDECIDED
                           || verdict == RunRule.Verdict.PLACED_ELSEWHERE || verdict == RunRule.Verdict.PADDING,
                           () -> "I2: " + id + " is in no map and " + node + ", its creator, says " + verdict);
            }
        }
    }

    /** I5: the live nodes that applied the whole log have maps with equal bytes. */
    void assertMapsEqual() {
        var caught = nodes.values().stream().filter(n -> n.alive && !n.log.behind()).toList();
        assertTrue(caught.size() > 1, "fewer than two nodes caught up");
        for (var node : caught) {
            assertEquals(caught.getFirst().maps, node.maps, () -> caught.getFirst() + " and " + node + " differ");
        }
    }

    /** Creates an entity on A and moves it to {@code to}, applied everywhere. */
    void moveToB(String entityId) {
        a().create(entityId, cell(1));
        a().cross(entityId, BUBBLE_B);
        settle();
        assertEquals(List.of(b()), runners(entityId));
    }

    /** The entity's owner in {@code node}'s map, or null. */
    static Digest owner(TestNode node, String entityId) {
        return node.maps.ownership().owned(entityId).map(OwnershipMap.Owned::owner).orElse(null);
    }
}
