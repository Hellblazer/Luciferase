/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.lucien.ownership.proto.*;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.util.HashMap;
import java.util.List;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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
        record.setMark(switch (batch.mark()) {
            case NONE -> WorldMark.MARK_NONE;
            case SAVE -> WorldMark.MARK_SAVE;
            case STOP -> WorldMark.MARK_STOP;
            case GO_ON -> WorldMark.MARK_GO_ON;
        });
        if (batch.loads() != null) {
            record.setLoads(digest(batch.loads()));
        }
        if (batch.world() != null) {
            record.setWorld(world(batch.world()));
        }
        return record.build().toByteArray();
    }

    /** A batch of a world whose entities go through the log: {@link #decode(byte[], WorldKind)} for that kind. */
    public static Batch decode(byte[] bytes) {
        return decode(bytes, WorldKind.LOGGED);
    }

    /**
     * @param kind that of the world whose log the bytes are from: one world uses one way
     * @throws UnknownBatchFormatException the batch is of another format than the world's; nothing else of it is read
     * @throws IllegalArgumentException    the bytes are not a batch, or hold what a world of this kind does not
     */
    public static Batch decode(byte[] bytes, WorldKind kind) {
        BatchRecord record;
        try {
            record = BatchRecord.parseFrom(bytes);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("not an ownership batch", e);
        }
        if (record.getFormat() != kind.format()) {
            throw new UnknownBatchFormatException(record.getFormat(), kind.format());
        }
        var batch = new Batch(record.getFormat(),
                         new BatchId(digest(record.getNode()), record.getRun(), record.getSequence()),
                         record.getPadding(),
                         record.getPlacementList().stream().map(OwnershipCodec::placement).toList(),
                         record.hasLoads() ? digest(record.getLoads()) : null,
                         record.hasViewId() ? digest(record.getViewId()) : null, record.getTick(),
                         record.getMovesList().stream().map(OwnershipCodec::move).toList(),
                         record.getRemovalsList().stream().map(OwnershipCodec::removal).toList(),
                         record.getArrivalsList().stream().map(OwnershipCodec::arrival).toList(),
                         record.getReleasesList().stream().map(OwnershipCodec::release).toList(),
                         record.getSilentList().stream().map(OwnershipCodec::silent).toList(),
                         record.hasRegions() ? regions(record.getRegions()) : RegionItems.NONE,
                         switch (record.getMark()) {
                             case MARK_NONE -> Batch.Mark.NONE;
                             case MARK_SAVE -> Batch.Mark.SAVE;
                             case MARK_STOP -> Batch.Mark.STOP;
                             case MARK_GO_ON -> Batch.Mark.GO_ON;
                             case UNRECOGNIZED -> throw new IllegalArgumentException("an unknown mark");
                         }, record.getSeen(), record.hasWorld() ? world(record.getWorld()) : null);
        batch.requireOfItsFormat();
        return batch;
    }

    /** The bytes of what one node sends another beside the log, in a world whose entities go through it. */
    public static byte[] encodeMessage(NodeMessage message) {
        requireLogged(message);
        return message(NodeMessageRecord.newBuilder().setFormat(Batch.FORMAT), message).toByteArray();
    }

    /** The same in a direct world: of its format, and naming the world. */
    public static byte[] encodeMessage(NodeMessage message, UUID world) {
        return message(NodeMessageRecord.newBuilder().setFormat(Batch.DIRECT_FORMAT).setWorld(world(world)), message)
        .toByteArray();
    }

    private static NodeMessageRecord message(NodeMessageRecord.Builder record, NodeMessage message) {
        switch (message) {
            case HandoverState state -> record.setState(handover(state));
            case Backup backup -> record.setBackup(backup(backup));
            case BackupKept kept -> record.setKept(BackupKeptRecord.newBuilder()
                                                                   .setRun(kept.run())
                                                                   .setName(backup(kept.name()))
                                                                   .setKeeperRun(kept.keeperRun()));
            case BackupAsk ask -> {
                var asked = BackupAskRecord.newBuilder().setNode(digest(ask.node())).setRun(ask.run());
                if (ask.name() != null) {
                    asked.setName(backup(ask.name()));
                }
                record.setAsk(asked);
            }
            case BackupAnswer answer -> {
                var ask = answer.ask();
                var answered = BackupAnswerRecord.newBuilder()
                                                 .setNode(digest(ask.node()))
                                                 .setRun(ask.run())
                                                 .setKeeperRun(answer.keeperRun());
                if (ask.name() != null) {
                    answered.setName(backup(ask.name()));
                }
                if (answer.backup() != null) {
                    answered.setBackup(backup(answer.backup()));
                }
                record.setAnswer(answered);
            }
            case RegionGiven given -> record.setGiven(RegionGivenRecord.newBuilder()
                                                                       .setRun(given.run())
                                                                       .setState(region(given.state())));
            case Handovers handovers -> {
                var sent = HandoversRecord.newBuilder();
                handovers.handovers().forEach(h -> sent.addHandovers(handover(h)));
                record.setHandovers(sent);
            }
            case Summaries summaries -> {
                var sent = SummariesRecord.newBuilder();
                summaries.summaries().forEach(x -> sent.addSummaries(summary(x)));
                summaries.remembered().forEach(r -> sent.addRemembered(bubble(r)));
                sent.setSaysNothingOfRemembered(!summaries.saysRemembered());
                record.setSummaries(sent);
            }
            case Reports reports -> {
                var sent = ReportsRecord.newBuilder();
                reports.reports().forEach(r -> sent.addReports(report(r)));
                record.setReports(sent);
            }
            case RegionAsk ask -> {
                var asked = RegionAskRecord.newBuilder().setTarget(digest(ask.target()));
                ask.regions()
                   .forEach(g -> asked.addRegions(RegionEpoch.newBuilder()
                                                             .setRegion(bubble(g.region()))
                                                             .setEpoch(g.epoch())));
                record.setGive(asked);
            }
        }
        return record.build();
    }

    /**
     * @throws UnknownBatchFormatException the message is of a format this build does not know
     * @throws IllegalArgumentException    the bytes are not a message between nodes
     */
    public static NodeMessage decodeMessage(byte[] bytes) {
        var record = messageRecord(bytes);
        if (record.getFormat() != Batch.FORMAT) {
            throw new UnknownBatchFormatException(record.getFormat());
        }
        var message = message(record);
        requireLogged(message);
        return message;
    }

    /** What only a direct world has is of no world whose entities go through the log. */
    private static void requireLogged(NodeMessage message) {
        var direct = switch (message) {
            case Handovers it -> true;
            case Summaries it -> true;
            case Reports it -> true;
            case Backup backup -> hasHandovers(backup);
            case BackupAnswer answer -> answer.backup() != null && hasHandovers(answer.backup());
            case RegionGiven given -> !given.state().handovers().isEmpty();
            case HandoverState it -> false;
            case BackupKept it -> false;
            case BackupAsk it -> false;
            case RegionAsk it -> false;
        };
        require(!direct, "a message of a direct world in one whose entities go through the log");
    }

    private static boolean hasHandovers(Backup backup) {
        return Stream.concat(backup.regions().stream(), backup.given().stream())
                     .anyMatch(r -> !r.handovers().isEmpty());
    }

    /**
     * A message of the direct world of that name.
     *
     * @throws UnknownBatchFormatException the message is not of the format of a direct world
     * @throws IllegalArgumentException    the bytes are not a message between nodes, or one of another world
     */
    public static NodeMessage decodeMessage(byte[] bytes, UUID world) {
        var record = messageRecord(bytes);
        if (record.getFormat() != Batch.DIRECT_FORMAT) {
            throw new UnknownBatchFormatException(record.getFormat(), Batch.DIRECT_FORMAT);
        }
        require(record.hasWorld() && world(record.getWorld()).equals(world), "a message of another world");
        var message = message(record);
        require(!(message instanceof BackupKept kept && kept.keeperRun() == 0) && !(
                message instanceof BackupAnswer answer && answer.keeperRun() == 0),
                "an answer of a direct world without the run of its sender");
        return message;
    }

    private static NodeMessageRecord messageRecord(byte[] bytes) {
        try {
            return NodeMessageRecord.parseFrom(bytes);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("not a message between nodes", e);
        }
    }

    private static NodeMessage message(NodeMessageRecord record) {
        return switch (record.getMessageCase()) {
            case STATE -> handover(record.getState());
            case BACKUP -> backup(record.getBackup());
            case KEPT -> new BackupKept(record.getKept().getRun(), name(record.getKept().hasName(),
                                                                       record.getKept().getName()),
                                        record.getKept().getKeeperRun());
            case ASK -> new BackupAsk(digest(record.getAsk().getNode()), record.getAsk().getRun(),
                                      name(record.getAsk().hasName(), record.getAsk().getName()));
            case ANSWER -> {
                var answer = record.getAnswer();
                yield new BackupAnswer(new BackupAsk(digest(answer.getNode()), answer.getRun(),
                                                     name(answer.hasName(), answer.getName())),
                                       answer.hasBackup() ? backup(answer.getBackup()) : null,
                                       answer.getKeeperRun());
            }
            case GIVEN -> new RegionGiven(record.getGiven().getRun(), region(record.getGiven().getState()));
            case GIVE -> new RegionAsk(digest(record.getGive().getTarget()),
                                       record.getGive()
                                             .getRegionsList()
                                             .stream()
                                             .map(r -> new RegionMove.Given(bubble(r.getRegion()), r.getEpoch()))
                                             .toList());
            case HANDOVERS -> new Handovers(record.getHandovers()
                                                  .getHandoversList()
                                                  .stream()
                                                  .map(OwnershipCodec::handover)
                                                  .toList());
            case REPORTS -> new Reports(record.getReports()
                                         .getReportsList()
                                         .stream()
                                         .map(OwnershipCodec::report)
                                         .toList());
            case SUMMARIES -> summaries(record.getSummaries());
            case MESSAGE_NOT_SET -> throw new IllegalArgumentException("an empty message");
        };
    }

    private static BackupName name(boolean has, BackupRecord name) {
        return has ? backup(name) : null;
    }

    private static BackupStateRecord backup(Backup backup) {
        var record = BackupStateRecord.newBuilder()
                                      .setNode(digest(backup.node()))
                                      .setRun(backup.run())
                                      .setName(backup(backup.name()));
        backup.regions().forEach(r -> record.addRegions(region(r)));
        backup.given().forEach(r -> record.addGiven(region(r)));
        backup.states().forEach(s -> record.addStates(handover(s)));
        backup.bases()
              .forEach((region, base) -> record.addBases(KnownBaseRecord.newBuilder()
                                                                        .setRegion(bubble(region))
                                                                        .setNode(digest(base.node()))
                                                                        .setRun(base.run())
                                                                        .setName(backup(base.name()))));
        return record.build();
    }

    private static Backup backup(BackupStateRecord record) {
        if (!record.hasName()) {
            throw new IllegalArgumentException("a backup without a name");
        }
        var bases = new HashMap<UUID, BaseName>();
        for (var base : record.getBasesList()) {
            require(base.hasRegion() && base.hasNode() && base.hasName(), "a known base with a part missing");
            require(bases.put(bubble(base.getRegion()),
                              new BaseName(digest(base.getNode()), base.getRun(), backup(base.getName()))) == null,
                    "two bases of one region");
        }
        return new Backup(digest(record.getNode()), record.getRun(), backup(record.getName()),
                          record.getRegionsList().stream().map(OwnershipCodec::region).toList(),
                          record.getGivenList().stream().map(OwnershipCodec::region).toList(),
                          record.getStatesList().stream().map(OwnershipCodec::handover).toList(), bases);
    }

    private static ArrivedRecord arrived(Report.Arrived arrived) {
        var record = ArrivedRecord.newBuilder()
                                  .setCrossing(crossing(arrived.crossing()))
                                  .setConfirmed(arrived.confirmed())
                                  .setDead(arrived.dead());
        if (arrived.state() != null) {
            record.setState(state(arrived.state()));
        }
        return record.build();
    }

    private static Report.Arrived arrived(ArrivedRecord record) {
        require(record.hasCrossing(), "an arrival without its crossing");
        return new Report.Arrived(crossing(record.getCrossing()), record.getConfirmed(),
                                  record.hasState() ? state(record.getState()) : null, record.getDead());
    }

    private static ReportRecord report(Report report) {
        var record = ReportRecord.newBuilder()
                                 .setFrom(bubble(report.from()))
                                 .setRun(report.run())
                                 .setFromEpoch(report.fromEpoch())
                                 .setTo(bubble(report.to()))
                                 .setEpoch(report.epoch())
                                 .setPart(report.part())
                                 .setParts(report.parts());
        report.arrivals().forEach(a -> record.addArrivals(arrived(a)));
        report.accepted().forEach(c -> record.addAccepted(crossing(c)));
        return record.build();
    }

    private static Report report(ReportRecord record) {
        require(record.hasFrom() && record.hasTo(), "a report with a part missing");
        var accepted = record.getAcceptedList()
                             .stream()
                             .map(OwnershipCodec::crossing)
                             .collect(Collectors.toCollection(TreeSet::new));
        require(accepted.size() == record.getAcceptedCount(), "a crossing that a report lists twice");
        return new Report(bubble(record.getFrom()), record.getRun(), record.getFromEpoch(), bubble(record.getTo()),
                          record.getEpoch(), record.getPart(), record.getParts(),
                          record.getArrivalsList().stream().map(OwnershipCodec::arrived).toList(), accepted);
    }

    /** What an arrival takes of a report. */
    static int sizeOf(Report.Arrived arrived) {
        return CodedOutputStream.computeMessageSize(ReportRecord.ARRIVALS_FIELD_NUMBER, arrived(arrived));
    }

    /** What a crossing takes of a report's list of what is accepted. */
    static int sizeOfAccepted(Crossing crossing) {
        return CodedOutputStream.computeMessageSize(ReportRecord.ACCEPTED_FIELD_NUMBER, crossing(crossing));
    }

    /** What a handover takes of a message. */
    static int sizeOf(Handover handover) {
        return CodedOutputStream.computeMessageSize(HandoversRecord.HANDOVERS_FIELD_NUMBER, handover(handover));
    }

    /** What a summary takes of a message. */
    static int sizeOf(Summary summary) {
        return CodedOutputStream.computeMessageSize(SummariesRecord.SUMMARIES_FIELD_NUMBER, summary(summary));
    }

    /** What a report, or a part of one, takes of a message. */
    static int sizeOf(Report report) {
        return CodedOutputStream.computeMessageSize(ReportsRecord.REPORTS_FIELD_NUMBER, report(report));
    }

    /** The bytes of a message of a direct world; the world's own take the same whatever it is. */
    static int sizeOfMessage(NodeMessage message) {
        var record = NodeMessageRecord.newBuilder()
                                      .setFormat(Batch.DIRECT_FORMAT)
                                      .setWorld(world(new UUID(-1, -1)));
        return message(record, message).getSerializedSize();
    }

    /** What an entry that is owed takes of a backup. */
    static int sizeOf(Crossing crossing, HandoverRecords.Owed owed) {
        return owed(crossing, owed).getSerializedSize();
    }

    /** The bytes that a message with this backup has at least: the backup's own. */
    static int sizeOf(Backup backup) {
        return backup(backup).getSerializedSize();
    }

    /**
     * The bytes of the longest message that carries the backup between the nodes of a direct world: a keeper's answer to
     * a takeover, which names the backup asked for beside it. A backup that is sent to keepers has to fit in this one.
     */
    static int sizeOfAnswer(Backup backup) {
        var ask = new BackupAsk(backup.node(), backup.run(), backup.name());
        // The world and the keeper's run are fixed fields, whose length does not depend on their value unless it is 0.
        var record = NodeMessageRecord.newBuilder()
                                      .setFormat(Batch.DIRECT_FORMAT)
                                      .setWorld(world(new UUID(-1, -1)));
        return message(record, new BackupAnswer(ask, backup, -1)).getSerializedSize();
    }

    static WorldId world(UUID world) {
        return WorldId.newBuilder()
                      .setMost(world.getMostSignificantBits())
                      .setLeast(world.getLeastSignificantBits())
                      .build();
    }

    static UUID world(WorldId record) {
        return new UUID(record.getMost(), record.getLeast());
    }

    static List<KeeperRecord> keepers(Keepers keepers) {
        return keepers.runs()
                      .entrySet()
                      .stream()
                      .map(k -> KeeperRecord.newBuilder().setNode(digest(k.getKey())).setRun(k.getValue()).build())
                      .toList();
    }

    static Keepers keepers(List<KeeperRecord> records) {
        var runs = new HashMap<Digest, Long>();
        for (var record : records) {
            require(record.hasNode(), "a keeper that is no node");
            require(runs.put(digest(record.getNode()), record.getRun()) == null, "a keeper twice");
        }
        return runs.isEmpty() ? Keepers.NONE : new Keepers(runs);
    }

    private static RegionStateRecord region(RegionState region) {
        var record = RegionStateRecord.newBuilder().setRegion(bubble(region.region())).setEpoch(region.epoch());
        region.entities()
              .forEach(e -> record.addEntities(ResidentRecord.newBuilder()
                                                             .setEntityId(e.entityId())
                                                             .setVersion(e.version())
                                                             .setState(state(e.state()))
                                                             .setRemoving(e.removing())));
        if (!region.handovers().isEmpty()) {
            record.setHandovers(handovers(region.handovers()));
        }
        return record.build();
    }

    private static RegionState region(RegionStateRecord record) {
        return new RegionState(bubble(record.getRegion()), record.getEpoch(),
                               record.getEntitiesList()
                                     .stream()
                                     .map(e -> new RegionState.Resident(e.getEntityId(), e.getVersion(),
                                                                        state(e.getState()), e.getRemoving()))
                                     .toList(),
                               record.hasHandovers() ? handovers(record.getHandovers()) : HandoverRecords.NONE);
    }

    private static HandoverRecordsRecord handovers(HandoverRecords records) {
        var record = HandoverRecordsRecord.newBuilder();
        records.owed().forEach((crossing, owed) -> record.addOwed(owed(crossing, owed)));
        records.accepted()
               .forEach((crossing, accepted) -> record.addAccepted(AcceptedRecord.newBuilder()
                                                                                 .setCrossing(crossing(crossing))
                                                                                 .setFrom(bubble(accepted.from()))
                                                                                 .setEpoch(accepted.epoch())
                                                                                 .setSlot(accepted.slot())));
        records.got()
               .forEach((from, slots) -> record.addGot(GotRecord.newBuilder()
                                                                .setFrom(bubble(from))
                                                                .setSlots(slots(slots))));
        records.given()
               .forEach((to, count) -> record.addGiven(GivenRecord.newBuilder().setTo(bubble(to)).setCount(count)));
        records.died().forEach(record::addDied);
        return record.build();
    }

    private static HandoverRecords handovers(HandoverRecordsRecord record) {
        var owed = new TreeMap<Crossing, HandoverRecords.Owed>();
        for (var it : record.getOwedList()) {
            require(it.hasCrossing() && it.hasTo(), "an owed entry with a part missing");
            var entry = new HandoverRecords.Owed(bubble(it.getTo()), it.getSlot(),
                                                 it.hasState() ? state(it.getState()) : null, it.getDead());
            require(owed.put(crossing(it.getCrossing()), entry) == null, "a crossing owed twice");
        }
        var accepted = new TreeMap<Crossing, HandoverRecords.Accepted>();
        for (var it : record.getAcceptedList()) {
            require(it.hasCrossing() && it.hasFrom(), "an arrival with a part missing");
            var entry = new HandoverRecords.Accepted(bubble(it.getFrom()), it.getEpoch(), it.getSlot());
            require(accepted.put(crossing(it.getCrossing()), entry) == null, "a crossing accepted twice");
        }
        var got = new TreeMap<UUID, Slots>();
        for (var it : record.getGotList()) {
            require(it.hasFrom() && it.hasSlots(), "slots with a part missing");
            require(got.put(bubble(it.getFrom()), slots(it.getSlots())) == null, "two streams from one region");
        }
        var given = new TreeMap<UUID, Long>();
        for (var it : record.getGivenList()) {
            require(it.hasTo(), "slots given to no region");
            require(given.put(bubble(it.getTo()), it.getCount()) == null, "two streams to one region");
        }
        var died = new TreeSet<String>(record.getDiedList());
        require(died.size() == record.getDiedCount(), "a death twice");
        return new HandoverRecords(owed, accepted, got, given, died);
    }

    private static CrossingRecord crossing(Crossing crossing) {
        return CrossingRecord.newBuilder().setEntityId(crossing.entityId()).setNumber(crossing.number()).build();
    }

    private static Crossing crossing(CrossingRecord record) {
        return new Crossing(record.getEntityId(), record.getNumber());
    }

    private static OwedRecord owed(Crossing crossing, HandoverRecords.Owed owed) {
        var record = OwedRecord.newBuilder()
                               .setCrossing(crossing(crossing))
                               .setTo(bubble(owed.to()))
                               .setSlot(owed.slot())
                               .setDead(owed.dead());
        if (owed.state() != null) {
            record.setState(state(owed.state()));
        }
        return record.build();
    }

    private static SlotsRecord slots(Slots slots) {
        var record = SlotsRecord.newBuilder().setEpoch(slots.epoch()).setUpTo(slots.upTo());
        slots.beyond()
             .forEach((first, last) -> record.addBeyond(SlotRunRecord.newBuilder().setFirst(first).setLast(last)));
        return record.build();
    }

    private static Slots slots(SlotsRecord record) {
        var beyond = new TreeMap<Long, Long>();
        for (var run : record.getBeyondList()) {
            require(beyond.isEmpty() || run.getFirst() > beyond.lastKey(), "runs of slots out of order");
            beyond.put(run.getFirst(), run.getLast());
        }
        return new Slots(record.getEpoch(), record.getUpTo(), beyond);
    }

    private static HandoverRecord handover(Handover handover) {
        var record = HandoverRecord.newBuilder()
                                   .setFrom(bubble(handover.from()))
                                   .setEpoch(handover.epoch())
                                   .setTo(bubble(handover.to()))
                                   .setSlot(handover.slot())
                                   .setCrossing(crossing(handover.crossing()))
                                   .setDead(handover.dead());
        if (handover.state() != null) {
            record.setState(state(handover.state()));
        }
        return record.build();
    }

    private static Handover handover(HandoverRecord record) {
        require(record.hasFrom() && record.hasTo() && record.hasCrossing(), "a handover with a part missing");
        return new Handover(bubble(record.getFrom()), record.getEpoch(), bubble(record.getTo()), record.getSlot(),
                            crossing(record.getCrossing()), record.hasState() ? state(record.getState()) : null,
                            record.getDead());
    }

    private static SummaryRecord summary(Summary summary) {
        var record = SummaryRecord.newBuilder()
                                  .setNode(digest(summary.image().node()))
                                  .setRun(summary.image().run())
                                  .setName(backup(summary.image().name()))
                                  .setFrom(bubble(summary.from()))
                                  .setEpoch(summary.epoch())
                                  .setTo(bubble(summary.to()))
                                  .setGiven(summary.given())
                                  .addAllOwedSlots(summary.owedSlots());
        summary.owed().forEach(c -> record.addOwed(crossing(c)));
        if (summary.got() != null) {
            record.setGot(slots(summary.got()));
        }
        summary.accepted().forEach(c -> record.addAccepted(crossing(c)));
        return record.build();
    }

    private static Summaries summaries(SummariesRecord record) {
        return new Summaries(record.getSummariesList().stream().map(OwnershipCodec::summary).toList(),
                             record.getRememberedList()
                                   .stream()
                                   .map(OwnershipCodec::bubble)
                                   .collect(Collectors.toCollection(TreeSet::new)),
                             !record.getSaysNothingOfRemembered());
    }

    private static Summary summary(SummaryRecord record) {
        require(record.hasNode() && record.hasName() && record.hasFrom() && record.hasTo(),
                "a summary with a part missing");
        var slots = new TreeSet<Long>(record.getOwedSlotsList());
        var owed = record.getOwedList()
                         .stream()
                         .map(OwnershipCodec::crossing)
                         .collect(Collectors.toCollection(TreeSet::new));
        require(record.getGiven() >= 0, "fewer than no slots given");
        require(slots.size() == record.getOwedSlotsCount() && owed.size() == record.getOwedCount()
                && slots.size() == owed.size(), "the owed slots and the owed handovers are not one for one");
        require(slots.isEmpty() || slots.first() >= 1 && slots.last() <= record.getGiven(),
                "an owed slot that was not given");
        return new Summary(new BaseName(digest(record.getNode()), record.getRun(), backup(record.getName())),
                           bubble(record.getFrom()), record.getEpoch(), bubble(record.getTo()), record.getGiven(),
                           slots, owed, record.hasGot() ? slots(record.getGot()) : null,
                           record.getAcceptedList()
                                 .stream()
                                 .map(OwnershipCodec::crossing)
                                 .collect(Collectors.toCollection(TreeSet::new)));
    }

    /** The bytes of a state message: what a source sends to the owner, beside the log. */
    static byte[] encode(HandoverState message) {
        return handover(message).toByteArray();
    }

    private static HandoverStateRecord handover(HandoverState message) {
        var record = HandoverStateRecord.newBuilder()
                                        .setFormat(Batch.FORMAT)
                                        .setEntityId(message.entityId())
                                        .setVersion(message.version())
                                        .setRemoved(message.removed());
        if (!message.removed()) {
            record.setState(state(message.state()));
        }
        return record.build();
    }

    /**
     * @throws UnknownBatchFormatException the message is of a format this build does not know
     * @throws IllegalArgumentException    the bytes are not a state message
     */
    static HandoverState decodeState(byte[] bytes) {
        HandoverStateRecord record;
        try {
            record = HandoverStateRecord.parseFrom(bytes);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("not a state message", e);
        }
        return handover(record);
    }

    private static HandoverState handover(HandoverStateRecord record) {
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
        if (wait != null && wait.isNoBackupYet()) {
            record.setAwaited(RegionWaitRecord.newBuilder().setNoBackup(true));
        } else if (wait != null) {
            record.setAwaited(wait(wait));
        }
        if (hosting.stopped() != null) {
            record.setStopped(wait(hosting.stopped()));
        }
        return record.build();
    }

    private static RegionWaitRecord wait(Hosting.Wait wait) {
        var record = RegionWaitRecord.newBuilder()
                                     .setFrom(digest(wait.from()))
                                     .setRun(wait.run())
                                     .setEpoch(wait.epoch())
                                     .setHeight(wait.height())
                                     .setHeld(wait.held())
                                     .addAllKeepers(keepers(wait.keepers()));
        if (wait.backup() != null) {
            record.setBackup(backup(wait.backup()));
        }
        wait.without().forEach(region -> record.addWithout(bubble(region)));
        return record.build();
    }

    private static Hosting.Wait wait(RegionWaitRecord record) {
        require(record.hasFrom(), "a region that waits for no node");
        // An awaited wait for a first backup is read before this; what a stopped region has is a backup.
        require(!record.getNoBackup(), "a stopped region that waits for a first backup");
        var without = record.getWithoutList().stream().map(OwnershipCodec::bubble).collect(Collectors.toSet());
        require(without.size() == record.getWithoutCount(), "a region named twice as owing no report");
        return new Hosting.Wait(digest(record.getFrom()), record.getRun(), record.getEpoch(), record.getHeight(),
                                record.getHeld(), record.hasBackup() ? backup(record.getBackup()) : null,
                                keepers(record.getKeepersList()), without);
    }

    static Hosting hosting(HostingRecord record) {
        Hosting.Wait wait = null;
        if (record.hasAwaited()) {
            var awaited = record.getAwaited();
            if (awaited.getNoBackup()) {
                require(!awaited.hasFrom() && !awaited.hasBackup() && awaited.getKeepersCount() == 0
                        && awaited.getWithoutCount() == 0, "a wait for the first backup that names one");
                wait = new Hosting.Wait(null, awaited.getRun(), awaited.getEpoch(), awaited.getHeight(),
                                        awaited.getHeld(), null, Keepers.NONE);
            } else {
                wait = wait(awaited);
            }
        }
        return new Hosting(sourceRun(record.getRun()), record.getEpoch(), wait,
                           record.hasStopped() ? wait(record.getStopped()) : null);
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
        record.addAllKeepers(keepers(items.keepers()));
        items.arrivals()
             .forEach(a -> record.addArrivals(RegionEpoch.newBuilder()
                                                         .setRegion(bubble(a.region()))
                                                         .setEpoch(a.epoch())
                                                         .setTick(a.tick())));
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
        items.stops().forEach(s -> record.addStops(stop(s)));
        items.restarts()
             .forEach(r -> record.addRestarts(RegionRestartRecord.newBuilder()
                                                                 .setRegion(bubble(r.region()))
                                                                 .setEpoch(r.epoch())
                                                                 .setBase(baseName(r.base()))
                                                                 .setTarget(digest(r.target()))));
        items.unopened()
             .forEach(u -> record.addUnopened(UnopenedTakeoverRecord.newBuilder()
                                                                    .setRegion(bubble(u.region()))
                                                                    .setAbsent(digest(u.absent()))
                                                                    .setEpoch(u.epoch())
                                                                    .setTarget(digest(u.target()))));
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
                               keepers(record.getKeepersList()), record.getArrivalsList().stream().map(a -> {
                                   require(a.hasRegion(), "an arrival of no region");
                                   return new RegionArrival(bubble(a.getRegion()), a.getEpoch(), a.getTick());
                               }).toList(), move,
                               record.getTakeoversList().stream().map(OwnershipCodec::takeover).toList(),
                               record.getStopsList().stream().map(OwnershipCodec::stop).toList(),
                               record.getRestartsList().stream().map(r -> {
                                   require(r.hasRegion() && r.hasBase() && r.hasTarget(),
                                           "a restart with a part missing");
                                   return new RegionRestart(bubble(r.getRegion()), r.getEpoch(), baseName(r.getBase()),
                                                            digest(r.getTarget()));
                               }).toList(),
                               record.getUnopenedList().stream().map(u -> {
                                   require(u.hasRegion() && u.hasAbsent() && u.hasTarget(),
                                           "an item of a node that never opened with a part missing");
                                   return new UnopenedTakeover(bubble(u.getRegion()), digest(u.getAbsent()),
                                                               u.getEpoch(), digest(u.getTarget()));
                               }).toList());
    }

    private static BaseNameRecord baseName(BaseName base) {
        return BaseNameRecord.newBuilder()
                             .setNode(digest(base.node()))
                             .setRun(base.run())
                             .setBackup(backup(base.name()))
                             .build();
    }

    private static BaseName baseName(BaseNameRecord record) {
        require(record.hasNode() && record.hasBackup(), "a backup that is not named in full");
        return new BaseName(digest(record.getNode()), record.getRun(), backup(record.getBackup()));
    }

    private static RegionStopRecord stop(RegionStop stop) {
        var record = RegionStopRecord.newBuilder()
                                     .setRegion(bubble(stop.region()))
                                     .setEpoch(stop.epoch())
                                     .setBase(baseName(stop.base()));
        stop.answered()
            .forEach((node, run) -> record.addAnswered(AnswerRecord.newBuilder().setNode(digest(node)).setRun(run)));
        return record.build();
    }

    private static RegionStop stop(RegionStopRecord record) {
        require(record.hasRegion() && record.hasBase(), "a stop with a part missing");
        var answered = new HashMap<Digest, Long>();
        for (var answer : record.getAnsweredList()) {
            require(answer.hasNode(), "an answer of no node");
            require(answered.put(digest(answer.getNode()), answer.getRun()) == null, "a node that answered twice");
        }
        return new RegionStop(bubble(record.getRegion()), record.getEpoch(), baseName(record.getBase()), answered);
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
                           .setByOperator(silent.byOperator())
                           .build();
    }

    private static Silent silent(SilentRecord record) {
        return new Silent(digest(record.getNode()), record.getRun(), record.getBeats(),
                          record.getByOperator());
    }

    public static MemberDigest member(Digest node) {
        return digest(node);
    }

    public static Digest member(MemberDigest record) {
        return digest(record);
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

    public static BubbleId bubble(UUID id) {
        return BubbleId.newBuilder().setMost(id.getMostSignificantBits()).setLeast(id.getLeastSignificantBits()).build();
    }

    public static UUID bubble(BubbleId record) {
        return new UUID(record.getMost(), record.getLeast());
    }

    public static CellKey cell(TetreeKey<?> key) {
        return CellKey.newBuilder()
                      .setLevel(key.getLevel())
                      .setLowBits(key.getLowBits())
                      .setHighBits(key.getHighBits())
                      .build();
    }

    public static TetreeKey<?> cell(CellKey record) {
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
        return PlacementRecord.newBuilder()
                              .setBubble(bubble(entry.bubble()))
                              .setCell(cell(entry.cell()))
                              .setNode(digest(entry.node()))
                              .build();
    }

    static PlacementEntry placement(PlacementRecord record) {
        return new PlacementEntry(bubble(record.getBubble()), cell(record.getCell()), digest(record.getNode()));
    }

    private static MoveRecord move(Move move) {
        return MoveRecord.newBuilder()
                         .setEntityId(move.entityId())
                         .setVersion(move.version())
                         .setRegion(bubble(move.region()))
                         .setEpoch(move.epoch())
                         .setTarget(bubble(move.targetBubble()))
                         .setState(state(move.state()))
                         .build();
    }

    private static Move move(MoveRecord record) {
        if (!(record.hasRegion() && record.hasTarget() && record.hasState())) {
            throw new IllegalArgumentException("a move with a part missing: " + record.getEntityId());
        }
        return new Move(record.getEntityId(), record.getVersion(), bubble(record.getRegion()), record.getEpoch(),
                        bubble(record.getTarget()), state(record.getState()));
    }

    private static RemovalRecord removal(Removal removal) {
        return RemovalRecord.newBuilder()
                            .setEntityId(removal.entityId())
                            .setVersion(removal.version())
                            .setRegion(bubble(removal.region()))
                            .setEpoch(removal.epoch())
                            .build();
    }

    private static Removal removal(RemovalRecord record) {
        if (!record.hasRegion()) {
            throw new IllegalArgumentException("a removal without a region: " + record.getEntityId());
        }
        if (record.getEpoch() < 1) {
            throw new IllegalArgumentException("a removal without an epoch: " + record.getEntityId());
        }
        return new Removal(record.getEntityId(), record.getVersion(), bubble(record.getRegion()), record.getEpoch());
    }

    private static ArrivalRecord arrival(Arrival arrival) {
        return ArrivalRecord.newBuilder().setEntityId(arrival.entityId()).setVersion(arrival.version()).build();
    }

    private static Arrival arrival(ArrivalRecord record) {
        return new Arrival(record.getEntityId(), record.getVersion());
    }

    private static ReleaseRecord release(Release release) {
        return ReleaseRecord.newBuilder().setEntityId(release.entityId()).setVersion(release.version()).build();
    }

    private static Release release(ReleaseRecord record) {
        return new Release(record.getEntityId(), record.getVersion());
    }

    /** An entity's state as moves, state messages and saved worlds carry it. */
    public static EntityStateRecord state(EntityState state) {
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

    /** @throws IllegalArgumentException the record is not a whole state */
    public static EntityState state(EntityStateRecord record) {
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
