/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;

/**
 * The handovers of one node of a direct world (RDR-027, "Direct handover"): what each region that it runs has given away
 * and still owes, what it has accepted, which slots are done with, and the number of each resident's last handover. The
 * entities' states are the caller's, in its stores; this class sees one only as it leaves and as it arrives. Like
 * {@link RegionStates} it decides nothing about who hosts a region: that is read from the maps.
 * <p>
 * <b>One lock.</b> The stores and these lists change together. A caller takes an entity out of its store and calls
 * {@link #handOver}, or calls {@link #take(Digest, Handover, OwnershipMaps)} and puts the state into its store, under one
 * lock, and reads the stores for a backup and calls {@link #annotate} under the same. {@link #born} and {@link #remove}
 * are called under it too, with the store changed in the same hold. So no backup has an entity both as a resident and as
 * owed, and none misses one that is on its way.
 * <p>
 * <b>No clock.</b> Nothing here repeats by itself, and nothing here knows of time. The caller asks for {@link #handovers}
 * and {@link #summaries} from time to time, and each call gives all that is owed and all there is to say, to the hosts
 * that the maps name then. A node has to drive that from a clock that goes on while the simulated time stands: a receiver
 * that is behind refuses, and a source that repeats only as its simulated time advances would then wait for it for ever.
 * <p>
 * Of a region that the node has taken over with a backup nothing is done here yet: it does not run ({@link #runs}), and
 * {@link #annotate} refuses a backup that has it, since that backup would say that the region owes nothing. The records
 * of its last backup have to be restored here before the node makes its first.
 * <p>
 * Open with the model's author, for the increments that restore a region and that run this in a node:
 * <ul>
 * <li>A receiver accepts without bound, and the limit counts only what is owed, so a backup can grow past the 4 MiB that a
 * message may have.</li>
 * <li>An arrival that was accepted, and a death noted with it, are remembered for ever if the sender never confirms a
 * backup again.</li>
 * <li>A removal has no route to another node: {@link #remove} names the region that the entity is owed to, and nothing
 * takes the removal there.</li>
 * <li>A handover to a region whose host is evicted is taken, and counts against the node's limit until a new host settles
 * it.</li>
 * </ul>
 * <p>
 * The caller tells it of each applied batch ({@link #applied}). Not thread-safe.
 */
public final class RegionHandovers {

    /** What a node may owe, in bytes of its backup, unless set otherwise. */
    public static final int OWED_BYTES = 1 << 20;

    /** Why an entity may not go now. */
    public enum Refused {
        /** The region does not run here. */
        NOT_RUNNING,
        /** The entity is not a resident of the region. */
        NOT_HERE,
        /** The target is the region itself, or no region. */
        NO_SUCH_TARGET,
        /** An operator has to start the target again. */
        TARGET_STOPPED,
        /** The target has never had a confirmed backup, so nothing may be in it yet. */
        TARGET_WITHOUT_BACKUP,
        /** No confirmed backup of the region has the entity under its present number. */
        NOT_CONFIRMED,
        /** The node owes too much already. */
        OVER_LIMIT
    }

    /** What came of a departure: the handover, or why there is none. */
    public record Departure(Handover handover, Refused refused) {
    }

    public enum Outcome {
        /** It is new: it is recorded, and the caller puts the state into its store, if it is not dead. */
        ACCEPTED,
        /** It is recorded already, or long done with. */
        KNOWN,
        /** Nothing is recorded. The source keeps it and sends it again. */
        REFUSED
    }

    /**
     * What came of a removal. One that is not removed here is not gone: while it is on its way neither side has it as a
     * resident, so the caller goes on trying at both.
     *
     * @param removed whether the entity was a resident and is one no more: the caller takes it out of its store
     * @param owedTo  if not removed, the region that it is owed to, if this region owes it
     */
    public record Removed(boolean removed, Optional<UUID> owedTo) {
    }

    /** What a confirmed backup of this node's has of a region. */
    private record Base(BaseName name, Map<String, Long> numbers, HandoverRecords records) {
    }

