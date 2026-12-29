/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.lucien.ownership.proto.*;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.util.OptionalLong;
import java.util.UUID;

/**
 * The wire form of {@code ownership.proto}. The same values give the same bytes: no message holds a protobuf map, and
 * a caller writes repeated fields in the order it gives them.
 */
public final class OwnershipCodec {

    private OwnershipCodec() {
    }

    /** The bytes of one batch: what CHOAM orders. */
    public static byte[] encode(Batch batch) {
        var record = BatchRecord.newBuilder()
                                .setFormat(batch.format())
                                .setNode(digest(batch.id().node()))
                                .setRun(batch.id().run())
                                .setSequence(batch.id().sequence())
                                .setPadding(batch.padding())
                                .setTick(batch.tick())
                                .setSeen(batch.seen());
        if (batch.viewId() != null) {
            record.setViewId(digest(batch.viewId()));
        }
        batch.placement().forEach(e -> record.addPlacement(placement(e)));
        batch.moves().forEach(m -> record.addMoves(move(m)));
        batch.removals().forEach(r -> record.addRemovals(removal(r)));
        batch.arrivals().forEach(a -> record.addArrivals(arrival(a)));
        batch.releases().forEach(r -> record.addReleases(release(r)));
        batch.silent().forEach(s -> record.addSilent(silent(s)));
        if (!batch.regions().equals(RegionItems.NONE)) {
            record.setRegions(regions(batch.regions()));
        }
        return record.build().toByteArray();
    }

    /**
     * @throws UnknownBatchFormatException the batch is of a format this build does not know; nothing else of it is read
     * @throws IllegalArgumentException    the bytes are not a batch
     */
    public static Batch decode(byte[] bytes) {
        BatchRecord record;
        try {
            record = BatchRecord.parseFrom(bytes);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("not an ownership batch", e);
        }
        if (record.getFormat() != Batch.FORMAT) {
            throw new UnknownBatchFormatException(record.getFormat());
        }
        return new Batch(record.getFormat(),
                         new BatchId(digest(record.getNode()), record.getRun(), record.getSequence()),
                         record.getPadding(),
                         record.getPlacementList().stream().map(OwnershipCodec::placement).toList(),
                         record.hasViewId() ? digest(record.getViewId()) : null, record.getTick(),
                         record.getMovesList().stream().map(OwnershipCodec::move).toList(),
                         record.getRemovalsList().stream().map(OwnershipCodec::removal).toList(),
                         record.getArrivalsList().stream().map(OwnershipCodec::arrival).toList(),
                         record.getReleasesList().stream().map(OwnershipCodec::release).toList(),
                         record.getSilentList().stream().map(OwnershipCodec::silent).toList(),
                         record.hasRegions() ? regions(record.getRegions()) : RegionItems.NONE, record.getSeen());
    }

    /** The bytes of a state message: what a source sends to the owner, beside the log. */
    public static byte[] encode(HandoverState message) {
        var record = HandoverStateRecord.newBuilder()
                                        .setFormat(Batch.FORMAT)
                                        .setEntityId(message.entityId())
                                        .setVersion(message.version())
                                        .setRemoved(message.removed());
        if (!message.removed()) {
            record.setState(state(message.state()));
        }
        return record.build().toByteArray();
    }

    /**
     * @throws UnknownBatchFormatException the message is of a format this build does not know
     * @throws IllegalArgumentException    the bytes are not a state message
     */
    public static HandoverState decodeState(byte[] bytes) {
        HandoverStateRecord record;
        try {
            record = HandoverStateRecord.parseFrom(bytes);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("not a state message", e);
        }
        if (record.getFormat() != Batch.FORMAT) {
            throw new UnknownBatchFormatException(record.getFormat());
        }
        if (record.getRemoved() == record.hasState()) {
            // Never read as a removal because something is missing: the owner would take the entity out of the world.
            throw new IllegalArgumentException("a state message with a state and a removal, or neither: "
                                               + record.getEntityId());
        }
        return new HandoverState(record.getEntityId(), record.getVersion(),
                                 record.hasState() ? state(record.getState()) : null);
    }

    /** The bytes a move adds to a batch, for the size limit. */
    static int sizeOf(Move move) {
        return move(move).getSerializedSize() + 4;
    }

    /** The bytes a removal adds to a batch, for the size limit. */
    static int sizeOf(Removal removal) {
        return removal(removal).getSerializedSize() + 4;
    }

    /** The bytes an arrival adds to a batch, for the size limit. */
    static int sizeOf(Arrival arrival) {
        return arrival(arrival).getSerializedSize() + 4;
    }

