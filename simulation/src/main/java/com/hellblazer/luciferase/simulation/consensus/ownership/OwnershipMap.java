/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.*;
import java.util.function.BiPredicate;

/**
 * The ownership map (RDR-025, "The ownership map"): for each entity that was ever moved its owner, bubble, version,
 * creator, last snapshot and what it waits for, or a tombstone; and for each node its current run, the padding mark of
 * that run, which of its batches have been applied, and its closed runs.
 * <p>
 * Read-only outside this package. {@link OwnershipMaps} applies the rules that change it. Every collection is sorted,
 * so nothing that is computed from the map depends on a hash seed or on the order of insertion. Not thread-safe.
 */
public final class OwnershipMap {

    /** One order for nodes, the same on every node: algorithm, then the digest's words unsigned. */
    public static final Comparator<Digest> NODE_ORDER = Comparator.<Digest>comparingInt(Digest::digestCode)
                                                                  .thenComparing(Digest::getLongs,
                                                                                 Arrays::compareUnsigned);

    /**
     * The owner of an entity still has to get its state from the node that ran it before.
     *
     * @param from    the node that owes the state
     * @param run     that node's run then
     * @param version the handover version: the one that the move produced by which {@code from} gave the entity away. A
     *                reassignment leaves it as it is, so it can be lower than the entry's
     */
    public record Wait(Digest from, long run, long version) {
        public Wait {
            Objects.requireNonNull(from, "from");
        }
    }

    /**
     * An entity that was moved and not removed.
     *
     * @param state   the last snapshot from the log
     * @param awaited what the owner waits for before it runs the entity, or null
     */
    public record Owned(Digest owner, UUID bubble, long version, Digest creator, EntityState state, Wait awaited) {

        /** An entry that waits for nothing. */
        public Owned(Digest owner, UUID bubble, long version, Digest creator, EntityState state) {
            this(owner, bubble, version, creator, state, null);
        }

        Owned waitingFor(Wait wait) {
            return new Owned(owner, bubble, version, creator, state, wait);
        }

        Owned in(UUID region, Digest host) {
            return new Owned(host, region, version, creator, state, awaited);
        }
    }

    /** What is left of a removed entity: it has no owner. {@code height} is that of the block with the removal. */
    public record Tombstone(long version, Digest creator, long height) {
    }

    /**
     * What the map holds for one node.
     *
     * @param run                the current run
     * @param padding            the mark from that run's batch 0
     * @param appliedThrough     every batch of the run up to this sequence has been applied
     * @param appliedThroughSeen the highest {@code seen} of those batches
     * @param above              applied batches beyond a gap: sequence to {@code seen}
     * @param closed             earlier runs, all closed
     * @param silentBy           the member whose entry stands against the node since its last beat, or null
     * @param evictedBy          null, or the member whose entry evicted the node and who leads the takeover: then the
     *                           current run is closed too, until the node opens another
     */
    public record NodeRun(long run, boolean padding, long appliedThrough, long appliedThroughSeen,
                          NavigableMap<Long, Long> above, NavigableSet<Long> closed,
                          Digest silentBy, Digest evictedBy) {
        public NodeRun {
            above = Collections.unmodifiableNavigableMap(new TreeMap<>(above));
            closed = Collections.unmodifiableNavigableSet(new TreeSet<>(closed));
        }

        /** How many batches of the run have been applied, batch 0 included. Each one renewed the node's lease. */
        public long beats() {
            return appliedThrough + 1 + above.size();
        }
    }

    private final TreeMap<String, Owned>            owned      = new TreeMap<>();
    private final TreeMap<String, Tombstone>        tombstones = new TreeMap<>();
    /** The owned entities whose entry has a wait: what a node asks for every tick. */
    private final TreeSet<String>                   waiting    = new TreeSet<>();
    private final TreeMap<Digest, NavigableSet<String>> byCreator = new TreeMap<>(NODE_ORDER);
    private final TreeMap<Digest, NodeRun>          nodes      = new TreeMap<>(NODE_ORDER);
    /** Per node and run the newest backup that the run called confirmed, while the maps name the run. */
    private final TreeMap<Digest, NavigableMap<Long, BackupName>> confirmed = new TreeMap<>(NODE_ORDER);

    OwnershipMap() {
    }

