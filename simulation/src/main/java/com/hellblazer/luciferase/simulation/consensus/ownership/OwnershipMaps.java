/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.ownership.proto.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The ownership map and the placement map, and the five rules that apply a batch to them (RDR-025, "The ownership
 * map" and "The placement map").
 * <p>
 * The rules read the two maps, the batch and the height of its block, and nothing else: no clock, no Fireflies view,
 * no entity store. Two nodes that applied the same blocks in the same order have equal maps and equal
 * {@link #checkpoint() checkpoints}.
 * <p>
 * The maps of a world whose entities go through the log and those of a direct world ({@link WorldKind}) are not the same:
 * each is made for one kind, applies batches of that kind's format only and writes checkpoints of it. A direct world's
 * maps hold no entity. They hold who has each region, under which epoch, which backup of each run is confirmed and who
 * keeps it, what each region can be started from ({@link #base}), which regions are stopped
 * ({@link PlacementMap#stopped}), the world's name ({@link #world}) and whether it stands. They have no saves: what asks
 * for one is refused ({@link ApplyResult.RegionSkipReason#NO_SAVE}). Only a direct world's log stops a region and has it
 * started again ({@link RegionStop}, {@link RegionRestart}), and gives away the regions of a node that never opened a run
 * ({@link UnopenedTakeover}).
 * <p>
 * Not thread-safe, {@link #copy()} included: one thread applies, and a copy is taken between two blocks, on that thread
 * or under the lock that guards it. The {@link #height() height} travels with the maps and their copies, so that what is
 * filled from them cannot name a later block than they hold.
 */
public final class OwnershipMaps {

    private final WorldKind    kind;
    private final OwnershipMap ownership;
    private final PlacementMap placement;
    private       long         height;
    private       long         applications;
    private       boolean      standing;
    /** The save that the world began from, or null. */
    private       Digest       loaded;
    /** The regions that are to be filled from it, each with the height at which it was seeded. */
    private final TreeMap<UUID, Long> loading = new TreeMap<>();
    /** Of a direct world: the name its seed gave it, or null before that. */
    private       UUID         world;

    /** Of a world whose entities go through the log. */
    public OwnershipMaps() {
        this(WorldKind.LOGGED);
    }

    public OwnershipMaps(WorldKind kind) {
        this(kind, new OwnershipMap(), new PlacementMap());
    }

    private OwnershipMaps(WorldKind kind, OwnershipMap ownership, PlacementMap placement) {
        this.kind = Objects.requireNonNull(kind, "kind");
        this.ownership = ownership;
        this.placement = placement;
    }

    public WorldKind kind() {
        return kind;
    }

    /**
     * The name of a direct world: the random UUID that its seeding batch carried. It is kept so that a message of another
     * load can be told apart; no message carries it yet, and the messages of a direct world will from the increment of
     * the node code that sends them. Empty before the seed, and in a world whose entities go through the log.
     */
    public Optional<UUID> world() {
        return Optional.ofNullable(world);
    }

    /**
     * What a region of a direct world can be started from: while it waits, the backup of the wait, while it is stopped,
     * the backup that it was stopped on, and else the confirmed backup of its host's run. Never the present host's while
     * a wait stands, since that need not have the region. Empty if there is none: for a region that waits for its first
     * backup, until its arrival is applied, for one that is not in the map, and in a world whose entities go through
     * the log.
     */
    public Optional<Base> base(UUID region) {
        var hosting = placement.hosting(region).orElse(null);
        if (kind != WorldKind.DIRECT || hosting == null) {
            return Optional.empty();
        }
        var wait = hosting.isStopped() ? hosting.stopped() : hosting.awaited();
        if (wait == null) {
            return ofTheHost(region, hosting);
        }
        return wait.isNoBackupYet() ? Optional.empty()
                                    : Optional.of(new Base(nameOf(wait), wait.epoch(), wait.keepers()));
    }

    /** The backup that a wait for a kept backup waits for. */
    private static BaseName nameOf(Hosting.Wait wait) {
        return new BaseName(wait.from(), wait.run(), wait.backup());
    }

    /** The confirmed backup of the run that hosts the region, which waits for nothing. */
    private Optional<Base> ofTheHost(UUID region, Hosting hosting) {
        if (hosting.run().run().isEmpty()) {
            return Optional.empty();
        }
        var host = placement.get(region).orElseThrow().node();
        long run = hosting.run().run().getAsLong();
        return ownership.confirmation(host, run)
                        .map(c -> new Base(new BaseName(host, run, c.name()), hosting.epoch(), c.keepers()));
    }

    /**
     * The name of each region's {@link #base}, those without one left out: what a backup of a direct world records
     * ({@link Backup#bases}).
     */
    public Map<UUID, BaseName> bases() {
        var bases = new TreeMap<UUID, BaseName>();
        placement.entries()
                 .forEach(e -> base(e.bubble()).ifPresent(b -> bases.put(e.bubble(), b.backup())));
        return Collections.unmodifiableMap(bases);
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

    /** Whether a {@link Batch.Mark#STOP} is in force: no node runs an entity. */
    public boolean isStanding() {
        return standing;
    }

    /** The save that the world began from ({@link SavedWorld#id}); empty if it began without entities. */
    public Optional<Digest> loaded() {
        return Optional.ofNullable(loaded);
    }

    /**
     * The regions whose entities are to come from the save. Whoever hosts one fills it, a node that has started again or
     * taken over included: as long as there is one no entity runs and nothing changes hands but by a takeover, so what
     * the save has of it still holds. A region leaves the set when the log has a backup of it that its keepers have
     * confirmed.
     */
    public Set<UUID> loading() {
        return Collections.unmodifiableSet(loading.keySet());
    }

    public boolean isLoading() {
        return !loading.isEmpty();
    }

    /** An independent copy: a tick reads one and no other. */
    public OwnershipMaps copy() {
        var copy = new OwnershipMaps(kind, ownership.copy(), placement.copy());
        copy.height = height;
        copy.applications = applications;
        copy.standing = standing;
        copy.loaded = loaded;
        copy.loading.putAll(loading);
        copy.world = world;
        return copy;
    }

    /**
     * Applies one batch of the block at {@code height}.
     *
     * @throws UnknownBatchFormatException nothing was changed
     */
    public ApplyResult apply(Batch batch, long height) {
        if (batch.format() != kind.format()) {
            throw new UnknownBatchFormatException(batch.format(), kind.format());
        }
        batch.requireOfItsFormat();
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
        if (kind == WorldKind.DIRECT && batch.loads() != null) {
            // It has no saves. To seed it empty where a save was asked for would lose the save's entities unsaid.
            return ApplyResult.refused(batch.loads(), ApplyResult.RegionSkipReason.NO_SAVE);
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
        effects.dropped.addAll(ownership.dropTombstones(forgettable()));
        ownership.forgetBackups(this::names);
        boolean save = applyMark(batch.mark(), effects);
        var conflicts = seeded || batch.opens() ? paddingConflicts() : List.<ApplyResult.PaddingConflict>of();
        return new ApplyResult(ApplyResult.Status.APPLIED, List.copyOf(effects.moved), List.copyOf(effects.removed),
                               List.copyOf(effects.settled),
                               List.copyOf(effects.skipped), List.copyOf(effects.duplicates),
                               List.copyOf(effects.placed), conflicts,
                               List.copyOf(effects.dropped), List.copyOf(effects.regions),
                               List.copyOf(effects.regionsSkipped), List.copyOf(effects.evicted), save);
    }

    /**
     * A stop makes the world stand and go on lets it run again, in a world of either kind. A direct world has no saves,
     * so of a mark that asks for one that part is refused and nothing else.
     *
     * @return whether the world is to be saved. Before it is loaded there is nothing whole to save, and nothing runs.
     */
    private boolean applyMark(Batch.Mark mark, Effects effects) {
        if (isLoading()) {
            return false;
        }
        switch (mark) {
            case STOP -> standing = true;
            case GO_ON -> standing = false;
            case NONE, SAVE -> {
            }
        }
        if (mark.saves() && kind == WorldKind.DIRECT) {
            effects.skip(mark, ApplyResult.RegionSkipReason.NO_SAVE);
            return false;
        }
        return mark.saves();
    }

    /** Bubbles placed on a node whose current run has the padding mark. No node runs such a bubble. */
    public List<ApplyResult.PaddingConflict> paddingConflicts() {
        return placement.entries()
                        .stream()
                        .filter(e -> ownership.isPadding(e.node())
                                     && !placement.hosting(e.bubble()).orElseThrow().isStopped())
                        .map(e -> new ApplyResult.PaddingConflict(e.bubble(), e.node()))
                        .toList();
    }

    /** @return whether a seed was taken */
    private boolean applyPlacement(Batch batch, Effects effects) {
        if (batch.opens()) {
            if (placement.isSeeded() || batch.placement().isEmpty()) {
                return false;
            }
            if (kind == WorldKind.DIRECT) {
                world = batch.world();
            }
            batch.placement().forEach(e -> {
                var seeded = Hosting.seeded(currentRun(e.node()));
                placement.place(e, kind == WorldKind.DIRECT ? seeded.waitingFor(Hosting.Wait.noBackupYet()) : seeded);
                effects.placed.add(e);
                if (batch.loads() != null) {
                    loading.put(e.bubble(), height);
                }
            });
            loaded = batch.loads();
            return true;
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
        } else if (!hosts(batch, entry.bubble())) {
            effects.skipped.add(new ApplyResult.Skipped(arrival.entityId(), ApplyResult.SkipReason.NOT_HOST));
        } else {
            settle(arrival.entityId(), entry, false, effects);
        }
    }

    /** Rule 1: the node that owes the state will not send it. */
    private void applyRelease(Batch batch, Release release, Effects effects) {
        var entry = ownership.owned(release.entityId()).orElse(null);
        ApplyResult.SkipReason reason = null;
        if (entry == null || entry.awaited() == null || entry.awaited().version() != release.version()) {
            reason = ApplyResult.SkipReason.NOT_AWAITED;
        } else if (!(entry.awaited().from().equals(batch.id().node()) && entry.awaited().run() == batch.id().run())) {
            reason = ApplyResult.SkipReason.NOT_OWING;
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
     * Rule 2. The fence is the region that the entity leaves: the sender's run has to host it at the epoch named, so an
     * old host cannot give away what it no longer has. What becomes of the wait is there for "at most one owner": the
     * node that owes the state may still run the entity, however long ago the log gave it away. So an owner that does
     * not have the entity yet cannot move it, not even to itself.
     */
    private void applyMove(Batch batch, Move move, Effects effects) {
        var self = batch.id().node();
        long run = batch.id().run();
        var entry = ownership.owned(move.entityId()).orElse(null);
        var creator = ownership.creator(move.entityId()).orElse(null);
        if (move.version() == 0 && creator != null && !creator.equals(self)) {
            effects.duplicates.add(new ApplyResult.Duplicate(move.entityId(), creator, self));
        }
        var target = placement.get(move.targetBubble()).orElse(null);
        ApplyResult.SkipReason reason = null;
        if (ownership.tombstone(move.entityId()).isPresent()) {
            reason = ApplyResult.SkipReason.REMOVED;
        } else if (move.version() != ownership.version(move.entityId())) {
            reason = ApplyResult.SkipReason.VERSION;
        } else if (entry != null && !entry.owner().equals(self)) {
            reason = ApplyResult.SkipReason.NOT_OWNER;
        } else if (entry != null && entry.awaited() != null) {
            reason = ApplyResult.SkipReason.AWAITED;
        } else if (!hosts(batch, move.region(), move.epoch())
                   || entry != null && !entry.bubble().equals(move.region())) {
            reason = ApplyResult.SkipReason.NOT_HOST;
        } else if (target == null) {
            reason = ApplyResult.SkipReason.NO_SUCH_REGION;
        } else if (ownership.isPadding(target.node())) {
            reason = ApplyResult.SkipReason.TARGET_PADDING;
        }
        if (reason != null) {
            effects.skipped.add(new ApplyResult.Skipped(move.entityId(), reason));
            return;
        }
        boolean stays = hosts(batch, move.targetBubble());
        var now = new OwnershipMap.Owned(target.node(), move.targetBubble(), move.version() + 1,
                                         entry == null ? self : entry.creator(), move.state(),
                                         stays ? null : new OwnershipMap.Wait(self, run, move.version() + 1));
        ownership.put(move.entityId(), now);
        effects.moved.add(new ApplyResult.Moved(move, self, now));
    }

    private SourceRun currentRun(Digest node) {
        return ownership.node(node).map(n -> SourceRun.of(n.run())).orElseGet(SourceRun::none);
    }

    /** Whether the maps still name the run: a backup of it can still be asked for. */
    public boolean names(Digest node, long run) {
        return !placement.hostedBy(node, run).isEmpty() || !placement.awaitedFrom(node, run).isEmpty()
               || !placement.stoppedFrom(node, run).isEmpty() || !owedBy(node, run).isEmpty();
    }

    /** The entities whose state the run owes. */
    List<String> owedBy(Digest node, long run) {
        return ownership.waiting().stream().filter(id -> {
            var wait = ownership.awaited(id).orElseThrow();
            return wait.run() == run && wait.from().equals(node);
        }).toList();
    }

    /** RDR-025, "Moving a region" and "When a machine dies"; the model is formal/ownership/RegionTakeover.tla. */
    private void applyRegions(Batch batch, Effects effects) {
        var items = batch.regions();
        if (items.confirmed() != null && kind == WorldKind.DIRECT) {
            applyConfirmation(batch, new Confirmation(items.confirmed(), items.keepers()), effects);
        } else if (items.confirmed() != null) {
            ownership.confirm(batch.id().node(), batch.id().run(),
                              new Confirmation(items.confirmed(), Keepers.NONE));
            // A backup from before the region was seeded does not have it. One that came by a takeover is awaited.
            loading.entrySet().removeIf(e -> {
                var hosting = placement.hosting(e.getKey()).orElseThrow();
                return hosting.awaited() == null && e.getValue() <= items.confirmed().height()
                       && hosts(batch, e.getKey(), hosting.epoch());
            });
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
        for (var stop : items.stops()) {
            applyStop(batch, stop, effects);
        }
        for (var restart : items.restarts()) {
            applyRestart(restart, effects);
        }
        for (var item : items.unopened()) {
            applyUnopened(batch, item, effects);
        }
    }

    /**
     * A confirmation of a direct world. One that is no newer than what the maps hold of the run changes nothing and is
     * not looked at: a node says its newest confirmed backup in every batch, and by then a keeper may have started again.
     * A new one counts only with the keepers that the maps ask for, each in the run that is open now. A backup that a
     * keeper had in an earlier run is gone, and the log knows of that run's end from the keeper's opening.
     */
    private void applyConfirmation(Batch batch, Confirmation confirmation, Effects effects) {
        var self = batch.id().node();
        long run = batch.id().run();
        var was = ownership.confirmed(self, run);
        if (was.isPresent() && was.get().tick() >= confirmation.name().tick()) {
            return;
        }
        var reason = refusalOfKeepers(self, confirmation.keepers());
        if (reason.isPresent()) {
            effects.skip(confirmation, reason.get());
            return;
        }
        ownership.confirm(self, run, confirmation);
    }

    /**
     * Why these maps would not take a confirmation of a backup of {@code node} that names these keepers; empty if they
     * would. A node asks before it says one ({@link SubmitRule}).
     */
    Optional<ApplyResult.RegionSkipReason> refusalOfKeepers(Digest node, Keepers named) {
        var keepers = named.runs();
        if (keepers.containsKey(node) || keepers.keySet().stream().anyMatch(ownership::isPadding)) {
            return Optional.of(ApplyResult.RegionSkipReason.KEEPERS);
        }
        if (!keepers.entrySet().stream().allMatch(k -> ownership.isCurrent(k.getKey(), k.getValue()))) {
            return Optional.of(ApplyResult.RegionSkipReason.KEEPER_RUN);
        }
        if (keepers.isEmpty() || keepers.size() != keepersWanted(node)) {
            return Optional.of(ApplyResult.RegionSkipReason.KEEPERS);
        }
        return Optional.empty();
    }

    /**
     * How many keepers a backup of {@code node} has to name: {@link Backups#KEEPERS}, or all the other nodes that have
     * an open run and are no padding members, if those are fewer. A node counts until the log has ended its run. What
     * is counted is open runs: a node that the seed places and that has not opened a run is not counted, else a world
     * of three, one of whose nodes never starts, would confirm no backup, since a node without a run cannot be put out.
     */
    long keepersWanted(Digest node) {
        return Math.min(Backups.KEEPERS, ownership.nodes()
                                                  .entrySet()
                                                  .stream()
                                                  .filter(n -> !n.getKey().equals(node) && !n.getValue().padding()
                                                               && ownership.isCurrent(n.getKey(), n.getValue().run()))
                                                  .count());
    }

    /** Whether the sender's run, which is current, hosts the region at that epoch. */
    private boolean hosts(Batch batch, UUID region, long epoch) {
        var host = placement.get(region).map(PlacementEntry::node).orElse(null);
        return batch.id().node().equals(host) && placement.hosting(region)
                                                          .filter(h -> h.isOf(batch.id().run()) && h.epoch() == epoch)
                                                          .isPresent();
    }

    /** Whether the sender's run hosts the region. */
    private boolean hosts(Batch batch, UUID region) {
        return placement.hosting(region).filter(h -> hosts(batch, region, h.epoch())).isPresent();
    }

    private void applyRegionArrival(Batch batch, RegionArrival arrival, Effects effects) {
        if (!hosts(batch, arrival.region(), arrival.epoch())) {
            effects.skip(arrival, ApplyResult.RegionSkipReason.NOT_HOST);
        } else if (placement.hosting(arrival.region()).orElseThrow().awaited() == null) {
            effects.skip(arrival, ApplyResult.RegionSkipReason.NOT_AWAITED);
        } else if (kind == WorldKind.DIRECT && !confirmedAsOf(batch, arrival.tick())) {
            effects.skip(arrival, ApplyResult.RegionSkipReason.NOT_CONFIRMED);
        } else {
            settleRegion(arrival.region(), null, effects);
            loading.remove(arrival.region()); // it is said once a backup has the region
        }
    }

    /**
     * Whether the sender's run has a confirmed backup at {@code tick} or later. Batches of one run can be applied out of
     * order, so what the batch of an arrival says beside it does not tell.
     */
    private boolean confirmedAsOf(Batch batch, long tick) {
        return ownership.confirmed(batch.id().node(), batch.id().run()).filter(c -> c.tick() >= tick).isPresent();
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
        if (reason == null && isLoading()) {
            reason = ApplyResult.RegionSkipReason.LOADING;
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
        } else if (refusalOfBackup(takeover) != null) {
            reason = refusalOfBackup(takeover);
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
        var without = kind == WorldKind.DIRECT ? withoutBase() : Set.<UUID>of();
        for (var region : takeover.regions()) {
            var was = placement.hosting(region.region()).orElseThrow();
            var wait = was.awaited();
            if (kind == WorldKind.DIRECT) {
                wait = directWait(region.region(), was, without);
            } else if (wait == null || region.arrived()) {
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

    /**
     * Why a takeover may not name the backup that it names, or null. A takeover of a direct world names what the log has
     * confirmed for the run, and no other, not a later one either: only of a confirmed backup does the log know who keeps
     * it. In a world whose entities go through the log any backup will do that is not older than the confirmed one.
     */
    private ApplyResult.RegionSkipReason refusalOfBackup(Takeover takeover) {
        var confirmed = ownership.confirmed(takeover.node(), takeover.run()).orElse(null);
        var named = takeover.backup();
        if (kind != WorldKind.DIRECT) {
            return named != null && confirmed != null && confirmed.tick() > named.tick()
                   ? ApplyResult.RegionSkipReason.OLD_BACKUP : null;
        }
        if (Objects.equals(named, confirmed)) {
            return null;
        }
        return confirmed != null && (named == null || named.tick() < confirmed.tick())
               ? ApplyResult.RegionSkipReason.OLD_BACKUP : ApplyResult.RegionSkipReason.NOT_CONFIRMED;
    }

    /**
     * What the new host of a region of a direct world waits for. A region that waits goes on waiting for the same: what
     * its host confirmed need not hold it. One that has arrived waits for the confirmed backup of its host's run, which
     * the arrival rested on. One that never had a base waits for none and begins empty: nothing may have run there.
     */
    private Hosting.Wait directWait(UUID region, Hosting was, Set<UUID> without) {
        var wait = was.awaited();
        if (wait == null) {
            var base = ofTheHost(region, was).orElseThrow();
            var from = base.backup();
            return new Hosting.Wait(from.node(), from.run(), base.epoch(), Math.min(height, from.name().height()), true,
                                    from.name(), base.keepers(), without);
        }
        return wait.isNoBackupYet() ? wait : wait.owedNoReportBy(without);
    }

    /**
     * The regions that have no backup to be started from, as the maps are now. A region that waits for its first backup
     * has none until its arrival is applied: one whose host has confirmed a backup and has not arrived is among them,
     * and it owes no report. Such a region must not run, bear or accept before that arrival
     * ({@link Hosting.Wait#noBackupYet}).
     */
    private Set<UUID> withoutBase() {
        return placement.entries()
                        .stream()
                        .map(PlacementEntry::bubble)
                        .filter(region -> base(region).isEmpty())
                        .collect(Collectors.toSet());
    }

    /**
     * RDR-027, "Missing confirmed copy". The region's host in its open run, which still waits for that backup, asks; every
     * run in which a keeper confirmed the backup is over, and every other node with an open run has said in that run that
     * it has no copy. What is left of the region is its epoch and the backup.
     */
    private void applyStop(Batch batch, RegionStop stop, Effects effects) {
        var self = batch.id().node();
        if (!hosts(batch, stop.region(), stop.epoch())) {
            effects.skip(stop, ApplyResult.RegionSkipReason.NOT_HOST);
            return;
        }
        var was = placement.hosting(stop.region()).orElseThrow();
        var wait = was.awaited();
        ApplyResult.RegionSkipReason reason = null;
        if (wait == null || wait.isNoBackupYet()) {
            reason = ApplyResult.RegionSkipReason.NOT_AWAITED;
        } else if (!nameOf(wait).equals(stop.base())) {
            reason = ApplyResult.RegionSkipReason.OTHER_BASE;
        } else if (wait.keepers()
                       .runs()
                       .entrySet()
                       .stream()
                       .anyMatch(k -> ownership.isCurrent(k.getKey(), k.getValue()))) {
            reason = ApplyResult.RegionSkipReason.KEEPER_OPEN;
        } else if (!ownership.nodes()
                             .entrySet()
                             .stream()
                             .filter(n -> !n.getKey().equals(self)
                                          && ownership.isCurrent(n.getKey(), n.getValue().run()))
                             .allMatch(n -> Long.valueOf(n.getValue().run()).equals(stop.answered().get(n.getKey())))) {
            reason = ApplyResult.RegionSkipReason.UNANSWERED;
        }
        if (reason != null) {
            effects.skip(stop, reason);
            return;
        }
        var now = was.stop();
        placement.host(stop.region(), now);
        effects.regions.add(new ApplyResult.RegionChange(stop.region(), self, was, self, now));
    }

    /**
     * RDR-027, "Operator-controlled restart": the stopped region, named with its epoch and the backup that it was stopped
     * on, goes to the target at the next epoch and waits for that backup, as after a takeover.
     */
    private void applyRestart(RegionRestart restart, Effects effects) {
        var was = placement.hosting(restart.region()).orElse(null);
        ApplyResult.RegionSkipReason reason = null;
        if (was == null || !was.isStopped() || was.epoch() != restart.epoch()) {
            reason = ApplyResult.RegionSkipReason.NOT_STOPPED;
        } else if (!nameOf(was.stopped()).equals(restart.base())) {
            reason = ApplyResult.RegionSkipReason.OTHER_BASE;
        } else if (!mayHost(restart.target())) {
            reason = ApplyResult.RegionSkipReason.TARGET_NOT_OPEN;
        }
        if (reason != null) {
            effects.skip(restart, reason);
            return;
        }
        give(restart.region(), restart.target(), was.stopped().owedNoReportBy(withoutBase()), effects);
    }

    /**
     * RDR-027, "Takeover before a node opens its first run". The region is still placed on the absent node at the epoch
     * that the item names and has no run: that node has opened none since the seed, because an opening gives its run to
     * every region that is placed on the node. So nothing has run there and there is no base. A stopped region has no run
     * either, but it has the backup that it was stopped on. The target, or else the sender, gets the region at the next
     * epoch and waits for its first backup. The log cannot tell whether an operator asked: the node that submits sees to
     * that.
     * <p>
     * No load can be under way: a seed of a direct world that names a save is refused.
     */
    private void applyUnopened(Batch batch, UnopenedTakeover item, Effects effects) {
        var self = batch.id().node();
        var was = placement.hosting(item.region()).orElse(null);
        ApplyResult.RegionSkipReason reason = null;
        if (was == null || !placement.get(item.region()).orElseThrow().node().equals(item.absent())
            || was.epoch() != item.epoch()) {
            reason = ApplyResult.RegionSkipReason.NOT_HOST;
        } else if (was.isStopped() || was.run().run().isPresent()) {
            reason = ApplyResult.RegionSkipReason.NOT_UNOPENED;
        } else if (!mayHost(item.target()) && !mayHost(self)) {
            reason = ApplyResult.RegionSkipReason.TARGET_NOT_OPEN;
        }
        if (reason != null) {
            effects.skip(item, reason);
            return;
        }
        give(item.region(), mayHost(item.target()) ? item.target() : self, Hosting.Wait.noBackupYet(), effects);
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
        } else if (!entry.bubble().equals(removal.region()) || !hosts(batch, removal.region(), removal.epoch())) {
            reason = ApplyResult.SkipReason.NOT_HOST;
        }
        if (reason != null) {
            effects.skipped.add(new ApplyResult.Skipped(removal.entityId(), reason));
            return;
        }
        ownership.bury(removal.entityId(), new OwnershipMap.Tombstone(entry.version() + 1, entry.creator(), height));
        effects.removed.add(new ApplyResult.Removed(removal.entityId(), entry.owner()));
    }

    /**
     * Rule 5: up to which height removals can be forgotten. An entity that never moved is in no map, so what tells it from
     * one that was removed, once the tombstone is gone, is that nobody can start again from a state older than the
     * removal: every run that has a region has a backup from after it, and so has the state that a region waits for. That
     * state comes from its source, or from the source's backup if the source dies first, so the source's backup counts too.
     */
    long forgettable() {
        if (ownership.tombstones().isEmpty()) {
            return 0;
        }
        long through = Long.MAX_VALUE;
        for (var entry : placement.entries()) {
            var hosting = placement.hosting(entry.bubble()).orElseThrow();
            var run = hosting.run().run();
            through = Math.min(through, run.isEmpty() ? 0 : ownership.safeThrough(entry.node(), run.getAsLong()));
            var wait = hosting.awaited();
            if (wait != null) {
                through = Math.min(through, wait.height());
                if (wait.backup() == null) {
                    through = Math.min(through, ownership.safeThrough(wait.from(), wait.run()));
                }
            }
        }
        return through;
    }

    private static final class Effects {
        final List<ApplyResult.Moved>     moved            = new ArrayList<>();
        final List<ApplyResult.Removed>   removed          = new ArrayList<>();
        final List<ApplyResult.Settled>   settled          = new ArrayList<>();
        final List<ApplyResult.Skipped>   skipped          = new ArrayList<>();
        final List<ApplyResult.Duplicate> duplicates       = new ArrayList<>();
        final List<PlacementEntry>        placed           = new ArrayList<>();
        final List<String>                dropped          = new ArrayList<>();
        final List<ApplyResult.RegionChange>  regions        = new ArrayList<>();
        final List<ApplyResult.RegionSkipped> regionsSkipped = new ArrayList<>();
        final List<ApplyResult.Evicted>   evicted          = new ArrayList<>();

        void skip(Object what, ApplyResult.RegionSkipReason reason) {
            regionsSkipped.add(new ApplyResult.RegionSkipped(what, reason));
        }
    }

    /** The checkpoint of both maps: {@code format}, and every entry in sorted order. */
    public byte[] checkpoint() {
        var checkpoint = Checkpoint.newBuilder().setFormat(kind.format());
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
                     .forEach((run, c) -> record.addConfirmed(ConfirmedBackup.newBuilder()
                                                                             .setRun(run)
                                                                             .setBackup(OwnershipCodec.backup(c.name()))
                                                                             .addAllKeepers(OwnershipCodec.keepers(
                                                                             c.keepers()))));
            checkpoint.addNodes(record);
        });
        placement.entries()
                 .forEach(e -> checkpoint.addPlacement(OwnershipCodec.placement(e)
                                                                     .toBuilder()
                                                                     .setHosting(OwnershipCodec.hosting(
                                                                     placement.hosting(e.bubble()).orElseThrow()))));
        checkpoint.setStanding(standing);
        if (loaded != null) {
            checkpoint.setLoaded(OwnershipCodec.digest(loaded));
        }
        loading.forEach((region, height) -> checkpoint.addLoading(
        LoadingRecord.newBuilder().setRegion(OwnershipCodec.bubble(region)).setHeight(height)));
        if (world != null) {
            checkpoint.setWorld(OwnershipCodec.world(world));
        }
        return checkpoint.build().toByteArray();
    }

    /**
     * The maps a checkpoint of a world whose entities go through the log holds: {@link #restore(byte[], long,
     * WorldKind)} for that kind.
     */
    public static OwnershipMaps restore(byte[] bytes, long height) {
        return restore(bytes, height, WorldKind.LOGGED);
    }

    /**
     * The maps a checkpoint holds.
     *
     * @param bytes  the checkpoint
     * @param height the height of the block that names it: the last one it covers
     * @param kind   that of the world
     * @throws UnknownBatchFormatException the checkpoint is of another format than the world's
     * @throws IllegalArgumentException    the bytes are not a checkpoint, or they hold something that the checks here
     *                                     find no maps could have written. That the maps could have written what passes
     *                                     is not proven by them.
     */
    public static OwnershipMaps restore(byte[] bytes, long height, WorldKind kind) {
        Checkpoint checkpoint;
        try {
            checkpoint = Checkpoint.parseFrom(bytes);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("not an ownership checkpoint", e);
        }
        if (checkpoint.getFormat() != kind.format()) {
            throw new UnknownBatchFormatException(checkpoint.getFormat(), kind.format());
        }
        require(height >= 0, "a negative height");
        var maps = new OwnershipMaps(kind);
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
                require(c.getRun() == n.getRun() || closed.contains(c.getRun()),
                        "a backup of a run that its node never had");
                var keepers = OwnershipCodec.keepers(c.getKeepersList());
                require(keepers.isEmpty() == (kind == WorldKind.LOGGED),
                        "a confirmed backup with keepers that its world does not name, or without those it does");
                require(!keepers.runs().containsKey(node), "a node that keeps its own backup");
                maps.ownership.confirm(node, c.getRun(),
                                       new Confirmation(OwnershipCodec.backup(c.getBackup()), keepers));
            }
        }
        for (var record : checkpoint.getPlacementList()) {
            require(record.hasBubble() && record.hasCell() && record.hasNode() && record.hasHosting(),
                    "not an entry of a placement map");
            var entry = OwnershipCodec.placement(record);
            require(maps.placement.get(entry.bubble()).isEmpty(), "a bubble twice");
            maps.placement.place(entry, OwnershipCodec.hosting(record.getHosting()));
        }
        maps.standing = checkpoint.getStanding();
        maps.loaded = checkpoint.hasLoaded() ? OwnershipCodec.digest(checkpoint.getLoaded()) : null;
        for (var record : checkpoint.getLoadingList()) {
            require(maps.loaded != null, "regions to be filled from no save");
            var region = OwnershipCodec.bubble(record.getRegion());
            require(maps.placement.get(region).isPresent(), "a region to be filled that is in no placement map");
            require(record.getHeight() >= 1 && record.getHeight() <= height, "a seed after the checkpoint");
            require(maps.loading.put(region, record.getHeight()) == null, "a region to be filled twice");
        }
        require(!(maps.standing && maps.isLoading()), "a world that was stopped before it was loaded");
        if (checkpoint.hasWorld()) {
            require(kind == WorldKind.DIRECT, "a world that is not to be named");
            maps.world = OwnershipCodec.world(checkpoint.getWorld());
        }
        maps.requireOfItsKind();
        return maps;
    }

    /**
     * The maps a checkpoint holds, for a reader that has these: of the same kind, and, if these name a world, of that
     * world. The checkpoint of another world, an earlier load's among them, is not taken.
     *
     * @throws UnknownBatchFormatException the checkpoint is of another format than the world's
     * @throws IllegalArgumentException    it is not a checkpoint, or it is one of another world than these maps name
     */
    public OwnershipMaps restoreOver(byte[] bytes, long height) {
        var restored = restore(bytes, height, kind);
        require(world == null || world.equals(restored.world), "the checkpoint of another world");
        return restored;
    }

    /** What the maps of a world of this kind never hold, whatever the bytes said. */
    private void requireOfItsKind() {
        for (var entry : placement.entries()) {
            var hosting = placement.hosting(entry.bubble()).orElseThrow();
            var wait = hosting.awaited();
            if (hosting.isStopped()) {
                require(kind == WorldKind.DIRECT, "a stopped region in a world that stops none");
                require(ownership.node(entry.node()).isPresent(),
                        "a stopped region of a node that the maps do not have");
                requireStopped(hosting.stopped(), hosting.epoch());
            } else if (wait == null) {
                require(kind == WorldKind.LOGGED || ofTheHost(entry.bubble(), hosting).isPresent(),
                        "a region of a direct world that runs without a confirmed backup");
            } else if (kind == WorldKind.LOGGED) {
                require(!wait.isNoBackupYet() && wait.keepers().isEmpty(), "a wait of a direct world");
            } else if (!wait.isNoBackupYet()) {
                // No region moves in a direct world: what it waits for is its first backup, or one that is kept.
                requireBase(wait, hosting.epoch());
                require(hosting.run().run().isPresent(), "a region that a run took over, without the run");
                require(!wait.without().contains(entry.bubble())
                        && wait.without().stream().allMatch(region -> placement.get(region).isPresent()),
                        "a region that owes no report and is none of the others");
            }
        }
        ownership.confirmed()
                 .values()
                 .forEach(runs -> runs.values().forEach(confirmation -> requireKeepers(confirmation.keepers())));
        if (kind == WorldKind.DIRECT) {
            require(ownership.entities().isEmpty() && ownership.tombstones().isEmpty() && loaded == null,
                    "an entity or a loaded save in a direct world");
            require(world != null == placement.isSeeded(), "a world with a seed and no name, or a name and no seed");
        }
    }

    /**
     * What a region of a direct world that was taken over, or is stopped, can be started from: a kept backup of a run
     * that is over and that had the region at an earlier epoch. The log gives no wait and no stop a backup of a run
     * that is still open.
     */
    private void requireBase(Hosting.Wait base, long epoch) {
        require(base.held() && base.backup() != null && !base.keepers().isEmpty()
                && !base.keepers().runs().containsKey(base.from()), "a wait that a direct world does not have");
        require(base.epoch() < epoch, "a backup of the region from no earlier epoch");
        require(ownership.isClosed(base.from(), base.run()), "a backup of a run that its node never closed");
        requireKeepers(base.keepers());
    }

    /**
     * What is left of a stopped region. The log stopped it when the run of every keeper of its base was over, and no
     * run that is over is open again.
     */
    private void requireStopped(Hosting.Wait base, long epoch) {
        requireBase(base, epoch);
        require(base.keepers().runs().entrySet().stream()
                    .noneMatch(k -> ownership.isCurrent(k.getKey(), k.getValue())),
                "stopped beside a keeper that has the backup");
    }

    /**
     * What a confirmation could have named: no more members than a backup has keepers, each a node in a run that it has
     * had. The maps never forget a closed run of a node, so a keeper named long ago is still found. The padding mark is
     * that of a run, and the maps hold the current run's only, so only a keeper named in that run is checked against
     * it.
     */
    private void requireKeepers(Keepers keepers) {
        require(keepers.runs().size() <= Backups.KEEPERS, "more keepers than a backup names");
        keepers.runs().forEach((keeper, run) -> {
            var state = ownership.node(keeper).orElse(null);
            require(state != null && (state.run() == run || state.closed().contains(run)),
                    "a keeper in a run that its node never had");
            require(state.run() != run || !state.padding(), "a padding member as a keeper");
        });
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