    private static final class Region {
        private final UUID                                      id;
        private final long                                      epoch;
        private final TreeMap<String, Long>                     numbers  = new TreeMap<>();
        private final TreeMap<Crossing, HandoverRecords.Owed>   owed     = new TreeMap<>();
        private final TreeMap<Crossing, HandoverRecords.Accepted> accepted = new TreeMap<>();
        private final TreeMap<UUID, Slots>                      got      = new TreeMap<>();
        private final TreeMap<UUID, Long>                       given    = new TreeMap<>();
        private final TreeSet<String>                           died     = new TreeSet<>();
        private       Base                                      base;

        private Region(UUID id, long epoch) {
            this.id = id;
            this.epoch = epoch;
        }

        private HandoverRecords records() {
            return new HandoverRecords(owed, accepted, got, given, died);
        }
    }

    /** The sender's region and the receiver's: one stream of handovers and of summaries. */
    private record Pair(UUID from, UUID to) implements Comparable<Pair> {
        @Override
        public int compareTo(Pair other) {
            var byFrom = from.compareTo(other.from);
            return byFrom != 0 ? byFrom : to.compareTo(other.to);
        }
    }

    private final Digest                   self;
    private final long                     limit;
    private final TreeMap<UUID, Region>    regions      = new TreeMap<>();
    /** By pair: a summary whose entry this node has not come to in the log. */
    private final TreeMap<Pair, Summary>   early        = new TreeMap<>();
    /** By node: the regions of this node's of which it remembers something, until the next summaries go out. */
    private final Map<Digest, SortedSet<UUID>> rememberedBy = new TreeMap<>(OwnershipMap.NODE_ORDER);
    /** By target region, what is owed to it in bytes: a running sum. */
    private final TreeMap<UUID, Long>      owedBytes    = new TreeMap<>();
    private       long                     run;

    public RegionHandovers(Digest self) {
        this(self, OWED_BYTES);
    }

    /**
     * @param self  the node's member digest
     * @param limit how much the node may owe, in bytes of its backup. Only departures ask for it, and with nothing owed
     *              any one may go. What is owed to a stopped region does not count. It does not bound the backup
     */
    public RegionHandovers(Digest self, int limit) {
        this.self = Objects.requireNonNull(self, "self");
        this.limit = limit;
    }

    /**
     * The node applied a batch, or took a checkpoint. A region that is new here and never had a backup is empty; one that
     * is no longer here, or no longer at the same epoch, takes what this class had of it with it, and so does the end of
     * the node's run.
     *
     * @param maps    the node's, with the batch applied
     * @param run     the node's run
     * @param backups the backups of its own that the node holds, by name
     */
    public void applied(OwnershipMaps maps, long run, Function<BaseName, Optional<Backup>> backups) {
        if (run != this.run || !maps.ownership().isCurrent(self, run)) {
            clear();
            this.run = run;
            if (!maps.ownership().isCurrent(self, run)) {
                return;
            }
        }
        var hosted = maps.placement().hostedBy(self, run);
        for (var held : List.copyOf(regions.values())) {
            if (!hosted.contains(held.id) || maps.placement().hosting(held.id).orElseThrow().epoch() != held.epoch) {
                List.copyOf(held.owed.keySet()).forEach(c -> settled(held, c));
                regions.remove(held.id);
            }
        }
        for (var id : hosted) {
            var hosting = maps.placement().hosting(id).orElseThrow();
            if (!regions.containsKey(id) && maps.base(id).isEmpty()) {
                regions.put(id, new Region(id, hosting.epoch()));
            }
        }
        for (var region : regions.values()) {
            var confirmed = maps.base(region.id)
                                .map(base -> base.backup())
                                .filter(name -> name.node().equals(self) && name.run() == run);
            if (confirmed.isPresent() && (region.base == null || !region.base.name().equals(confirmed.get()))) {
                region.base = backups.apply(confirmed.get())
                                     .flatMap(backup -> backup.region(region.id, region.epoch))
                                     .map(state -> new Base(confirmed.get(), numbers(state), state.handovers()))
                                     .orElse(null);
            }
        }
        var waiting = List.copyOf(early.values());
        early.clear();
        waiting.forEach(s -> take(s, maps));
    }

    private static Map<String, Long> numbers(RegionState state) {
        var numbers = new TreeMap<String, Long>();
        state.entities().forEach(e -> numbers.put(e.entityId(), e.version()));
        return numbers;
    }