    OwnershipMap copy() {
        var copy = new OwnershipMap();
        copy.owned.putAll(owned);
        copy.waiting.addAll(waiting);
        tombstones.forEach(copy::putTombstone);
        copy.nodes.putAll(nodes);
        confirmed.forEach((node, runs) -> copy.confirmed.put(node, new TreeMap<>(runs)));
        return copy;
    }

    public Optional<Owned> owned(String entityId) {
        return Optional.ofNullable(owned.get(entityId));
    }

    public Optional<Tombstone> tombstone(String entityId) {
        return Optional.ofNullable(tombstones.get(entityId));
    }

    /** The version the next move or removal of the entity has to name: 0 for one that is not in the map. */
    public long version(String entityId) {
        var entry = owned.get(entityId);
        if (entry != null) {
            return entry.version();
        }
        var tombstone = tombstones.get(entityId);
        return tombstone == null ? 0 : tombstone.version();
    }

    /** The creator of an entity that is in the map, a tombstoned one included. */
    public Optional<Digest> creator(String entityId) {
        var entry = owned.get(entityId);
        if (entry != null) {
            return Optional.of(entry.creator());
        }
        return tombstone(entityId).map(Tombstone::creator);
    }

    /** Every entity that was moved and not removed, in identifier order. */
    public SortedMap<String, Owned> entities() {
        return Collections.unmodifiableSortedMap(owned);
    }

    /** Those of {@link #entities} whose owner waits for their state, in identifier order. */
    public SortedSet<String> waiting() {
        return Collections.unmodifiableSortedSet(waiting);
    }

    /** What the entity's owner waits for; empty if nothing, and for an entity that is not in the map or was removed. */
    public Optional<Wait> awaited(String entityId) {
        return owned(entityId).map(Owned::awaited);
    }

    /** Every tombstone, in identifier order. */
    public SortedMap<String, Tombstone> tombstones() {
        return Collections.unmodifiableSortedMap(tombstones);
    }

    public Optional<NodeRun> node(Digest node) {
        return Optional.ofNullable(nodes.get(node));
    }

    SortedMap<Digest, NodeRun> nodes() {
        return Collections.unmodifiableSortedMap(nodes);
    }

    /** Whether {@code run} is the node's current run, and open: not that of an evicted node. */
    public boolean isCurrent(Digest node, long run) {
        var state = nodes.get(node);
        return state != null && state.run() == run && state.evictedBy() == null;
    }

    /** Whether {@code run} of the node is closed: its batches have no effect any more. */
    public boolean isClosed(Digest node, long run) {
        var state = nodes.get(node);
        return state != null && (state.closed().contains(run) || state.run() == run && state.evictedBy() != null);
    }

    /**
     * Whether the batch is recorded as applied. Answers for the node's current run only: of a closed run the map keeps
     * no more than that it is closed.
     */
    public boolean isApplied(BatchId id) {
        var state = nodes.get(id.node());
        return state != null && state.run() == id.run()
               && (id.sequence() <= state.appliedThrough() || state.above().containsKey(id.sequence()));
    }

    /** Whether the node was evicted and has not opened a run since. */
    public boolean isEvicted(Digest node) {
        var state = nodes.get(node);
        return state != null && state.evictedBy() != null;
    }

    /** Whether the node's current run has the padding mark. A node that never opened a run has none. */
    public boolean isPadding(Digest node) {
        var state = nodes.get(node);
        return state != null && state.padding();
    }

    /**
     * Whether {@code sourceRun} still names the node's run: a node without a run matches the empty one only. The run of
     * an evicted node goes on matching until the node opens another: a takeover names it.
     */
    public boolean matches(Digest node, SourceRun sourceRun) {
        var state = nodes.get(node);
        if (state == null) {
            return sourceRun.run().isEmpty();
        }
        return sourceRun.run().isPresent() && sourceRun.run().getAsLong() == state.run();
    }

    /** The greatest removal height among the tombstones of the entities the node created. */
    public OptionalLong highestTombstone(Digest creator) {
        var ids = byCreator.get(creator);
        if (ids == null) {
            return OptionalLong.empty();
        }
        return ids.stream().mapToLong(id -> tombstones.get(id).height()).max();
    }

