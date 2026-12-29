/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.ownership.proto.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * The ownership map and the placement map, and the five rules that apply a batch to them (RDR-025, "The ownership
 * map" and "The placement map").
 * <p>
 * The rules read the two maps, the batch and the height of its block, and nothing else: no clock, no Fireflies view,
 * no entity store. Two nodes that applied the same blocks in the same order have equal maps and equal
 * {@link #checkpoint() checkpoints}.
 * <p>
 * Not thread-safe, {@link #copy()} included: one thread applies, and a copy is taken between two blocks, on that thread
 * or under the lock that guards it. The {@link #height() height} travels with the maps and their copies, so that what is
 * filled from them cannot name a later block than they hold.
 */
public final class OwnershipMaps {

    private final OwnershipMap ownership;
    private final PlacementMap placement;
    private       long         height;
    private       long         applications;

    public OwnershipMaps() {
        this(new OwnershipMap(), new PlacementMap());
    }

    private OwnershipMaps(OwnershipMap ownership, PlacementMap placement) {
        this.ownership = ownership;
        this.placement = placement;
    }

    public OwnershipMap ownership() {
        return ownership;
    }

    public PlacementMap placement() {
        return placement;
    }

    /**
     * The height of the last block applied to these maps, 0 before the first. It is not part of what two maps are equal
     * in, nor of the checkpoint's bytes: {@link #restore} is told it.
     */
    public long height() {
        return height;
    }

    /**
     * How many times {@link #apply} has taken a batch on these maps, a batch that had no effect included; 0 for a new
     * or a restored object. It is compared with the reports an {@link Outbox} has had. Like the height it goes with a
     * copy and is no part of what two maps are equal in, nor of the checkpoint's bytes.
     */
    public long applications() {
        return applications;
    }

    /** An independent copy: a tick reads one and no other. */
    public OwnershipMaps copy() {
        var copy = new OwnershipMaps(ownership.copy(), placement.copy());
        copy.height = height;
        copy.applications = applications;
        return copy;
    }

    /**
     * Applies one batch of the block at {@code height}.
     *
     * @throws UnknownBatchFormatException nothing was changed
     */
    public ApplyResult apply(Batch batch, long height) {
        if (batch.format() != Batch.FORMAT) {
            throw new UnknownBatchFormatException(batch.format());
        }
        this.height = Math.max(this.height, height);
        applications++;
        var id = batch.id();

        // Rule 1: a repeat, a closed run, or a run that is not current has no effect. Batch 0 opens its run.
        if (ownership.isClosed(id.node(), id.run())) {
            return ApplyResult.ignored(ApplyResult.Status.CLOSED_RUN);
        }
        if (ownership.isApplied(id)) {
            return ApplyResult.ignored(ApplyResult.Status.ALREADY_APPLIED);
        }
        if (batch.opens()) {
            ownership.open(id.node(), id.run(), batch.padding(), batch.seen());
            // A region that a seed gave to a node before it had a run belongs to the first that it opens.
            placement.placedOn(id.node()).forEach(e -> {
                var hosting = placement.hosting(e.bubble()).orElseThrow();
                if (hosting.run().run().isEmpty()) {
                    placement.host(e.bubble(), new Hosting(SourceRun.of(id.run()), hosting.epoch(), hosting.awaited()));
                }
            });
        } else if (!ownership.isCurrent(id.node(), id.run())) {
            return ApplyResult.ignored(ApplyResult.Status.NOT_CURRENT_RUN);
        }

        var effects = new Effects();
        boolean seeded = applyPlacement(batch, effects);
        // Before the moves: an owner may move an entity in the batch that says it has it. An opening ends no wait.
        for (var arrival : batch.arrivals()) {
            applyArrival(batch, arrival, effects);
        }
        for (var release : batch.releases()) {
            applyRelease(batch, release, effects);
        }
        for (var move : batch.moves()) {
            applyMove(batch, move, effects);
        }
        for (var removal : batch.removals()) {
            applyRemoval(batch, removal, height, effects);
        }
        applyRegions(batch, effects);
        for (var silent : batch.silent()) {
            if (ownership.silent(silent, id.node())) {
                effects.evicted.add(new ApplyResult.Evicted(silent.node(), silent.run(), id.node()));
            }
        }
        // Rule 4: record the batch as applied. open() did that for batch 0.
        if (!batch.opens()) {
            ownership.record(id, batch.seen());
        }
        dropTombstones(batch, effects);
        ownership.forgetBackups(this::names);
        var conflicts = seeded || batch.opens() ? paddingConflicts() : List.<ApplyResult.PaddingConflict>of();
        return new ApplyResult(ApplyResult.Status.APPLIED, List.copyOf(effects.moved), List.copyOf(effects.removed),
                               List.copyOf(effects.settled),
                               List.copyOf(effects.skipped), List.copyOf(effects.duplicates),
                               List.copyOf(effects.placed), List.copyOf(effects.placementSkipped), conflicts,
                               List.copyOf(effects.dropped), List.copyOf(effects.regions),
                               List.copyOf(effects.regionsSkipped), List.copyOf(effects.evicted));
    }

    /** Bubbles placed on a node whose current run has the padding mark. No node runs such a bubble. */
    public List<ApplyResult.PaddingConflict> paddingConflicts() {
        return placement.entries()
                        .stream()
                        .filter(e -> ownership.isPadding(e.node()))
                        .map(e -> new ApplyResult.PaddingConflict(e.bubble(), e.node()))
                        .toList();
    }

    /** @return whether a seed was taken */
    private boolean applyPlacement(Batch batch, Effects effects) {
        if (batch.opens()) {
            if (placement.isSeeded() || batch.placement().isEmpty()) {
                return false;
            }
            batch.placement().forEach(e -> {
                placement.place(e, Hosting.seeded(currentRun(e.node())));
                effects.placed.add(e);
            });
            return true;
        }
        for (var entry : batch.placement()) {
            var change = entry.change();
            boolean stands = ownership.matches(change.lost(), change.sourceRun())
                             && placement.get(entry.bubble()).map(e -> e.node().equals(change.lost())).orElse(false)
                             && !ownership.isPadding(entry.node()) && ownership.node(entry.node()).isPresent();
            if (stands) {
                var current = placement.get(entry.bubble()).orElseThrow();
                var hosting = placement.hosting(entry.bubble()).orElseThrow();
                placement.place(new PlacementEntry(current.bubble(), current.cell(), entry.node()),
                                new Hosting(currentRun(entry.node()), hosting.epoch() + 1, null));
                effects.placed.add(entry);
            } else {
                effects.placementSkipped.add(entry);
            }
        }
        return false;
    }

    /** Rule 1: the owner has the state. That its run is current is checked for the batch. */
    private void applyArrival(Batch batch, Arrival arrival, Effects effects) {
        var entry = ownership.owned(arrival.entityId()).orElse(null);
        if (entry == null || entry.awaited() == null || entry.awaited().version() != arrival.version()) {
            effects.skipped.add(new ApplyResult.Skipped(arrival.entityId(), ApplyResult.SkipReason.NOT_AWAITED));
        } else if (!entry.owner().equals(batch.id().node())) {
            effects.skipped.add(new ApplyResult.Skipped(arrival.entityId(), ApplyResult.SkipReason.NOT_OWNER));
        } else {
            settle(arrival.entityId(), entry, false, effects);
        }
    }

    /** Rule 1: the node that owes the state will not send it, by its own word or an operator's. */
    private void applyRelease(Batch batch, Release release, Effects effects) {
        var entry = ownership.owned(release.entityId()).orElse(null);
        ApplyResult.SkipReason reason = null;
        if (entry == null || entry.awaited() == null || entry.awaited().version() != release.version()) {
            reason = ApplyResult.SkipReason.NOT_AWAITED;
        } else if (release.sourceRun() == null) {
            reason = entry.awaited().from().equals(batch.id().node()) ? null : ApplyResult.SkipReason.NOT_OWING;
        } else if (!ownership.matches(entry.awaited().from(), release.sourceRun())) {
            reason = ApplyResult.SkipReason.SOURCE_RUN_CHANGED;
        }
        if (reason != null) {
            effects.skipped.add(new ApplyResult.Skipped(release.entityId(), reason));
            return;
        }
        settle(release.entityId(), entry, true, effects);
    }

    private void settle(String entityId, OwnershipMap.Owned entry, boolean released, Effects effects) {
        ownership.put(entityId, entry.waitingFor(null));
        effects.settled.add(new ApplyResult.Settled(entityId, entry.owner(), entry.awaited(), released));
    }

    /**
     * Rule 2. What becomes of the wait is there for "at most one owner": the node that owes the state may still run the
     * entity, however long ago the log gave it away. So an owner that does not have the entity yet cannot move it, not
     * even to itself, and an operator's move hands the wait on to the new owner.
     */
    private void applyMove(Batch batch, Move move, Effects effects) {
        var entry = ownership.owned(move.entityId()).orElse(null);
        var creator = ownership.creator(move.entityId()).orElse(null);
        if (move.version() == 0 && creator != null && !creator.equals(move.source())) {
            effects.duplicates.add(new ApplyResult.Duplicate(move.entityId(), creator, move.source()));
        }
        ApplyResult.SkipReason reason = null;
        if (ownership.tombstone(move.entityId()).isPresent()) {
            reason = ApplyResult.SkipReason.REMOVED;
        } else if (move.version() != ownership.version(move.entityId())) {
            reason = ApplyResult.SkipReason.VERSION;
        } else if (entry != null && !entry.owner().equals(move.source())) {
            reason = ApplyResult.SkipReason.NOT_OWNER;
        } else if (move.sourceRun() == null && entry != null && entry.awaited() != null) {
            reason = ApplyResult.SkipReason.AWAITED;
        } else if (!placement.get(move.targetBubble()).map(e -> e.node().equals(move.target())).orElse(false)) {
            reason = ApplyResult.SkipReason.TARGET_NOT_HOSTING;
        } else if (ownership.isPadding(move.target())) {
            reason = ApplyResult.SkipReason.TARGET_PADDING;
        } else if (move.sourceRun() != null && !ownership.matches(move.source(), move.sourceRun())) {
            reason = ApplyResult.SkipReason.SOURCE_RUN_CHANGED;
        }
        if (reason != null) {
            effects.skipped.add(new ApplyResult.Skipped(move.entityId(), reason));
            return;
        }
        OwnershipMap.Wait wait;
        if (move.sourceRun() != null) {
            wait = entry == null ? null : entry.awaited();
        } else {
            wait = move.target().equals(move.source()) ? null
                                                       : new OwnershipMap.Wait(move.source(), batch.id().run(),
                                                                               move.version() + 1);
        }
        var now = new OwnershipMap.Owned(move.target(), move.targetBubble(), move.version() + 1,
                                         entry == null ? move.source() : entry.creator(), move.state(), wait);
        ownership.put(move.entityId(), now);
        effects.moved.add(new ApplyResult.Moved(move, now));
    }

    private SourceRun currentRun(Digest node) {
        return ownership.node(node).map(n -> SourceRun.of(n.run())).orElseGet(SourceRun::none);
    }

    /** Whether the maps still name the run: a backup of it can still be asked for. */
    public boolean names(Digest node, long run) {
        return !placement.hostedBy(node, run).isEmpty() || !placement.awaitedFrom(node, run).isEmpty()
               || !owedBy(node, run).isEmpty();
    }

    /** The entities whose state the run owes. */
    private List<String> owedBy(Digest node, long run) {
        return ownership.waiting().stream().filter(id -> {
            var wait = ownership.awaited(id).orElseThrow();
            return wait.run() == run && wait.from().equals(node);
        }).toList();
    }

    /** RDR-025, "Moving a region" and "When a machine dies"; the model is formal/ownership/RegionTakeover.tla. */
    private void applyRegions(Batch batch, Effects effects) {
        var items = batch.regions();
        if (items.confirmed() != null) {
            ownership.confirm(batch.id().node(), batch.id().run(), items.confirmed());
        }
        // An arrival first: a node may give a region away in the batch that says it has it.
        for (var arrival : items.arrivals()) {
            applyRegionArrival(batch, arrival, effects);
        }
        if (items.move() != null) {
            applyRegionMove(batch, items.move(), effects);
        }
        for (var takeover : items.takeovers()) {
            applyTakeover(batch, takeover, effects);
        }
    }

    /** Whether the sender's run, which is current, hosts the region at that epoch. */
    private boolean hosts(Batch batch, UUID region, long epoch) {
        var host = placement.get(region).map(PlacementEntry::node).orElse(null);
        return batch.id().node().equals(host) && placement.hosting(region)
                                                          .filter(h -> h.isOf(batch.id().run()) && h.epoch() == epoch)
                                                          .isPresent();
    }

    private void applyRegionArrival(Batch batch, RegionArrival arrival, Effects effects) {
        if (!hosts(batch, arrival.region(), arrival.epoch())) {
            effects.skip(arrival, ApplyResult.RegionSkipReason.NOT_HOST);
        } else if (placement.hosting(arrival.region()).orElseThrow().awaited() == null) {
            effects.skip(arrival, ApplyResult.RegionSkipReason.NOT_AWAITED);
        } else {
            settleRegion(arrival.region(), null, effects);
        }
    }

    private void settleRegion(UUID region, Hosting.Wait wait, Effects effects) {
        var was = placement.hosting(region).orElseThrow();
        var host = placement.get(region).orElseThrow().node();
        var now = was.waitingFor(wait);
        placement.host(region, now);
        effects.regions.add(new ApplyResult.RegionChange(region, host, was, host, now));
    }

    /** The region changes hands, and with it every entity that the map puts there. */
    private void give(UUID region, Digest host, Hosting.Wait wait, Effects effects) {
        var entry = placement.get(region).orElseThrow();
        var was = placement.hosting(region).orElseThrow();
        var now = new Hosting(currentRun(host), was.epoch() + 1, wait);
        placement.place(new PlacementEntry(region, entry.cell(), host), now);
        effects.regions.add(new ApplyResult.RegionChange(region, entry.node(), was, host, now));
    }

    /** The owner of an entity follows its region. */
    private void ownersFollow(Set<UUID> regions, Digest from) {
        var follow = new ArrayList<String>();
        ownership.entities().forEach((id, e) -> {
            if (regions.contains(e.bubble()) && e.owner().equals(from)) {
                follow.add(id);
            }
        });
        for (var id : follow) {
            var entry = ownership.owned(id).orElseThrow();
            ownership.put(id, entry.in(entry.bubble(), placement.get(entry.bubble()).orElseThrow().node()));
        }
    }

    private void applyRegionMove(Batch batch, RegionMove move, Effects effects) {
        var self = batch.id().node();
        ApplyResult.RegionSkipReason reason = null;
        for (var given : move.regions()) {
            if (!hosts(batch, given.region(), given.epoch())) {
                reason = ApplyResult.RegionSkipReason.NOT_HOST;
            } else if (reason == null && placement.hosting(given.region()).orElseThrow().awaited() != null) {
                reason = ApplyResult.RegionSkipReason.AWAITED;
            }
        }
        if (reason == null && !mayHost(move.target())) {
            reason = ApplyResult.RegionSkipReason.TARGET_NOT_OPEN;
        }
        if (reason == null && !move.corrections().stream().allMatch(c -> isOf(c, self))) {
            reason = ApplyResult.RegionSkipReason.CORRECTION;
        }
        if (reason != null) {
            effects.skip(move, reason);
            return;
        }
        move.corrections().forEach(c -> ownership.put(c.entityId(), ownership.owned(c.entityId())
                                                                             .orElseThrow()
                                                                             .in(c.region(), self)));
        var regions = new HashSet<UUID>();
        for (var given : move.regions()) {
            regions.add(given.region());
            give(given.region(), move.target(),
                 new Hosting.Wait(self, batch.id().run(), given.epoch(), height, false, null), effects);
        }
        ownersFollow(regions, self);
    }

    /** Whether the correction is about an entity as the map has it, and stays among the node's regions. */
    private boolean isOf(Correction correction, Digest node) {
        return ownership.owned(correction.entityId())
                        .filter(e -> e.version() == correction.version() && e.owner().equals(node))
                        .isPresent() && placement.get(correction.region()).filter(r -> r.node().equals(node)).isPresent();
    }

    private boolean mayHost(Digest node) {
        return ownership.node(node).filter(n -> ownership.isCurrent(node, n.run())).isPresent()
               && !ownership.isPadding(node);
    }

    private void applyTakeover(Batch batch, Takeover takeover, Effects effects) {
        var dead = takeover.node();
        long run = takeover.run();
        var self = batch.id().node();
        var lost = new HashSet<>(placement.hostedBy(dead, run));
        var owed = new HashSet<>(placement.awaitedFrom(dead, run));
        owed.removeIf(r -> placement.hosting(r).orElseThrow().awaited().held());
        var states = owedBy(dead, run);
        var named = new HashSet<UUID>();
        takeover.regions().forEach(r -> named.add(r.region()));
        ApplyResult.RegionSkipReason reason = null;
        if (!ownership.isClosed(dead, run)) {
            reason = ApplyResult.RegionSkipReason.RUN_OPEN;
        } else if (!named.equals(lost) || lost.isEmpty() && owed.isEmpty() && states.isEmpty()) {
            reason = ApplyResult.RegionSkipReason.OTHER_REGIONS;
        } else if (takeover.backup() != null && ownership.confirmed(dead, run)
                                                         .filter(c -> c.tick() > takeover.backup().tick())
                                                         .isPresent()) {
            reason = ApplyResult.RegionSkipReason.OLD_BACKUP;
        } else if (takeover.regions().stream().anyMatch(r -> !mayHost(r.target()) && !mayHost(self))) {
            reason = ApplyResult.RegionSkipReason.TARGET_NOT_OPEN;
        }
        if (reason != null) {
            effects.skip(takeover, reason);
            return;
        }
        // What the backup shows of the entities counts for those that the map still has as it was then.
        for (var correction : takeover.corrections()) {
            var entry = ownership.owned(correction.entityId()).orElse(null);
            if (entry == null || entry.version() != correction.version() || !entry.owner().equals(dead)
                || !lost.contains(entry.bubble())) {
                effects.skip(correction, ApplyResult.RegionSkipReason.CORRECTION);
                continue;
            }
            var region = lost.contains(correction.region()) ? correction.region() : entry.bubble();
            ownership.put(correction.entityId(), entry.in(region, dead));
            if (entry.awaited() != null) {
                settle(correction.entityId(), ownership.owned(correction.entityId()).orElseThrow(), false, effects);
            }
        }
        // The states that the run owed: from the backup, or else the snapshot that the map has.
        for (var id : states) {
            var entry = ownership.owned(id).orElseThrow();
            if (entry.awaited() == null) {
                continue;
            }
            var state = takeover.states()
                                .stream()
                                .filter(s -> s.entityId().equals(id) && s.version() == entry.awaited().version())
                                .map(Takeover.Owed::state)
                                .findFirst()
                                .orElse(entry.state());
            settle(id, new OwnershipMap.Owned(entry.owner(), entry.bubble(), entry.version(), entry.creator(), state,
                                              entry.awaited()), true, effects);
        }
        for (var region : takeover.regions()) {
            var was = placement.hosting(region.region()).orElseThrow();
            var wait = was.awaited();
            if (wait == null || region.arrived()) {
                wait = fromBackup(takeover, was.epoch(), height);
            } else if (owed.contains(region.region())) {
                wait = fromBackup(takeover, wait.epoch(), wait.height());
            }
            give(region.region(), mayHost(region.target()) ? region.target() : self, wait, effects);
        }
        for (var region : owed) {
            if (!lost.contains(region)) {
                var wait = placement.hosting(region).orElseThrow().awaited();
                settleRegion(region, fromBackup(takeover, wait.epoch(), wait.height()), effects);
            }
        }
        ownersFollow(lost, dead);
    }

    private static Hosting.Wait fromBackup(Takeover takeover, long epoch, long height) {
        var backup = takeover.backup();
        return new Hosting.Wait(takeover.node(), takeover.run(), epoch,
                                backup == null ? height : Math.min(height, backup.height()), true, backup);
    }

    /** Rule 3. */
    private void applyRemoval(Batch batch, Removal removal, long height, Effects effects) {
        var entry = ownership.owned(removal.entityId()).orElse(null);
        ApplyResult.SkipReason reason = null;
        if (entry == null) {
            reason = ownership.tombstone(removal.entityId()).isPresent() ? ApplyResult.SkipReason.REMOVED
                                                                         : ApplyResult.SkipReason.NOT_IN_MAP;
        } else if (entry.version() != removal.version()) {
            reason = ApplyResult.SkipReason.VERSION;
        } else if (!entry.owner().equals(batch.id().node())) {
            reason = ApplyResult.SkipReason.NOT_OWNER;
        }
        if (reason != null) {
            effects.skipped.add(new ApplyResult.Skipped(removal.entityId(), reason));
            return;
        }
        ownership.bury(removal.entityId(), new OwnershipMap.Tombstone(entry.version() + 1, entry.creator(), height));
        effects.removed.add(new ApplyResult.Removed(removal.entityId(), entry.owner()));
        effects.buried.add(entry.creator());
    }

    /**
     * Rule 5. A tombstone's condition can change only when its creator's run does, which is by the creator's own batch,
     * or when the tombstone is made.
     */
    private void dropTombstones(Batch batch, Effects effects) {
        var creators = new LinkedHashSet<>(effects.buried);
        creators.add(batch.id().node());
        creators.forEach(creator -> effects.dropped.addAll(ownership.dropTombstones(creator)));
    }

    private static final class Effects {
        final List<ApplyResult.Moved>     moved            = new ArrayList<>();
        final List<ApplyResult.Removed>   removed          = new ArrayList<>();
        final List<ApplyResult.Settled>   settled          = new ArrayList<>();
        final List<ApplyResult.Skipped>   skipped          = new ArrayList<>();
        final List<ApplyResult.Duplicate> duplicates       = new ArrayList<>();
        final List<PlacementEntry>        placed           = new ArrayList<>();
        final List<PlacementEntry>        placementSkipped = new ArrayList<>();
        final List<String>                dropped          = new ArrayList<>();
        final List<ApplyResult.RegionChange>  regions        = new ArrayList<>();
        final List<ApplyResult.RegionSkipped> regionsSkipped = new ArrayList<>();
        final List<ApplyResult.Evicted>   evicted          = new ArrayList<>();
        final List<Digest> buried = new ArrayList<>();

        void skip(Object what, ApplyResult.RegionSkipReason reason) {
            regionsSkipped.add(new ApplyResult.RegionSkipped(what, reason));
        }
    }

    /** The checkpoint of both maps: {@code format}, and every entry in sorted order. */
    public byte[] checkpoint() {
        var checkpoint = Checkpoint.newBuilder().setFormat(Batch.FORMAT);
        ownership.entities()
                 .forEach((id, e) -> {
                     var record = OwnedRecord.newBuilder()
                                             .setEntityId(id)
                                             .setOwner(OwnershipCodec.digest(e.owner()))
                                             .setBubble(OwnershipCodec.bubble(e.bubble()))
                                             .setVersion(e.version())
                                             .setCreator(OwnershipCodec.digest(e.creator()))
                                             .setState(OwnershipCodec.state(e.state()));
                     if (e.awaited() != null) {
                         record.setAwaited(WaitRecord.newBuilder()
                                                     .setFrom(OwnershipCodec.digest(e.awaited().from()))
                                                     .setRun(e.awaited().run())
                                                     .setVersion(e.awaited().version()));
                     }
                     checkpoint.addOwned(record);
                 });
        ownership.tombstones()
                 .forEach((id, t) -> checkpoint.addTombstones(TombstoneRecord.newBuilder()
                                                                             .setEntityId(id)
                                                                             .setVersion(t.version())
                                                                             .setCreator(OwnershipCodec.digest(
                                                                             t.creator()))
                                                                             .setHeight(t.height())));
        ownership.nodes().forEach((node, state) -> {
            var record = NodeRunRecord.newBuilder()
                                      .setNode(OwnershipCodec.digest(node))
                                      .setRun(state.run())
                                      .setPadding(state.padding())
                                      .setAppliedThrough(state.appliedThrough())
                                      .setAppliedThroughSeen(state.appliedThroughSeen());
            state.above()
                 .forEach((sequence, seen) -> record.addAbove(AppliedAbove.newBuilder()
                                                                          .setSequence(sequence)
                                                                          .setSeen(seen)));
            state.closed().forEach(record::addClosed);
            if (state.silentBy() != null) {
                record.setSilentBy(OwnershipCodec.digest(state.silentBy()));
            }
            if (state.evictedBy() != null) {
                record.setEvictedBy(OwnershipCodec.digest(state.evictedBy()));
            }
            ownership.confirmed()
                     .getOrDefault(node, java.util.Collections.emptyNavigableMap())
                     .forEach((run, backup) -> record.addConfirmed(ConfirmedBackup.newBuilder()
                                                                                  .setRun(run)
                                                                                  .setBackup(OwnershipCodec.backup(
                                                                                  backup))));
            checkpoint.addNodes(record);
        });
        placement.entries()
                 .forEach(e -> checkpoint.addPlacement(OwnershipCodec.placement(e)
                                                                     .toBuilder()
                                                                     .setHosting(OwnershipCodec.hosting(
                                                                     placement.hosting(e.bubble()).orElseThrow()))));
        return checkpoint.build().toByteArray();
    }

    /**
     * The maps a checkpoint holds.
     *
     * @param bytes  the checkpoint
     * @param height the height of the block that names it: the last one it covers
     * @throws UnknownBatchFormatException the checkpoint is of a format this build does not know
     * @throws IllegalArgumentException    the bytes are not a checkpoint that {@link #checkpoint()} could have written
     */
    public static OwnershipMaps restore(byte[] bytes, long height) {
        Checkpoint checkpoint;
        try {
            checkpoint = Checkpoint.parseFrom(bytes);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("not an ownership checkpoint", e);
        }
        if (checkpoint.getFormat() != Batch.FORMAT) {
            throw new UnknownBatchFormatException(checkpoint.getFormat());
        }
        require(height >= 0, "a negative height");
        var maps = new OwnershipMaps();
        maps.height = height;
        var entities = new HashSet<String>();
        for (var e : checkpoint.getOwnedList()) {
            require(e.hasOwner() && e.hasBubble() && e.hasCreator() && e.hasState(), "an entry with a part missing");
            var id = EntityIds.require(e.getEntityId());
            require(entities.add(id), "an entity twice");
            require(e.getVersion() >= 1, "an owned entity that never moved");
            OwnershipMap.Wait wait = null;
            if (e.hasAwaited()) {
                var awaited = e.getAwaited();
                require(awaited.hasFrom(), "a wait for no node");
                require(awaited.getVersion() >= 1 && awaited.getVersion() <= e.getVersion(),
                        "a wait for a move that was not applied");
                wait = new OwnershipMap.Wait(OwnershipCodec.digest(awaited.getFrom()), awaited.getRun(),
                                             awaited.getVersion());
            }
            maps.ownership.put(id, new OwnershipMap.Owned(OwnershipCodec.digest(e.getOwner()),
                                                          OwnershipCodec.bubble(e.getBubble()), e.getVersion(),
                                                          OwnershipCodec.digest(e.getCreator()),
                                                          OwnershipCodec.state(e.getState()), wait));
        }
        for (var t : checkpoint.getTombstonesList()) {
            require(t.hasCreator(), "a tombstone without a creator");
            var id = EntityIds.require(t.getEntityId());
            require(entities.add(id), "an entity twice, or both owned and removed");
            require(t.getVersion() >= 2, "a tombstone of an entity that never moved");
            require(t.getHeight() >= 1 && t.getHeight() <= height, "a removal after the checkpoint");
            maps.ownership.restore(id, new OwnershipMap.Tombstone(t.getVersion(),
                                                                  OwnershipCodec.digest(t.getCreator()),
                                                                  t.getHeight()));
        }
        for (var n : checkpoint.getNodesList()) {
            require(n.hasNode(), "a run of no node");
            var node = OwnershipCodec.digest(n.getNode());
            require(maps.ownership.node(node).isEmpty(), "a node twice");
            var above = new TreeMap<Long, Long>();
            for (var a : n.getAboveList()) {
                require(a.getSequence() > n.getAppliedThrough() + 1, "an applied batch above no gap");
                require(above.put(a.getSequence(), a.getSeen()) == null, "a sequence twice");
            }
            var closed = new TreeSet<>(n.getClosedList());
            require(closed.size() == n.getClosedCount() && !closed.contains(n.getRun()), "a run closed and current");
            require(!(n.hasSilentBy() && n.hasEvictedBy()), "a node both called silent and evicted");
            var silentBy = n.hasSilentBy() ? OwnershipCodec.digest(n.getSilentBy()) : null;
            var evictedBy = n.hasEvictedBy() ? OwnershipCodec.digest(n.getEvictedBy()) : null;
            require(!node.equals(silentBy) && !node.equals(evictedBy), "a node that called itself silent");
            maps.ownership.restore(node, new OwnershipMap.NodeRun(n.getRun(), n.getPadding(), n.getAppliedThrough(),
                                                                  n.getAppliedThroughSeen(), above, closed, silentBy,
                                                                  evictedBy));
            for (var c : n.getConfirmedList()) {
                require(c.hasBackup() && maps.ownership.confirmed(node, c.getRun()).isEmpty(), "a run's backup twice");
                maps.ownership.confirm(node, c.getRun(), OwnershipCodec.backup(c.getBackup()));
            }
        }
        for (var record : checkpoint.getPlacementList()) {
            require(record.hasBubble() && record.hasCell() && record.hasNode() && record.hasHosting() && !record.hasChange(),
                    "not an entry of a placement map");
            var entry = OwnershipCodec.placement(record);
            require(maps.placement.get(entry.bubble()).isEmpty(), "a bubble twice");
            maps.placement.place(entry, OwnershipCodec.hosting(record.getHosting()));
        }
        return maps;
    }

    private static void require(boolean holds, String otherwise) {
        if (!holds) {
            throw new IllegalArgumentException("not an ownership checkpoint: " + otherwise);
        }
    }

    /** Maps are equal when their checkpoints are, byte for byte. */
    @Override
    public boolean equals(Object other) {
        return this == other || other instanceof OwnershipMaps maps && Arrays.equals(checkpoint(), maps.checkpoint());
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(checkpoint());
    }
}