    /**
     * Whether the region runs here. Only then are entities born, handed over and accepted in it. One that has never had a
     * confirmed backup does not run, and in this build neither does one that was taken over with a backup.
     */
    public boolean runs(UUID region, OwnershipMaps maps) {
        var held = regions.get(region);
        return held != null && runs(held, maps);
    }

    private static boolean runs(Region region, OwnershipMaps maps) {
        return maps.placement()
                   .hosting(region.id)
                   .map(hosting -> hosting.epoch() == region.epoch && RegionStates.mayRun(hosting))
                   .orElse(false);
    }

    private Region running(UUID region, OwnershipMaps maps) {
        var held = regions.get(region);
        if (held == null || !runs(held, maps)) {
            throw new IllegalStateException("the region " + region + " does not run on " + self);
        }
        return held;
    }

    /**
     * An entity is born in the region. The caller puts its state into its store.
     *
     * @throws IllegalStateException the region does not run, or has the entity already
     */
    public void born(UUID region, String entityId, OwnershipMaps maps) {
        var held = running(region, maps);
        if (held.numbers.putIfAbsent(EntityIds.require(entityId), 0L) != null) {
            throw new IllegalStateException(entityId + " is in the region " + region + " already");
        }
    }

    /** The number of the resident's last handover, 0 for one born here. */
    public OptionalLong numberOf(UUID region, String entityId) {
        var held = regions.get(region);
        var number = held == null ? null : held.numbers.get(entityId);
        return number == null ? OptionalLong.empty() : OptionalLong.of(number);
    }

    /**
     * A resident leaves the world, or dies. One that came here and whose arrival is still remembered leaves its death with
     * the region. It is final only with the next confirmed backup: a crash before that brings the entity back.
     */
    public Removed remove(UUID region, String entityId, OwnershipMaps maps) {
        var held = regions.get(region);
        if (held == null) {
            return new Removed(false, Optional.empty());
        }
        if (runs(held, maps)) {
            var number = held.numbers.remove(entityId);
            if (number != null) {
                if (number > 0 && held.accepted.containsKey(new Crossing(entityId, number))) {
                    held.died.add(entityId);
                }
                return new Removed(true, Optional.empty());
            }
        }
        // The highest number is the last departure: earlier ones that are still owed have gone on.
        return new Removed(false, held.owed.entrySet()
                                           .stream()
                                           .filter(e -> e.getKey().entityId().equals(entityId))
                                           .reduce((earlier, later) -> later)
                                           .map(e -> e.getValue().to()));
    }

    /**
     * Whether the entity may start for the other region now. It waits for a confirmed backup of its arrival, between two
     * regions of one node as well; one that was born here and never came does not wait.
     * <p>
     * A target whose host is gone is not refused: the entity is owed to it, and goes to the host that a takeover gives the
     * region.
     *
     * @param state what the entity is now, which the limit is measured by
     * @return why not, or empty
     */
    public Optional<Refused> mayHandOver(UUID region, String entityId, EntityState state, UUID to, OwnershipMaps maps) {
        var held = regions.get(region);
        if (held == null || !runs(held, maps)) {
            return Optional.of(Refused.NOT_RUNNING);
        }
        var number = held.numbers.get(entityId);
        if (number == null || state == null) {
            return Optional.of(Refused.NOT_HERE);
        }
        var target = maps.placement().hosting(to);
        if (to.equals(region) || target.isEmpty()) {
            return Optional.of(Refused.NO_SUCH_TARGET);
        }
        if (target.get().isStopped()) {
            return Optional.of(Refused.TARGET_STOPPED);
        }
        if (maps.base(to).isEmpty()) {
            return Optional.of(Refused.TARGET_WITHOUT_BACKUP);
        }
        if (number != 0 && (held.base == null || !number.equals(held.base.numbers().get(entityId)))) {
            return Optional.of(Refused.NOT_CONFIRMED);
        }
        var owed = owedBytes(maps);
        var size = OwnershipCodec.sizeOf(new Crossing(entityId, number + 1),
                                         new HandoverRecords.Owed(to, held.given.getOrDefault(to, 0L) + 1, state, false));
        return owed > 0 && owed + size > limit ? Optional.of(Refused.OVER_LIMIT) : Optional.empty();
    }