    /** The bytes a release adds to a batch, for the size limit. */
    static int sizeOf(Release release) {
        return release(release).getSerializedSize() + 4;
    }

    /** The bytes a silent entry adds to a batch, for the size limit. */
    static int sizeOf(Silent silent) {
        return silent(silent).getSerializedSize() + 4;
    }

    static BackupRecord backup(BackupName backup) {
        return BackupRecord.newBuilder().setTick(backup.tick()).setHeight(backup.height()).build();
    }

    static BackupName backup(BackupRecord record) {
        return new BackupName(record.getTick(), record.getHeight());
    }

    static HostingRecord hosting(Hosting hosting) {
        var record = HostingRecord.newBuilder().setRun(sourceRun(hosting.run())).setEpoch(hosting.epoch());
        var wait = hosting.awaited();
        if (wait != null) {
            var awaited = RegionWaitRecord.newBuilder()
                                          .setFrom(digest(wait.from()))
                                          .setRun(wait.run())
                                          .setEpoch(wait.epoch())
                                          .setHeight(wait.height())
                                          .setHeld(wait.held());
            if (wait.backup() != null) {
                awaited.setBackup(backup(wait.backup()));
            }
            record.setAwaited(awaited);
        }
        return record.build();
    }

    static Hosting hosting(HostingRecord record) {
        Hosting.Wait wait = null;
        if (record.hasAwaited()) {
            var awaited = record.getAwaited();
            if (!awaited.hasFrom()) {
                throw new IllegalArgumentException("a region that waits for no node");
            }
            wait = new Hosting.Wait(digest(awaited.getFrom()), awaited.getRun(), awaited.getEpoch(),
                                    awaited.getHeight(), awaited.getHeld(),
                                    awaited.hasBackup() ? backup(awaited.getBackup()) : null);
        }
        return new Hosting(sourceRun(record.getRun()), record.getEpoch(), wait);
    }

    private static CorrectionRecord correction(Correction correction) {
        return CorrectionRecord.newBuilder()
                               .setEntityId(correction.entityId())
                               .setVersion(correction.version())
                               .setRegion(bubble(correction.region()))
                               .build();
    }

    private static Correction correction(CorrectionRecord record) {
        if (!record.hasRegion()) {
            throw new IllegalArgumentException("a correction without a region: " + record.getEntityId());
        }
        return new Correction(record.getEntityId(), record.getVersion(), bubble(record.getRegion()));
    }

    private static RegionItemsRecord regions(RegionItems items) {
        var record = RegionItemsRecord.newBuilder();
        if (items.confirmed() != null) {
            record.setConfirmed(backup(items.confirmed()));
        }
        items.arrivals()
             .forEach(a -> record.addArrivals(RegionEpoch.newBuilder()
                                                         .setRegion(bubble(a.region()))
                                                         .setEpoch(a.epoch())));
        if (items.move() != null) {
            var move = RegionMoveRecord.newBuilder().setTarget(digest(items.move().target()));
            items.move()
                 .regions()
                 .forEach(g -> move.addRegions(RegionEpoch.newBuilder()
                                                          .setRegion(bubble(g.region()))
                                                          .setEpoch(g.epoch())));
            items.move().corrections().forEach(c -> move.addCorrections(correction(c)));
            record.setMove(move);
        }
        items.takeovers().forEach(t -> record.addTakeovers(takeover(t)));
        return record.build();
    }

    private static RegionItems regions(RegionItemsRecord record) {
        RegionMove move = null;
        if (record.hasMove()) {
            var given = record.getMove();
            require(given.hasTarget(), "a region move to no node");
            move = new RegionMove(digest(given.getTarget()), given.getRegionsList().stream().map(r -> {
                require(r.hasRegion(), "a region move of no region");
                return new RegionMove.Given(bubble(r.getRegion()), r.getEpoch());
            }).toList(), given.getCorrectionsList().stream().map(OwnershipCodec::correction).toList());
        }
        return new RegionItems(record.hasConfirmed() ? backup(record.getConfirmed()) : null,
                               record.getArrivalsList().stream().map(a -> {
                                   require(a.hasRegion(), "an arrival of no region");
                                   return new RegionArrival(bubble(a.getRegion()), a.getEpoch());
                               }).toList(), move,
                               record.getTakeoversList().stream().map(OwnershipCodec::takeover).toList());
    }

