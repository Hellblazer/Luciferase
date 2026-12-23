/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.luciferase.lucien.ownership.proto.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The ownership map and the placement map, and the five rules that apply a batch to them (RDR-025, "The ownership
 * map" and "The placement map").
 * <p>
 * The rules read the two maps, the batch and the height of its block, and nothing else: no clock, no Fireflies view,
 * no entity store. Two nodes that applied the same blocks in the same order have equal maps and equal
 * {@link #checkpoint() checkpoints}. Not thread-safe: one thread applies, and a reader takes a {@link #copy()}.
 */
public final class OwnershipMaps {

    private final OwnershipMap ownership;
    private final PlacementMap placement;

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

    /** An independent copy: a tick reads one and no other. */
    public OwnershipMaps copy() {
        return new OwnershipMaps(ownership.copy(), placement.copy());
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
        } else if (!ownership.isCurrent(id.node(), id.run())) {
            return ApplyResult.ignored(ApplyResult.Status.NOT_CURRENT_RUN);
        }

        var effects = new Effects();
        boolean seeded = applyPlacement(batch, effects);
        for (var move : batch.moves()) {
            applyMove(move, effects);
        }
        for (var removal : batch.removals()) {
            applyRemoval(batch, removal, height, effects);
        }
        // Rule 4: record the batch as applied. open() did that for batch 0.
        if (!batch.opens()) {
            ownership.record(id, batch.seen());
        }
        dropTombstones(batch, effects);
        var conflicts = seeded || batch.opens() ? paddingConflicts() : List.<ApplyResult.PaddingConflict>of();
        return new ApplyResult(ApplyResult.Status.APPLIED, List.copyOf(effects.moved), List.copyOf(effects.removed),
                               List.copyOf(effects.skipped), List.copyOf(effects.duplicates),
                               List.copyOf(effects.placed), List.copyOf(effects.placementSkipped), conflicts,
                               List.copyOf(effects.dropped));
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
                placement.place(e);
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
                placement.place(new PlacementEntry(current.bubble(), current.cell(), entry.node()));
                effects.placed.add(entry);
            } else {
                effects.placementSkipped.add(entry);
            }
        }
        return false;
    }

    /** Rule 2. */
    private void applyMove(Move move, Effects effects) {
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
        var now = new OwnershipMap.Owned(move.target(), move.targetBubble(), move.version() + 1,
                                         entry == null ? move.source() : entry.creator(), move.state());
        ownership.put(move.entityId(), now);
        effects.moved.add(new ApplyResult.Moved(move, now));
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
        final List<ApplyResult.Skipped>   skipped          = new ArrayList<>();
        final List<ApplyResult.Duplicate> duplicates       = new ArrayList<>();
        final List<PlacementEntry>        placed           = new ArrayList<>();
        final List<PlacementEntry>        placementSkipped = new ArrayList<>();
        final List<String>                dropped          = new ArrayList<>();
        final List<com.hellblazer.delos.cryptography.Digest> buried = new ArrayList<>();
    }

    /** The checkpoint of both maps: {@code format}, and every entry in sorted order. */
    public byte[] checkpoint() {
        var checkpoint = Checkpoint.newBuilder().setFormat(Batch.FORMAT);
        ownership.entities()
                 .forEach((id, e) -> checkpoint.addOwned(OwnedRecord.newBuilder()
                                                                    .setEntityId(id)
                                                                    .setOwner(OwnershipCodec.digest(e.owner()))
                                                                    .setBubble(OwnershipCodec.bubble(e.bubble()))
                                                                    .setVersion(e.version())
                                                                    .setCreator(OwnershipCodec.digest(e.creator()))
                                                                    .setState(OwnershipCodec.state(e.state()))));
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
            checkpoint.addNodes(record);
        });
        placement.entries().forEach(e -> checkpoint.addPlacement(OwnershipCodec.placement(e)));
        return checkpoint.build().toByteArray();
    }

    /**
     * The maps a checkpoint holds.
     *
     * @throws UnknownBatchFormatException the checkpoint is of a format this build does not know
     * @throws IllegalArgumentException    the bytes are not a checkpoint
     */
    public static OwnershipMaps restore(byte[] bytes) {
        Checkpoint checkpoint;
        try {
            checkpoint = Checkpoint.parseFrom(bytes);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("not an ownership checkpoint", e);
        }
        if (checkpoint.getFormat() != Batch.FORMAT) {
            throw new UnknownBatchFormatException(checkpoint.getFormat());
        }
        var maps = new OwnershipMaps();
        checkpoint.getOwnedList()
                  .forEach(e -> maps.ownership.put(e.getEntityId(),
                                                   new OwnershipMap.Owned(OwnershipCodec.digest(e.getOwner()),
                                                                          OwnershipCodec.bubble(e.getBubble()),
                                                                          e.getVersion(),
                                                                          OwnershipCodec.digest(e.getCreator()),
                                                                          OwnershipCodec.state(e.getState()))));
        checkpoint.getTombstonesList()
                  .forEach(t -> maps.ownership.restore(t.getEntityId(),
                                                       new OwnershipMap.Tombstone(t.getVersion(), OwnershipCodec.digest(
                                                       t.getCreator()), t.getHeight())));
        checkpoint.getNodesList().forEach(n -> {
            var above = new TreeMap<Long, Long>();
            n.getAboveList().forEach(a -> above.put(a.getSequence(), a.getSeen()));
            maps.ownership.restore(OwnershipCodec.digest(n.getNode()),
                                   new OwnershipMap.NodeRun(n.getRun(), n.getPadding(), n.getAppliedThrough(),
                                                            n.getAppliedThroughSeen(), above,
                                                            new TreeSet<>(n.getClosedList())));
        });
        checkpoint.getPlacementList().forEach(e -> maps.placement.place(OwnershipCodec.placement(e)));
        return maps;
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