    /**
     * The entity stops here and is owed to the other region, and never runs here again under this number. The caller takes
     * it out of its store, if it may go.
     */
    public Departure handOver(UUID region, String entityId, EntityState state, UUID to, OwnershipMaps maps) {
        var refused = mayHandOver(region, entityId, state, to, maps);
        if (refused.isPresent()) {
            return new Departure(null, refused.get());
        }
        var held = regions.get(region);
        var crossing = new Crossing(entityId, held.numbers.remove(entityId) + 1);
        var owed = new HandoverRecords.Owed(to, held.given.merge(to, 1L, Long::sum), state, false);
        held.owed.put(crossing, owed);
        owedBytes.merge(to, (long) OwnershipCodec.sizeOf(crossing, owed), Long::sum);
        return new Departure(handover(held, crossing, owed), null);
    }

    private static Handover handover(Region region, Crossing crossing, HandoverRecords.Owed owed) {
        return new Handover(region.id, region.epoch, owed.to(), owed.slot(), crossing, owed.state(), owed.dead());
    }

    private void settled(Region region, Crossing crossing) {
        var owed = region.owed.remove(crossing);
        owedBytes.merge(owed.to(), (long) -OwnershipCodec.sizeOf(crossing, owed),
                        (sum, less) -> sum + less == 0 ? null : sum + less);
    }

    /** What the node owes that the limit counts: all but what is owed to a stopped region. */
    public long owedBytes(OwnershipMaps maps) {
        return owedBytes.entrySet()
                        .stream()
                        .filter(e -> !stopped(e.getKey(), maps))
                        .mapToLong(Map.Entry::getValue)
                        .sum();
    }

    private static boolean stopped(UUID region, OwnershipMaps maps) {
        return maps.placement().hosting(region).map(Hosting::isStopped).orElse(false);
    }

    /**
     * All that is owed, to be sent again from time to time: one message for each node that hosts a target. What is owed to
     * a stopped region is kept, but not sent.
     */
    public List<Backups.Send> handovers(OwnershipMaps maps) {
        var byNode = new TreeMap<Digest, List<Handover>>(OwnershipMap.NODE_ORDER);
        for (var region : regions.values()) {
            if (!runs(region, maps)) {
                continue;
            }
            region.owed.forEach((crossing, owed) -> {
                if (!stopped(owed.to(), maps)) {
                    maps.placement()
                        .get(owed.to())
                        .ifPresent(target -> byNode.computeIfAbsent(target.node(), n -> new ArrayList<>())
                                                   .add(handover(region, crossing, owed)));
                }
            });
        }
        return byNode.entrySet().stream().map(e -> new Backups.Send(e.getKey(), new Handovers(e.getValue()))).toList();
    }

    /**
     * A handover came in. It is accepted only where its target runs, from the node that hosts the region that it comes
     * from, and under that region's present epoch as the maps here have it.
     *
     * @param from the sender, from its TLS identity
     */
    public Outcome take(Digest from, Handover handover, OwnershipMaps maps) {
        var region = regions.get(handover.to());
        if (region == null || !runs(region, maps) || handover.from().equals(handover.to())) {
            return Outcome.REFUSED;
        }
        var source = maps.placement().get(handover.from());
        if (source.isEmpty() || !source.get().node().equals(from)
            || maps.placement().hosting(handover.from()).orElseThrow().epoch() != handover.epoch()) {
            return Outcome.REFUSED;
        }
        var got = got(region, handover.from(), handover.epoch());
        if (got.covers(handover.slot())) {
            return Outcome.KNOWN;
        }
        region.got.put(handover.from(), got.with(handover.slot()));
        // It can have come under a slot of an earlier epoch.
        var crossing = handover.crossing();
        if (region.accepted.containsKey(crossing)) {
            return Outcome.KNOWN;
        }
        region.accepted.put(crossing, new HandoverRecords.Accepted(handover.from(), handover.epoch(), handover.slot()));
        if (handover.dead()) {
            region.died.add(crossing.entityId());
        } else {
            region.numbers.put(crossing.entityId(), crossing.number());
        }
        return Outcome.ACCEPTED;
    }