    private static TakeoverRecord takeover(Takeover takeover) {
        var record = TakeoverRecord.newBuilder().setNode(digest(takeover.node())).setRun(takeover.run());
        if (takeover.backup() != null) {
            record.setBackup(backup(takeover.backup()));
        }
        takeover.regions()
                .forEach(r -> record.addRegions(TakenRegion.newBuilder()
                                                           .setRegion(bubble(r.region()))
                                                           .setTarget(digest(r.target()))
                                                           .setArrived(r.arrived())));
        takeover.corrections().forEach(c -> record.addCorrections(correction(c)));
        takeover.states()
                .forEach(s -> record.addStates(OwedState.newBuilder()
                                                        .setEntityId(s.entityId())
                                                        .setVersion(s.version())
                                                        .setState(state(s.state()))));
        return record.build();
    }

    private static Takeover takeover(TakeoverRecord record) {
        require(record.hasNode(), "a takeover of no node");
        return new Takeover(digest(record.getNode()), record.getRun(),
                            record.hasBackup() ? backup(record.getBackup()) : null,
                            record.getRegionsList().stream().map(r -> {
                                require(r.hasRegion() && r.hasTarget(), "a takeover with a part missing");
                                return new Takeover.Taken(bubble(r.getRegion()), digest(r.getTarget()), r.getArrived());
                            }).toList(), record.getCorrectionsList().stream().map(OwnershipCodec::correction).toList(),
                            record.getStatesList().stream().map(s -> {
                                require(s.hasState(), "an owed state without the state");
                                return new Takeover.Owed(s.getEntityId(), s.getVersion(), state(s.getState()));
                            }).toList());
    }

    private static void require(boolean holds, String otherwise) {
        if (!holds) {
            throw new IllegalArgumentException(otherwise);
        }
    }

    private static SilentRecord silent(Silent silent) {
        return SilentRecord.newBuilder()
                           .setNode(digest(silent.node()))
                           .setRun(silent.run())
                           .setBeats(silent.beats())
                           .build();
    }

    private static Silent silent(SilentRecord record) {
        return new Silent(digest(record.getNode()), record.getRun(), record.getBeats());
    }

    static MemberDigest digest(Digest digest) {
        var record = MemberDigest.newBuilder().setAlgorithm(digest.digestCode());
        for (long word : digest.getLongs()) {
            record.addHash(word);
        }
        return record.build();
    }

    static Digest digest(MemberDigest record) {
        // Not narrowed to a byte: 257 is no digest code. The constructor checks the number of words.
        var algorithm = DigestAlgorithm.fromDigestCode(record.getAlgorithm());
        var words = record.getHashList().stream().mapToLong(Long::longValue).toArray();
        return new Digest(algorithm, words);
    }

    static BubbleId bubble(UUID id) {
        return BubbleId.newBuilder().setMost(id.getMostSignificantBits()).setLeast(id.getLeastSignificantBits()).build();
    }

    static UUID bubble(BubbleId record) {
        return new UUID(record.getMost(), record.getLeast());
    }

    private static CellKey cell(TetreeKey<?> key) {
        return CellKey.newBuilder()
                      .setLevel(key.getLevel())
                      .setLowBits(key.getLowBits())
                      .setHighBits(key.getHighBits())
                      .build();
    }

    private static TetreeKey<?> cell(CellKey record) {
        return TetreeKey.create((byte) record.getLevel(), record.getLowBits(), record.getHighBits());
    }

    private static com.hellblazer.luciferase.lucien.ownership.proto.SourceRun sourceRun(SourceRun run) {
        var record = com.hellblazer.luciferase.lucien.ownership.proto.SourceRun.newBuilder();
        run.run().ifPresent(record::setRun);
        return record.build();
    }

    private static SourceRun sourceRun(com.hellblazer.luciferase.lucien.ownership.proto.SourceRun record) {
        return new SourceRun(record.hasRun() ? OptionalLong.of(record.getRun()) : OptionalLong.empty());
    }

    static PlacementRecord placement(PlacementEntry entry) {
        var record = PlacementRecord.newBuilder()
                                    .setBubble(bubble(entry.bubble()))
                                    .setCell(cell(entry.cell()))
                                    .setNode(digest(entry.node()));
        if (entry.change() != null) {
            record.setChange(PlacementChange.newBuilder()
                                            .setLost(digest(entry.change().lost()))
                                            .setSourceRun(sourceRun(entry.change().sourceRun())));
        }
        return record.build();
    }

    static PlacementEntry placement(PlacementRecord record) {
        var change = record.hasChange() ? new PlacementEntry.Change(digest(record.getChange().getLost()),
                                                                    sourceRun(record.getChange().getSourceRun()))
                                        : null;
        return new PlacementEntry(bubble(record.getBubble()), cell(record.getCell()), digest(record.getNode()), change);
    }