    /** The newest backup that the run called confirmed: a takeover names no older one. */
    public Optional<BackupName> confirmed(Digest node, long run) {
        return Optional.ofNullable(confirmed.getOrDefault(node, Collections.emptyNavigableMap()).get(run));
    }

    SortedMap<Digest, NavigableMap<Long, BackupName>> confirmed() {
        return Collections.unmodifiableSortedMap(confirmed);
    }

    // Changes, made by OwnershipMaps only.

    /** Batches of one run can be applied out of order, so the newest counts and not the last. */
    void confirm(Digest node, long run, BackupName backup) {
        confirmed.computeIfAbsent(node, n -> new TreeMap<>())
                 .merge(run, backup, (was, is) -> is.tick() >= was.tick() ? is : was);
    }

    /** Forgets the backups of closed runs that {@code named} does not want any more. */
    void forgetBackups(BiPredicate<Digest, Long> named) {
        confirmed.forEach((node, runs) -> runs.keySet().removeIf(run -> isClosed(node, run) && !named.test(node, run)));
        confirmed.values().removeIf(Map::isEmpty);
    }

    void put(String entityId, Owned entry) {
        owned.put(entityId, entry);
        if (entry.awaited() == null) {
            waiting.remove(entityId);
        } else {
            waiting.add(entityId);
        }
    }

    void bury(String entityId, Tombstone tombstone) {
        owned.remove(entityId);
        waiting.remove(entityId);
        putTombstone(entityId, tombstone);
    }

    private void putTombstone(String entityId, Tombstone tombstone) {
        tombstones.put(entityId, tombstone);
        byCreator.computeIfAbsent(tombstone.creator(), k -> new TreeSet<>()).add(entityId);
    }

    /** Closes the node's current run, if any, and makes {@code run} current. */
    void open(Digest node, long run, boolean padding, long seen) {
        var previous = nodes.get(node);
        var closed = new TreeSet<Long>();
        if (previous != null) {
            closed.addAll(previous.closed());
            closed.add(previous.run());
        }
        nodes.put(node, new NodeRun(run, padding, 0, seen, new TreeMap<>(), closed, null, null));
    }

    /** Records a batch of the current run as applied: a beat, which clears what was said against the node. */
    void record(BatchId id, long seen) {
        var state = nodes.get(id.node());
        long through = state.appliedThrough();
        long throughSeen = state.appliedThroughSeen();
        var above = new TreeMap<>(state.above());
        above.put(id.sequence(), seen);
        while (!above.isEmpty() && above.firstKey() == through + 1) {
            through++;
            throughSeen = Math.max(throughSeen, above.pollFirstEntry().getValue());
        }
        nodes.put(id.node(), new NodeRun(state.run(), state.padding(), through, throughSeen, above, state.closed(),
                                    null, null));
    }

    /**
     * Notes that {@code member} calls the node silent.
     *
     * @return whether that evicted the node: another member's entry stood against it
     */
    boolean silent(Silent entry, Digest member) {
        var state = nodes.get(entry.node());
        if (state == null || state.evictedBy() != null || state.run() != entry.run() || state.beats() != entry.beats()
            || member.equals(entry.node()) || member.equals(state.silentBy())) {
            return false;
        }
        boolean second = state.silentBy() != null;
        nodes.put(entry.node(),
                  new NodeRun(state.run(), state.padding(), state.appliedThrough(), state.appliedThroughSeen(),
                              state.above(), state.closed(), second ? null : member, second ? member : null));
        return second;
    }

    /**
     * Drops each tombstone of {@code creator}'s entities whose removal the creator's current run has applied all its
     * batches past: a batch of it with a {@code seen} at or above the removal's height.
     */
    List<String> dropTombstones(Digest creator) {
        var ids = byCreator.get(creator);
        var state = nodes.get(creator);
        if (ids == null || state == null) {
            return List.of();
        }
        var dropped = ids.stream().filter(id -> state.appliedThroughSeen() >= tombstones.get(id).height()).toList();
        dropped.forEach(id -> {
            tombstones.remove(id);
            ids.remove(id);
        });
        if (ids.isEmpty()) {
            byCreator.remove(creator);
        }
        return dropped;
    }

    void restore(Digest node, NodeRun state) {
        nodes.put(node, state);
    }

    void restore(String entityId, Tombstone tombstone) {
        putTombstone(entityId, tombstone);
    }
}