    private static Slots got(Region region, UUID from, long epoch) {
        var got = region.got.get(from);
        return got == null || got.epoch() != epoch ? Slots.none(epoch) : got;
    }

    /**
     * What the confirmed backups of the regions here say of their dealings with other regions, and of which regions the
     * regions here remember an arrival: one message for each node that it is for, this node included. A pair with nothing
     * to say is left out, unless the receiver has said that it remembers something of the sender's.
     */
    public List<Backups.Send> summaries(OwnershipMaps maps) {
        var summaries = new TreeMap<Digest, List<Summary>>(OwnershipMap.NODE_ORDER);
        var remembered = new TreeMap<Digest, TreeSet<UUID>>(OwnershipMap.NODE_ORDER);
        for (var region : regions.values()) {
            if (!runs(region, maps)) {
                continue;
            }
            for (var accepted : region.accepted.values()) {
                maps.placement()
                    .get(accepted.from())
                    .ifPresent(source -> remembered.computeIfAbsent(source.node(), n -> new TreeSet<>())
                                                   .add(accepted.from()));
            }
            if (region.base == null) {
                continue;
            }
            for (var to : partners(region, maps)) {
                var target = maps.placement().get(to);
                if (to.equals(region.id) || target.isEmpty() || stopped(to, maps)) {
                    continue;
                }
                summaries.computeIfAbsent(target.get().node(), n -> new ArrayList<>()).add(summary(region, to));
            }
        }
        rememberedBy.clear();
        var nodes = new TreeSet<Digest>(OwnershipMap.NODE_ORDER);
        nodes.addAll(summaries.keySet());
        nodes.addAll(remembered.keySet());
        return nodes.stream()
                    .map(node -> new Backups.Send(node, new Summaries(summaries.getOrDefault(node, List.of()),
                                                                      remembered.getOrDefault(node, new TreeSet<>()))))
                    .toList();
    }

    /** The regions that the region's base has something to say to, and those of the nodes that ask. */
    private SortedSet<UUID> partners(Region region, OwnershipMaps maps) {
        var partners = new TreeSet<UUID>();
        var records = region.base.records();
        records.owed().values().forEach(o -> partners.add(o.to()));
        records.accepted().values().forEach(a -> partners.add(a.from()));
        partners.addAll(records.got().keySet());
        partners.addAll(records.given().keySet());
        rememberedBy.forEach((node, set) -> {
            if (set.contains(region.id)) {
                maps.placement()
                    .entries()
                    .stream()
                    .filter(e -> e.node().equals(node))
                    .forEach(e -> partners.add(e.bubble()));
            }
        });
        return partners;
    }

    private static Summary summary(Region region, UUID to) {
        var records = region.base.records();
        var slots = new TreeSet<Long>();
        var owed = new TreeSet<Crossing>();
        records.owed().forEach((crossing, o) -> {
            if (o.to().equals(to)) {
                slots.add(o.slot());
                owed.add(crossing);
            }
        });
        var accepted = new TreeSet<Crossing>();
        records.accepted().forEach((crossing, a) -> {
            if (a.from().equals(to)) {
                accepted.add(crossing);
            }
        });
        return new Summary(region.base.name(), region.id, region.epoch, to, records.given().getOrDefault(to, 0L), slots,
                           owed, records.got().get(to), accepted);
    }

    /**
     * Summaries came in. Each counts once this node has come to the entry that confirms its backup, and no longer than
     * that is the last; one that is ahead of the log here waits for it.
     *
     * @param from the sender, from its TLS identity
     */
    public void take(Digest from, Summaries summaries, OwnershipMaps maps) {
        if (summaries.remembered().isEmpty()) {
            rememberedBy.remove(from);
        } else {
            rememberedBy.put(from, summaries.remembered());
        }
        summaries.summaries().stream().filter(s -> s.image().node().equals(from)).forEach(s -> take(s, maps));
    }