    private static MoveRecord move(Move move) {
        var record = MoveRecord.newBuilder()
                               .setEntityId(move.entityId())
                               .setVersion(move.version())
                               .setSource(digest(move.source()))
                               .setTarget(digest(move.target()))
                               .setTargetBubble(bubble(move.targetBubble()))
                               .setState(state(move.state()));
        if (move.sourceRun() != null) {
            record.setSourceRun(sourceRun(move.sourceRun()));
        }
        return record.build();
    }

    private static Move move(MoveRecord record) {
        if (!(record.hasSource() && record.hasTarget() && record.hasTargetBubble() && record.hasState())) {
            throw new IllegalArgumentException("a move with a part missing: " + record.getEntityId());
        }
        return new Move(record.getEntityId(), record.getVersion(), digest(record.getSource()),
                        digest(record.getTarget()), bubble(record.getTargetBubble()), state(record.getState()),
                        record.hasSourceRun() ? sourceRun(record.getSourceRun()) : null);
    }

    private static RemovalRecord removal(Removal removal) {
        return RemovalRecord.newBuilder().setEntityId(removal.entityId()).setVersion(removal.version()).build();
    }

    private static Removal removal(RemovalRecord record) {
        return new Removal(record.getEntityId(), record.getVersion());
    }

    private static ArrivalRecord arrival(Arrival arrival) {
        return ArrivalRecord.newBuilder().setEntityId(arrival.entityId()).setVersion(arrival.version()).build();
    }

    private static Arrival arrival(ArrivalRecord record) {
        return new Arrival(record.getEntityId(), record.getVersion());
    }

    private static ReleaseRecord release(Release release) {
        var record = ReleaseRecord.newBuilder().setEntityId(release.entityId()).setVersion(release.version());
        if (release.sourceRun() != null) {
            record.setSourceRun(sourceRun(release.sourceRun()));
        }
        return record.build();
    }

    private static Release release(ReleaseRecord record) {
        return new Release(record.getEntityId(), record.getVersion(),
                           record.hasSourceRun() ? sourceRun(record.getSourceRun()) : null);
    }

    static EntityStateRecord state(EntityState state) {
        var position = state.position();
        var velocity = state.velocity();
        var memory = state.memory();
        var remembered = Memory.newBuilder()
                               .setHeld(memory.held())
                               .setEffort(memory.effort())
                               .setRecovery(memory.recovery())
                               .setChase(memory.chase())
                               .setEnergy(memory.energy());
        if (memory.target() != null) {
            remembered.setTarget(memory.target());
        }
        var record = EntityStateRecord.newBuilder()
                                      .setX(position.x)
                                      .setY(position.y)
                                      .setZ(position.z)
                                      .setVx(velocity.x)
                                      .setVy(velocity.y)
                                      .setVz(velocity.z)
                                      .setSensingRadius(state.sensingRadius())
                                      .setAddedBucket(state.addedBucket())
                                      .setMemory(remembered);
        if (state.type() != null) {
            record.setType(state.type().name());
        }
        if (state.content() != null) {
            record.setContentKind(state.contentKind() == EntityState.ContentKind.STRING ? ContentKind.CONTENT_STRING
                                                                                        : ContentKind.CONTENT_TYPE)
                  .setContent(state.content());
        }
        return record.build();
    }

    static EntityState state(EntityStateRecord record) {
        if (!record.hasMemory()) {
            // Read as it is, a missing memory is an energy of 0: a hunter that has starved.
            throw new IllegalArgumentException("a state without a behaviour memory");
        }
        var memory = record.getMemory();
        var contentKind = switch (record.getContentKind()) {
            case CONTENT_NONE -> EntityState.ContentKind.NONE;
            case CONTENT_STRING -> EntityState.ContentKind.STRING;
            case CONTENT_TYPE -> EntityState.ContentKind.TYPE;
            default -> throw new IllegalArgumentException("unknown content kind " + record.getContentKindValue());
        };
        return new EntityState(new Point3d(record.getX(), record.getY(), record.getZ()),
                               new Vector3f(record.getVx(), record.getVy(), record.getVz()),
                               record.hasType() ? EntityType.valueOf(record.getType()) : null,
                               record.getSensingRadius(), record.getAddedBucket(),
                               new BehaviourMemory(memory.hasTarget() ? memory.getTarget() : null, memory.getHeld(),
                                                   memory.getEffort(), memory.getRecovery(), memory.getChase(),
                                                   memory.getEnergy()), contentKind,
                               record.hasContent() ? record.getContent() : null);
    }
}