    private void take(Summary summary, OwnershipMaps maps) {
        var region = regions.get(summary.to());
        // One of a region that is placed nowhere is not kept: a sender may name any number of them.
        if (region == null || !runs(region, maps) || maps.placement().get(summary.from()).isEmpty()) {
            return;
        }
        var base = maps.base(summary.from());
        if (base.isPresent() && base.get().backup().equals(summary.image())
            && maps.placement().hosting(summary.from()).orElseThrow().epoch() == summary.epoch()) {
            settle(region, summary);
        } else if (mayStillBeConfirmed(summary.image(), maps)) {
            // Under one epoch a region has one host, so that the ticks of its backups can be compared.
            early.merge(new Pair(summary.from(), summary.to()), summary,
                        (a, b) -> b.epoch() > a.epoch() || b.epoch() == a.epoch()
                                                           && b.image().name().tick() > a.image().name().tick() ? b : a);
        }
    }

    private static boolean mayStillBeConfirmed(BaseName image, OwnershipMaps maps) {
        return !maps.ownership().isClosed(image.node(), image.run()) && maps.ownership()
                                                                           .confirmed(image.node(), image.run())
                                                                           .map(last -> last.tick() < image.name()
                                                                                                           .tick())
                                                                           .orElse(true);
    }

    private void settle(Region region, Summary summary) {
        var done = region.owed.entrySet()
                              .stream()
                              .filter(e -> e.getValue().to().equals(summary.from())
                                           && (summary.accepted().contains(e.getKey()) || summary.got() != null
                                                                                          && summary.got().epoch()
                                                                                          == region.epoch
                                                                                          && summary.got()
                                                                                                    .covers(e.getValue()
                                                                                                             .slot())))
                              .map(Map.Entry::getKey)
                              .toList();
        done.forEach(c -> settled(region, c));
        var closed = got(region, summary.from(), summary.epoch()).closed(summary.given(), summary.owedSlots());
        if (closed.isEmpty()) {
            region.got.remove(summary.from());
        } else {
            region.got.put(summary.from(), closed);
        }
        region.accepted.entrySet().removeIf(e -> {
            var accepted = e.getValue();
            var gone = summary.epoch() > accepted.epoch()
                       || summary.epoch() == accepted.epoch() && summary.given() >= accepted.slot();
            return accepted.from().equals(summary.from()) && gone && !summary.owed().contains(e.getKey());
        });
        region.died.removeIf(id -> region.accepted.keySet().stream().noneMatch(c -> c.entityId().equals(id)));
    }

    /**
     * The node's backup with what this class has of each of its regions: the number of each resident and the lists.
     *
     * @param backup as {@link RegionStates#backup} made it, from stores that have not changed since
     * @throws IllegalStateException a store and the lists do not agree on who is in a region, or the backup has a region
     *                               of which there are no lists here: one that was taken over with a backup
     */
    public Backup annotate(Backup backup) {
        var annotated = backup.regions().stream().map(state -> {
            var region = regions.get(state.region());
            // Every region of a backup is hosted here, and applied() has lists for each that never had a backup.
            if (region == null || region.epoch != state.epoch()) {
                throw new IllegalStateException(
                "no lists of the region " + state.region() + " at epoch " + state.epoch() + " on " + self
                + ": a backup would say that it owes nothing");
            }
            var residents = state.entities().stream().map(e -> {
                var number = region.numbers.get(e.entityId());
                if (number == null) {
                    throw new IllegalStateException(
                    e.entityId() + " is in the store of " + region.id + " and not in its lists");
                }
                return new RegionState.Resident(e.entityId(), number, e.state(), e.removing());
            }).toList();
            if (residents.size() != region.numbers.size()) {
                throw new IllegalStateException(
                "the store of " + region.id + " has " + residents.size() + " of its " + region.numbers.size()
                + " residents");
            }
            return new RegionState(state.region(), state.epoch(), residents, region.records());
        }).toList();
        return new Backup(backup.node(), backup.run(), backup.name(), annotated, backup.given(), backup.states(),
                          backup.bases());
    }

    /** How many summaries are ahead of the log here and wait for it. */
    int waiting() {
        return early.size();
    }

    HandoverRecords records(UUID region) {
        var held = regions.get(region);
        return held == null ? HandoverRecords.NONE : held.records();
    }

    /** The run is over: nothing that it held counts any more. */
    public void clear() {
        regions.clear();
        early.clear();
        rememberedBy.clear();
        owedBytes.clear();
    }
}
