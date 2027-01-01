/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.simulation.entity.EntityIdentifiers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;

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
 * <b>An entity id is never used again.</b> That is the caller's contract, and the rule for which summary counts holds only
 * under it. A summary counts also when a later backup is the base by then, and it lists what came before the last takeover
 * of its target by entity id and number. Were an id born again after such a takeover, that list would settle the new
 * entity's handover of the same number, and the entity would be lost. What is remembered, a repeated removal and what the
 * reports of a takeover take out go by the id too. {@link #born} refuses an id that a region of the node still knows
 * of: a resident, one that it still owes, one whose death it keeps. An arrival in a slot that is not done with is judged
 * by its crossing first. One that the receiving region has accepted from the same region under an earlier epoch is a
 * repeat, and {@link Outcome#KNOWN}, also while the entity is a resident; accepted from another region, or under an
 * epoch that is not before this one, it is a {@link Outcome#CONFLICT}. A crossing that the region has not accepted is a
 * CONFLICT if the region has a resident of the id. An id that the region only owes, or knows to be dead, is accepted,
 * as it has to be for an entity that comes back. No more than that is caught.
 * <p>
 * <b>No clock.</b> Nothing here repeats by itself, and nothing here knows of time. The caller asks for {@link #handovers}
 * and {@link #summaries} from time to time, and each call gives all that is owed and all there is to say, to the hosts
 * that the maps name then. A node has to drive that from a clock that goes on while the simulated time stands: a receiver
 * that is behind refuses, and a source that repeats only as its simulated time advances would then wait for it for ever.
 * <p>
 * <b>A region that was taken over.</b> {@link #restore} gives it the lists of its last backup. Until it is started it
 * does not run, it is in no backup of the node's, so that the node can go on backing up its other regions, and its
 * confirmed backup stays the old one. From its start it runs, also before its arrival is applied. It says nothing of
 * that old backup to the regions that it dealt with: its summaries begin with a confirmed backup of its new host's.
 * <p>
 * Before that, every other region that owes a report has to have sent one ({@link #reports},
 * {@link #take(Digest, Reports, OwnershipMaps)}), and {@link #start} reconciles its lists with what they say.
 * <p>
 * For later increments:
 * <ul>
 * <li>Before this runs in a node, a backup that is too big for one message is split for sending, and a receiver that would
 * go over a set size refuses. Two full nodes that owe each other then never move, so it has to be reported, and the
 * largest backup has to be a setting that a person can raise.</li>
 * <li>What is accepted, and the deaths noted with it, grow for as long as the sender confirms no backup. The slots given
 * since the sender's own confirmed backup are to count against the limit.</li>
 * </ul>
 * <p>
 * The caller tells it of each applied batch ({@link #applied}). Not thread-safe.
 */
public final class RegionHandovers {

    private static final Logger log = LoggerFactory.getLogger(RegionHandovers.class);

    /** The rules that a test leaves out, one at a time, to show what each is for. Nothing else leaves one out. */
    enum Rule {
        /** An entity goes on only once a confirmed backup has its arrival. */
        WAITS_UNTIL_CONFIRMED,
        /** What is owed is kept until a confirmed backup of the receiver has it, not only until the receiver has it. */
        OWES_UNTIL_CONFIRMED,
        /** What was accepted is kept after the entity has gone on or died. */
        REMEMBERS_WHAT_LEFT,
        /** Slots that the sender's confirmed backup does not owe any more are closed before their crossings go. */
        CLOSES_SLOTS,
        /** A handover from before the last takeover of its region is refused. */
        REFUSES_OLD_EPOCHS,
        /** A crossing that came already under an earlier epoch is known again. */
        KNOWS_CROSSINGS_AGAIN,
        /** A region that was taken over runs only once all others have reported. */
        WAITS_FOR_ALL_REPORTS,
        /** A stopped region's report is done without only if the backup names its last confirmed one. */
        EXCUSES_ONLY_WHOSE_LAST_BACKUP_WAS_KNOWN,
        /** A host that has asked for the stop of its region does not restore it before it has read the answer. */
        WAITS_FOR_THE_ANSWER_TO_A_STOP,
        /** What others have, and no confirmed backup of theirs, is owed to them again. */
        OWES_WHAT_IS_REPORTED
    }

    /** What is left free of a message for the lengths that grow with what is in it. */
    private static final int SLACK = 32;

    /** What a node may owe, in bytes of its backup, unless set otherwise. */
    public static final int OWED_BYTES = 1 << 20;

    /** Why a report that a restored region waits for is not here. */
    public enum Cause {
        /** Its region is stopped: it reports once an operator has started it again. */
        STOPPED,
        /**
         * It is hosted here, and the backup that it waits for lacks it. That is for good: with a copy of the backup no
         * stop is asked for it, and every new host of it is given the same backup. Only the node that hosts the region
         * knows it; to every other one it is {@link #NOT_HEARD}.
         */
        LACKED_BY_ITS_BACKUP,
        /**
         * It is hosted here, and its report cannot be sent: one item of it is too big for a message, or it would take
         * more than {@link Report#MAX_PARTS} parts. One entity, with all that is said of it, fits in any message
         * ({@code EntityIdentifiers}), so that only a fault in the code makes such an item; and a report of real
         * messages stays far below the most parts. A takeover of either region makes the report anew, from a newer state
         * or from the last confirmed backup; until then both wait. Only the node that hosts the region knows it; to
         * every other one it is {@link #NOT_HEARD}.
         */
        TOO_BIG_TO_REPORT,
        /** Nothing is wrong with it that this node knows of. */
        NOT_HEARD
    }

    /** A region whose report a restored region still waits for. */
    public record MissingReport(UUID region, Cause cause) {
    }

    /** What was last said of the reports that a region waits for. */
    private record Said(long epoch, List<MissingReport> missing) {
    }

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
        /** The run that hosts the target is over in this node's maps, so that nobody runs it until a takeover. */
        TARGET_HOST_GONE,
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
        REFUSED,
        /**
         * Another entity has this identifier here, or came with this crossing: identifiers were used twice. Nothing is
         * recorded and the slot stays open, so the source keeps the entity and goes on sending. No repeat will help: from
         * increment 6 the node reports it, once for each crossing. Only the receiving region is looked at, so an
         * identifier that is forgotten there is not caught.
         */
        CONFLICT
    }

    /**
     * What came of a removal. Only a resident is removed here, by a call on its node. A removal is done once a region has
     * reported it and a backup of that region made afterwards is confirmed under the same epoch; if the region is taken
     * over before that, the entity may be back and the caller tries again. This record carries no epoch and no tick, so a
     * caller cannot see that before increment 6.
     * <p>
     * For an entity on its way the answer names the region that it is owed to, and removes nothing. The caller tries
     * again on the node of that region: nothing carries the call there. That an entity is not found proves no removal, and
     * a repeated call does not say whether an earlier one removed it. A caller that has lost an answer may give up, and
     * then reports "not found".
     *
     * @param removed whether the entity was a resident and is one no more: the caller takes it out of its store
     * @param owedTo  if not removed, the region that it is owed to, if this region owes it
     */
    public record Removed(boolean removed, Optional<UUID> owedTo) {
    }

    /**
     * What a confirmed backup has of a region: one of this node's, or, of a region that it has taken over and has not yet
     * confirmed, the one that it restored the region from.
     *
     * @param epoch the region's in that backup
     * @param bases the backup's ({@link Backup#bases}): which backup of each region its maker knew to be the last
     */
    private record Base(BaseName name, long epoch, Map<String, Long> numbers, HandoverRecords records,
                        Map<UUID, BaseName> bases) {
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
        /** Of a region that was taken over and not started: who was in it, as its backup has them. Null otherwise. */
        private       List<RegionState.Resident>                restored;
        /** It was taken over and has been started here: it runs before its arrival is applied too. */
        private       boolean                                   started;
        /** Why it will not be started, or null. */
        private       RecoveryFault.Contradiction               fault;

        private Region(UUID id, long epoch) {
            this.id = id;
            this.epoch = epoch;
        }

        private HandoverRecords records() {
            return new HandoverRecords(owed, accepted, got, given, died);
        }
    }

    /** The parts of one region's report that are here. All are of one epoch of the reporter, and so of one report. */
    private static final class Collected {
        private final long                     fromEpoch;
        private final int                      parts;
        private final TreeMap<Integer, Report> got = new TreeMap<>();

        private Collected(Report first) {
            this.fromEpoch = first.fromEpoch();
            this.parts = first.parts();
        }

        private boolean complete() {
            return got.size() == parts;
        }
    }

    /** What has come for one epoch of a region that has not started, by the region that reports. */
    private record Reported(long epoch, TreeMap<UUID, Collected> from) {
    }

    /** The reporting region and the region that it reports for. */
    private record Reporting(UUID from, UUID to) implements Comparable<Reporting> {
        @Override
        public int compareTo(Reporting other) {
            var byFrom = from.compareTo(other.from);
            return byFrom != 0 ? byFrom : to.compareTo(other.to);
        }
    }

    /** A report as it was first made, in its parts, and the epoch then of the region that it is for. */
    private record Frozen(long epoch, List<Report> parts) {
    }

    /**
     * The place of a summary that waits: the sender's region, the receiver's, and the node that sent it. That node is
     * not always the region's host as the maps here have it, since they may be behind. With a place for each node, one
     * that names a region of another takes only its own.
     */
    private record Place(UUID from, UUID to, Digest sender) implements Comparable<Place> {
        @Override
        public int compareTo(Place other) {
            var byFrom = from.compareTo(other.from);
            var byTo = byFrom != 0 ? byFrom : to.compareTo(other.to);
            return byTo != 0 ? byTo : OwnershipMap.NODE_ORDER.compare(sender, other.sender);
        }
    }

    private final Digest                   self;
    private final long                     limit;
    private final TreeMap<UUID, Region>    regions      = new TreeMap<>();
    /** By pair of regions and sender: a summary whose entry this node has not come to in the log. */
    private final TreeMap<Place, Summary>  early        = new TreeMap<>();
    /** By node: the regions of this node's of which it remembers something, until the next summaries go out. */
    private final Map<Digest, SortedSet<UUID>> rememberedBy = new TreeMap<>(OwnershipMap.NODE_ORDER);
    /** By target region, what is owed to it in bytes: a running sum. */
    private final TreeMap<UUID, Long>      owedBytes    = new TreeMap<>();
    private final TreeMap<Reporting, Frozen> frozen     = new TreeMap<>();
    /**
     * By region of this node's that has not started: the reports that have come for it. They are taken also before the
     * region is restored here, so that a reporter that is lost before the backup has come is not waited for. They go when
     * the region is stopped, changes its epoch or its host, or starts.
     */
    private final TreeMap<UUID, Reported>  reported     = new TreeMap<>();
    /**
     * By region whose backup, as it was fetched, lacks it: the epoch at which it was found to. An entry of an epoch that
     * is over says nothing.
     */
    private final TreeMap<UUID, Long>      lacking      = new TreeMap<>();
    private final TreeMap<UUID, Said>      said         = new TreeMap<>();
    /** What was last said as an error, of those that a region waits for and that need more than time. */
    private final TreeMap<UUID, Said>      saidAsError  = new TreeMap<>();
    private final int                      messageLimit;
    private final Set<Rule>                leftOut;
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
        this(self, limit, DirectBackups.ONE_CALL);
    }

    /** @param messageLimit how long a message may be; only a test sets it */
    RegionHandovers(Digest self, int limit, int messageLimit) {
        this(self, limit, messageLimit, Set.of());
    }

    RegionHandovers(Digest self, int limit, int messageLimit, Set<Rule> leftOut) {
        this.leftOut = Set.copyOf(leftOut);
        this.self = Objects.requireNonNull(self, "self");
        this.limit = limit;
        this.messageLimit = messageLimit;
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
                if (held.fault == null) { // what a faulted one owes came off when it faulted
                    held.owed.forEach(this::uncount);
                }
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
                                     .flatMap(backup -> backup.region(region.id, region.epoch)
                                                              .map(state -> new Base(confirmed.get(), region.epoch,
                                                                                     numbers(state), state.handovers(),
                                                                                     backup.bases())))
                                     .orElse(null);
            }
        }
        // A stopped region has no host, and keeps its epoch.
        reported.entrySet()
                .removeIf(e -> !hosted.contains(e.getKey())
                               || maps.placement().hosting(e.getKey()).orElseThrow().epoch() != e.getValue().epoch());
        // Parts of a report whose reporter has gone to another epoch never become one. A report that is whole stays.
        for (var come : reported.values()) {
            come.from()
                .entrySet()
                .removeIf(e -> !e.getValue().complete()
                               && maps.placement().hosting(e.getKey()).orElseThrow().epoch() != e.getValue().fromEpoch);
        }
        // A report that no longer counts goes, and is made anew where one is wanted. A region of this node's that gets
        // another epoch has been dropped above: it does not get one and stay.
        frozen.entrySet().removeIf(e -> {
            var to = e.getKey().to();
            return !regions.containsKey(e.getKey().from()) || !recovering(to, maps)
                   || maps.placement().hosting(to).orElseThrow().epoch() != e.getValue().epoch();
        });
        var waiting = List.copyOf(early.values());
        early.clear();
        waiting.forEach(s -> take(s, maps));
    }

    /**
     * The regions of this node's that wait for a kept backup and have no lists yet get them from that backup, where the
     * caller has it: the numbers of the residents and the lists, as the backup has the region at the epoch that it had
     * then. A backup that lacks the region gives nothing here, and {@link RegionStates#faults} reports it. What such a
     * region owes counts against the limit at once, and nobody asks the limit whether it may. The residents' states are
     * held here until the start. To be called after {@link #applied}, and again when a backup has been fetched.
     *
     * @param fetched   the backups of other runs that the node has
     * @param stopAsked the regions whose stop the node has asked for and has not read the log's answer to
     *                  ({@link RegionRecovery#asked}): such a region is not restored, and so not started
     * @return the regions that this call restored
     */
    public List<UUID> restore(OwnershipMaps maps, Function<BaseName, Optional<Backup>> fetched, Set<UUID> stopAsked) {
        var restored = new ArrayList<UUID>();
        if (!maps.ownership().isCurrent(self, run)) {
            return restored;
        }
        for (var id : maps.placement().hostedBy(self, run)) {
            var hosting = maps.placement().hosting(id).orElseThrow();
            var wait = hosting.awaited();
            if (regions.containsKey(id) || stopAsked.contains(id) && !leftOut.contains(Rule.WAITS_FOR_THE_ANSWER_TO_A_STOP)
                || wait == null || !wait.held()) {
                continue;
            }
            var name = new BaseName(wait.from(), wait.run(), wait.backup());
            fetched.apply(name).ifPresent(backup -> backup.region(id, wait.epoch()).ifPresentOrElse(state -> {
                regions.put(id, restoredFrom(id, hosting.epoch(), name, state, backup.bases()));
                restored.add(id);
            }, () -> lacking.put(id, hosting.epoch())));
        }
        return restored;
    }

    private Region restoredFrom(UUID id, long epoch, BaseName name, RegionState state, Map<UUID, BaseName> bases) {
        var region = new Region(id, epoch);
        var records = state.handovers();
        region.numbers.putAll(numbers(state));
        region.owed.putAll(records.owed());
        region.accepted.putAll(records.accepted());
        region.got.putAll(records.got());
        region.given.putAll(records.given());
        region.died.addAll(records.died());
        region.base = new Base(name, state.epoch(), numbers(state), records, bases);
        region.restored = state.entities();
        records.owed()
               .forEach((crossing, owed) -> owedBytes.merge(owed.to(), (long) OwnershipCodec.sizeOf(crossing, owed),
                                                            Long::sum));
        return region;
    }

    /**
     * Whether a restored region has a report of every region that owes it one (RDR-027, "B. Reconcile on takeover").
     * Every region that the maps place owes one, except the region itself, those that had no confirmed backup when it was
     * taken over, and a stopped one whose base by the maps is the one that the region's own backup names for it: whoever
     * made that backup had read by then which backup of the stopped region is the last, and an entity goes on from a
     * region only once a confirmed backup has it, so nothing has gone on by way of it since. Where the backup names none,
     * or another, the report is waited for, which for a stopped region lasts until an operator starts it again. A region
     * with a fault may not start, whatever is in.
     *
     * @param reported whether a report of that region for this takeover is in
     */
    boolean mayStart(UUID region, OwnershipMaps maps, Predicate<UUID> reported) {
        var held = waiting(region, maps);
        return held != null && held.fault == null
               && (leftOut.contains(Rule.WAITS_FOR_ALL_REPORTS) || unheard(held, maps, reported).isEmpty());
    }

    /**
     * The region if it is restored here and waits to be started, also by these maps; else null. {@link #applied} drops
     * one that is stopped or of another epoch, and maps that are newer than the ones it was last told of can have done
     * either since.
     */
    private Region waiting(UUID region, OwnershipMaps maps) {
        var held = regions.get(region);
        if (held == null || held.restored == null) {
            return null;
        }
        var hosting = maps.placement().hosting(region).orElseThrow();
        return hosting.epoch() != held.epoch || hosting.isStopped() ? null : held;
    }

    /** The regions that owe the region a report, and have not. */
    private List<UUID> unheard(Region held, OwnershipMaps maps, Predicate<UUID> reported) {
        var without = maps.placement().hosting(held.id).orElseThrow().awaited().without();
        return maps.placement()
                   .entries()
                   .stream()
                   .map(PlacementEntry::bubble)
                   .filter(other -> !other.equals(held.id) && !without.contains(other) && !excused(held, other, maps)
                                    && !reported.test(other))
                   .toList();
    }

    /**
     * On whom a region waits that is restored here and not started: the regions whose whole report is not here, each with
     * what this node knows of why. Empty for any other region, and for one that these maps have stopped or given another
     * epoch since {@link #applied} was last told of them.
     * <p>
     * That a region will not report is known only on the node that hosts it ({@link Cause}): elsewhere it is one that
     * has not been heard from.
     *
     * @param maps the node's, after {@link #applied}
     */
    public List<MissingReport> missingReports(UUID region, OwnershipMaps maps) {
        var held = waiting(region, maps);
        if (held == null) {
            return List.of();
        }
        return unheard(held, maps, whole(region)::containsKey).stream()
                                                             .map(other -> new MissingReport(other,
                                                                                             why(other, held, maps)))
                                                             .toList();
    }

    /** Why the report of the region for the other is not here. */
    private Cause why(UUID region, Region to, OwnershipMaps maps) {
        if (stopped(region, maps)) {
            return Cause.STOPPED;
        }
        if (Long.valueOf(maps.placement().hosting(region).orElseThrow().epoch()).equals(lacking.get(region))) {
            return Cause.LACKED_BY_ITS_BACKUP;
        }
        var made = frozen.get(new Reporting(region, to.id));
        return made != null && made.parts().isEmpty() ? Cause.TOO_BIG_TO_REPORT : Cause.NOT_HEARD;
    }

    /**
     * Says on whom a region waits, once each time that changes. To wait for reports that have only not come is what
     * follows every takeover, so it is no error; one that is stopped, or will not report, is. A wait for the others that
     * goes on too long is for the node to report, which has a clock.
     */
    private void say(UUID region, OwnershipMaps maps) {
        var missing = missingReports(region, maps);
        if (missing.isEmpty()) {
            return;
        }
        var epoch = regions.get(region).epoch;
        var all = new Said(epoch, missing);
        if (!all.equals(said.put(region, all))) {
            log.debug("The region {} of {} cannot start yet: it waits for the reports of {}", region, self, missing);
        }
        var stuck = new Said(epoch, missing.stream().filter(m -> m.cause() != Cause.NOT_HEARD).toList());
        if (!stuck.equals(saidAsError.put(region, stuck)) && !stuck.missing().isEmpty()) {
            log.error("The region {} of {} cannot start: it waits for the reports of {}, which time alone will not bring",
                      region, self, stuck.missing());
        }
    }

    private boolean excused(Region region, UUID other, OwnershipMaps maps) {
        var known = region.base.bases().get(other);
        return stopped(other, maps)
               && (leftOut.contains(Rule.EXCUSES_ONLY_WHOSE_LAST_BACKUP_WAS_KNOWN)
                   || known != null && maps.base(other).map(base -> base.backup().equals(known)).orElse(false));
    }

    /**
     * Whether a restored region may be started: a whole report is here from every region that owes it one. False also for
     * one that these maps have stopped or given another epoch since {@link #applied} was last told of them.
     *
     * @param maps the node's, after {@link #applied}
     */
    public boolean mayStart(UUID region, OwnershipMaps maps) {
        var may = mayStart(region, maps, whole(region)::containsKey);
        if (!may) {
            say(region, maps);
        }
        return may;
    }

    /** The reports for the region of which all parts are here, by the region that reports. */
    private SortedMap<UUID, Collected> whole(UUID region) {
        var whole = new TreeMap<UUID, Collected>();
        var come = reported.get(region);
        if (come != null) {
            come.from().forEach((from, collected) -> {
                if (collected.complete()) {
                    whole.put(from, collected);
                }
            });
        }
        return whole;
    }

    /**
     * The last step of the start of a restored region (RDR-027, "B. Reconcile on takeover"). All reports are looked at
     * before anything is changed: one that names an entity as missing, of a handover that the region's backup does not
     * owe either, is a fault in the code ({@link #faults}), and the region stays as it was. Otherwise a resident that any
     * report has under a higher number is taken out; what a report has confirmed is owed no more; what a report has as
     * there, or removed, and the backup does not owe, is owed to the reporter as the report has it; what the backup owes
     * already it goes on owing with its own state; and the slots of the new epoch begin at one. Then the region runs. The
     * caller puts the residents into its store and tells {@link RegionStates#started}, under the one lock. They replace
     * what its store has of the region, which they do not add to: what is left there from an earlier time that the node
     * had the region is not in its lists, and {@link #annotate} throws for it.
     * <p>
     * That a resident goes out on what <i>any</i> report has accepted, and not only on the arrivals that came from this
     * region, is a guard that peers which keep to the rules do not need. An entity that another region has accepted since
     * the backup left this region for some region Q after it. Q forgets that arrival only once a confirmed backup of this
     * region no longer has the entity, which this one still has, so Q remembers it and reports it. Q's report is done
     * without only if Q is stopped and its last confirmed backup is the one that this region's backup names. That one is
     * older than Q's arrival of the entity, so that no confirmed backup of Q's has it: it did not go on from Q, and no
     * other region has accepted it.
     *
     * @param maps the node's, after {@link #applied}
     * @return who is in the region, or empty for a fault
     * @throws IllegalStateException the region may not start
     */
    public Optional<List<RegionState.Resident>> start(UUID region, OwnershipMaps maps) {
        var held = regions.get(region);
        if (!mayStart(region, maps)) {
            var why = held != null && held.restored != null && waiting(region, maps) == null
                      ? ": these maps have stopped it or given it another epoch since applied() was told of them"
                      : held == null || held.fault == null ? "" : ": " + held.fault;
            throw new IllegalStateException("the region " + region + " may not start on " + self + why);
        }
        var reports = List.copyOf(whole(region).entrySet());
        for (var report : reports) {
            for (var part : report.getValue().got.values()) {
                for (var arrived : part.arrivals()) {
                    if (!arrived.confirmed() && arrived.state() == null && !arrived.dead()
                        && !held.owed.containsKey(arrived.crossing())) {
                        held.fault = new RecoveryFault.Contradiction(region, held.epoch, report.getKey(),
                                                                     arrived.crossing());
                        log.error("Fault: the region {} does not start: {} got {} from it, which is missing there, "
                                  + "and the backup of {} does not owe it", region, report.getKey(),
                                  arrived.crossing(), region);
                        held.owed.forEach(this::uncount); // it never runs, so what it owes is never sent
                        return Optional.empty();
                    }
                }
            }
        }
        var later = new TreeMap<String, Long>();
        reports.forEach(report -> report.getValue().got.values()
                                                       .forEach(part -> part.accepted()
                                                                            .forEach(c -> later.merge(c.entityId(),
                                                                                                      c.number(),
                                                                                                      Math::max))));
        var residents = held.restored.stream()
                                     .filter(e -> later.getOrDefault(e.entityId(), 0L) <= e.version())
                                     .toList();
        held.numbers.entrySet().removeIf(e -> later.getOrDefault(e.getKey(), 0L) > e.getValue());
        for (var report : reports) {
            for (var part : report.getValue().got.values()) {
                for (var arrived : part.arrivals()) {
                    var crossing = arrived.crossing();
                    if (arrived.confirmed()) {
                        if (held.owed.containsKey(crossing)) {
                            settled(held, crossing);
                        }
                    } else if (!held.owed.containsKey(crossing) && !leftOut.contains(Rule.OWES_WHAT_IS_REPORTED)) {
                        var owed = new HandoverRecords.Owed(report.getKey(), 0, arrived.state(), arrived.dead());
                        held.owed.put(crossing, owed);
                        owedBytes.merge(owed.to(), (long) OwnershipCodec.sizeOf(crossing, owed), Long::sum);
                    }
                }
            }
        }
        held.given.clear();
        for (var entry : held.owed.entrySet()) {
            var was = entry.getValue();
            var now = new HandoverRecords.Owed(was.to(), held.given.merge(was.to(), 1L, Long::sum), was.state(),
                                               was.dead());
            owedBytes.merge(was.to(), (long) OwnershipCodec.sizeOf(entry.getKey(), now)
                                      - OwnershipCodec.sizeOf(entry.getKey(), was), Long::sum);
            entry.setValue(now);
        }
        reported.remove(region);
        held.restored = null;
        held.started = true;
        return Optional.of(residents);
    }

    /** The region was taken over with a kept backup, and the maps still show it waiting: it wants reports. */
    private static boolean recovering(UUID region, OwnershipMaps maps) {
        return maps.placement()
                   .hosting(region)
                   .map(Hosting::awaited)
                   .filter(Hosting.Wait::held)
                   .isPresent();
    }

    /**
     * The reports of the regions here, for each region that was taken over, to be sent again from time to time until the
     * maps show its arrival. Each is made once for a takeover and an epoch of the reporting region, and handed out again
     * as it was, its parts and their division included: parts of two that were made at different times don't make one,
     * because an entity can have come in between. This node has read the takeover when it makes one, so nothing that it
     * accepts afterwards can come from the host that failed. A region that was itself taken over reports from its backup
     * as soon as it is restored, so that two such regions do not wait for each other.
     *
     * @param stateOf the state of a resident of a region that runs here, from the caller's store, under the one lock
     */
    public List<Backups.Send> reports(OwnershipMaps maps, BiFunction<UUID, String, EntityState> stateOf) {
        var takenOver = maps.placement().entries().stream().filter(e -> recovering(e.bubble(), maps)).toList();
        var byNode = new TreeMap<Digest, List<Report>>(OwnershipMap.NODE_ORDER);
        for (var region : regions.values()) {
            if (region.restored == null && region.base == null && !runs(region, maps)) {
                continue;
            }
            for (var to : takenOver) {
                if (!to.bubble().equals(region.id)) {
                    byNode.computeIfAbsent(to.node(), n -> new ArrayList<>())
                          .addAll(report(region, to.bubble(), maps, stateOf));
                }
            }
        }
        var sends = new ArrayList<Backups.Send>();
        var room = room(new Reports(List.of()));
        byNode.forEach((node, parts) -> {
            for (var some : pack(parts, OwnershipCodec::sizeOf, room, room,
                                 part -> log.error("A part of a report is too big to send: {} for {}", part.from(),
                                                   part.to()))) {
                if (!some.isEmpty()) {
                    sends.add(new Backups.Send(node, new Reports(some)));
                }
            }
        });
        return sends;
    }

    private List<Report> report(Region region, UUID to, OwnershipMaps maps,
                                BiFunction<UUID, String, EntityState> stateOf) {
        var epoch = maps.placement().hosting(to).orElseThrow().epoch();
        var key = new Reporting(region.id, to);
        var made = frozen.get(key);
        if (made == null) {
            var arrivals = region.accepted.entrySet()
                                          .stream()
                                          .filter(e -> e.getValue().from().equals(to))
                                          .map(e -> arrived(region, e.getKey(), stateOf))
                                          .toList();
            made = new Frozen(epoch, parts(new Report(region.id, run, region.epoch, to, epoch, 0, 1,
                                                                    arrivals,
                                                                    new TreeSet<>(region.accepted.keySet()))));
            frozen.put(key, made);
        }
        return made.parts();
    }

    private static Report.Arrived arrived(Region region, Crossing crossing,
                                          BiFunction<UUID, String, EntityState> stateOf) {
        if (region.base != null && region.base.records().accepted().containsKey(crossing)) {
            return new Report.Arrived(crossing, true, null, false);
        }
        // Not a resident under this number: it was removed here, or came dead, and if neither it is missing.
        var id = crossing.entityId();
        if (!Long.valueOf(crossing.number()).equals(region.numbers.get(id))) {
            return new Report.Arrived(crossing, false, null, region.died.contains(id));
        }
        // A region that is restored and not started gets nothing, so all that it accepted is in its base.
        var state = stateOf.apply(region.id, id);
        if (state == null) {
            throw new IllegalStateException(id + " is in the lists of " + region.id + " and not in its store");
        }
        return new Report.Arrived(crossing, false, state, false);
    }

    /** The report in as many parts as its size asks for, or none if one thing of it is too big for a message. */
    private List<Report> parts(Report whole) {
        var items = new ArrayList<Object>(whole.arrivals());
        items.addAll(whole.accepted());
        var bare = new Report(whole.from(), whole.run(), whole.fromEpoch(), whole.to(), whole.epoch(), 0, 1, List.of(),
                              new TreeSet<>());
        var tooBig = new ArrayList<Object>();
        var room = room(new Reports(List.of())) - OwnershipCodec.sizeOf(bare) - SLACK;
        var packed = pack(items, item -> item instanceof Report.Arrived arrived ? OwnershipCodec.sizeOf(arrived)
                                                                                : OwnershipCodec.sizeOfAccepted((Crossing) item),
                          room, room, tooBig::add);
        if (!tooBig.isEmpty()) {
            log.error("Fault in the code: the report of {} for {} cannot be sent, {} is too big for a message. Both wait "
                      + "until one of them is taken over, which makes the report anew", whole.from(), whole.to(),
                      tooBig.getFirst());
            return List.of();
        }
        if (packed.size() > Report.MAX_PARTS) {
            log.error("Fault: the report of {} for {} would take {} parts, more than {}, and is not sent. Both wait "
                      + "until one of them is taken over, which makes the report anew", whole.from(), whole.to(),
                      packed.size(), Report.MAX_PARTS);
            return List.of();
        }
        var parts = new ArrayList<Report>();
        for (var some : packed) {
            parts.add(new Report(whole.from(), whole.run(), whole.fromEpoch(), whole.to(), whole.epoch(), parts.size(),
                                 packed.size(),
                                 some.stream()
                                     .filter(Report.Arrived.class::isInstance)
                                     .map(Report.Arrived.class::cast)
                                     .toList(),
                                 some.stream()
                                     .filter(Crossing.class::isInstance)
                                     .map(Crossing.class::cast)
                                     .collect(Collectors.toCollection(TreeSet::new))));
        }
        return parts;
    }

    /** What a message of this kind has room for. */
    private int room(NodeMessage empty) {
        return messageLimit - OwnershipCodec.sizeOfMessage(empty) - SLACK;
    }

    /**
     * The items in order, in groups that each fit: the first in {@code first}, which may leave it empty, the others in
     * {@code room}. One that is bigger than the room is left out. There is always a first group.
     */
    private static <T> List<List<T>> pack(List<T> items, ToIntFunction<T> size, int first, int room,
                                          Consumer<T> tooBig) {
        var packed = new ArrayList<List<T>>();
        packed.add(new ArrayList<>());
        var free = first;
        for (var item : items) {
            var bytes = size.applyAsInt(item);
            if (bytes > room) {
                tooBig.accept(item);
                continue;
            }
            if (bytes > free) {
                packed.add(new ArrayList<>());
                free = room;
            }
            packed.getLast().add(item);
            free -= bytes;
        }
        return packed;
    }

    /**
     * Reports came in, or parts of them. One counts only for a region that this node hosts by these maps and that has not
     * started, restored here or not, under its present epoch, and from the host that the reporting region has by these
     * maps, at the epoch and in the run that they have for it; anything else is dropped, and the reporter sends it again.
     * A report that is whole stays, whatever becomes of its reporter.
     *
     * @param from the sender, from its TLS identity
     */
    public void take(Digest from, Reports reports, OwnershipMaps maps) {
        var hosted = maps.ownership().isCurrent(self, run) ? maps.placement().hostedBy(self, run) : List.<UUID>of();
        for (var report : reports.reports()) {
            var to = report.to();
            var held = regions.get(to);
            // One with lists and nothing restored was never taken over, or has started.
            if (!hosted.contains(to) || held != null && held.restored == null || report.from().equals(to)
                || maps.placement().hosting(to).orElseThrow().epoch() != report.epoch()) {
                continue;
            }
            var source = maps.placement().get(report.from());
            if (source.isEmpty() || !source.get().node().equals(from)
                || maps.placement()
                       .hosting(report.from())
                       .filter(h -> h.epoch() == report.fromEpoch() && h.isOf(report.run()))
                       .isEmpty()) {
                continue;
            }
            if (report.parts() > Report.MAX_PARTS) {
                log.error("Fault: a report of {} for {} from {} claims {} parts, more than {}: it is dropped",
                          report.from(), to, from, report.parts(), Report.MAX_PARTS);
                continue;
            }
            // What is not whole and of an earlier epoch of the reporter went when applied() read of the new one.
            var collected = reported.computeIfAbsent(to, t -> new Reported(report.epoch(), new TreeMap<>()))
                                    .from()
                                    .computeIfAbsent(report.from(), f -> new Collected(report));
            if (!collected.complete() && collected.parts == report.parts()) {
                collected.got.putIfAbsent(report.part(), report);
            }
        }
    }

    /** Whether there are lists of the region here: it was never without a backup, or it has been restored. */
    public boolean hasLists(UUID region) {
        return regions.containsKey(region);
    }

    /** The regions of which a report, or a part of one, is held for this region. */
    Set<UUID> reportersHeld(UUID region) {
        var come = reported.get(region);
        return come == null ? Set.of() : Set.copyOf(come.from().keySet());
    }

    /** The regions for which a report of this region is kept, as it was made. */
    Set<UUID> reportsKept(UUID from) {
        return frozen.keySet()
                     .stream()
                     .filter(k -> k.from().equals(from))
                     .map(Reporting::to)
                     .collect(Collectors.toSet());
    }

    /** The restored regions that will not be started, and why. */
    public List<RecoveryFault.Contradiction> faults() {
        return regions.values().stream().map(r -> r.fault).filter(Objects::nonNull).toList();
    }

    private static Map<String, Long> numbers(RegionState state) {
        var numbers = new TreeMap<String, Long>();
        state.entities().forEach(e -> numbers.put(e.entityId(), e.version()));
        return numbers;
    }

    /**
     * Whether the region runs here. Only then are entities born, handed over and accepted in it. One that has never had a
     * confirmed backup does not run until its arrival is applied. One that was taken over with a backup runs from its
     * start here, and not before.
     */
    public boolean runs(UUID region, OwnershipMaps maps) {
        var held = regions.get(region);
        return held != null && runs(held, maps);
    }

    private static boolean runs(Region region, OwnershipMaps maps) {
        return region.restored == null
               && maps.placement()
                      .hosting(region.id)
                      .map(hosting -> hosting.epoch() == region.epoch
                                      && (region.started ? !hosting.isStopped() : RegionStates.mayRun(hosting)))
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
     * <p>
     * The caller's contract is an id that was newly minted ({@link CreatedEntities#create}) and was never used for another
     * entity. The node refuses one that it still knows of: of a resident of any of its regions, of one that a region
     * still owes, or of one whose death a region keeps. An id that all have forgotten, or that another node has, it cannot
     * catch, and the rule for which summary counts holds only if the id is never used again.
     *
     * @throws IllegalStateException the region does not run, or a region here knows of the id
     */
    public void born(UUID region, String entityId, OwnershipMaps maps) {
        var held = running(region, maps);
        EntityIdentifiers.requireFits(EntityIds.require(entityId));
        if (regions.values().stream().anyMatch(r -> knows(r, entityId))) {
            throw new IllegalStateException(entityId + " is known on " + self + " already");
        }
        held.numbers.put(entityId, 0L);
    }

    /** It is a resident of the region, or owed by it, or has died in it. */
    private static boolean knows(Region region, String entityId) {
        var owed = region.owed.ceilingKey(new Crossing(entityId, 1));
        return region.numbers.containsKey(entityId) || region.died.contains(entityId)
               || owed != null && owed.entityId().equals(entityId);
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
                forgetWhatLeft(held, entityId);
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
     * A target whose host's run is over in these maps is refused, so that the entity stays where it is seen, and not in a
     * list. Before the maps have that, it goes. What is owed already stays owed, and goes to the host that a takeover
     * gives the region.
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
        var targetRun = target.get().run().run();
        if (targetRun.isPresent()
            && maps.ownership().isClosed(maps.placement().get(to).orElseThrow().node(), targetRun.getAsLong())) {
            return Optional.of(Refused.TARGET_HOST_GONE);
        }
        if (maps.base(to).isEmpty()) {
            return Optional.of(Refused.TARGET_WITHOUT_BACKUP);
        }
        if (number != 0 && (held.base == null || !number.equals(held.base.numbers().get(entityId)))
            && !leftOut.contains(Rule.WAITS_UNTIL_CONFIRMED)) {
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
        forgetWhatLeft(held, entityId);
        return new Departure(handover(held, crossing, owed), null);
    }

    /** Does nothing, unless a test leaves out that the arrivals of an entity are remembered after it has gone. */
    private void forgetWhatLeft(Region region, String entityId) {
        if (leftOut.contains(Rule.REMEMBERS_WHAT_LEFT)) {
            region.accepted.keySet().removeIf(c -> c.entityId().equals(entityId));
        }
    }

    private static Handover handover(Region region, Crossing crossing, HandoverRecords.Owed owed) {
        return new Handover(region.id, region.epoch, owed.to(), owed.slot(), crossing, owed.state(), owed.dead());
    }

    private void settled(Region region, Crossing crossing) {
        uncount(crossing, region.owed.remove(crossing));
    }

    /** Takes a handover off what the node owes. */
    private void uncount(Crossing crossing, HandoverRecords.Owed owed) {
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
     * All that is owed, to be sent again from time to time: to each node that hosts a target, in as many messages as the
     * size of a message asks for. What is owed to a stopped region is kept, but not sent, and neither is a handover that
     * no message holds.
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
        var sends = new ArrayList<Backups.Send>();
        byNode.forEach((node, handovers) -> {
            var room = room(new Handovers(List.of()));
            for (var some : pack(handovers, OwnershipCodec::sizeOf, room, room,
                                 h -> log.error("What {} owes {} of {} is too big to send", h.from(), h.to(),
                                                h.crossing()))) {
                if (!some.isEmpty()) {
                    sends.add(new Backups.Send(node, new Handovers(some)));
                }
            }
        });
        return sends;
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
        if (source.isEmpty() || !source.get().node().equals(from)) {
            return Outcome.REFUSED;
        }
        var epoch = maps.placement().hosting(handover.from()).orElseThrow().epoch();
        if (handover.epoch() > epoch || handover.epoch() < epoch && !leftOut.contains(Rule.REFUSES_OLD_EPOCHS)) {
            return Outcome.REFUSED;
        }
        var got = got(region, handover.from(), handover.epoch());
        if (got.covers(handover.slot())) {
            return Outcome.KNOWN;
        }
        var crossing = handover.crossing();
        var earlier = region.accepted.get(crossing);
        // An honest repeat under another slot comes from the same region, under a later epoch than the accepted one.
        if (earlier == null ? region.numbers.containsKey(crossing.entityId())
                            : !earlier.from().equals(handover.from()) || earlier.epoch() >= handover.epoch()) {
            return Outcome.CONFLICT;
        }
        region.got.put(handover.from(), got.with(handover.slot()));
        if (earlier != null && !leftOut.contains(Rule.KNOWS_CROSSINGS_AGAIN)) { // under a slot of an earlier epoch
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
     * regions here remember an arrival: to each node that it is for, this node included, in as many messages as the size
     * of a message asks for, cut between summaries. One of them says what is remembered. A pair with nothing to say is
     * left out, unless the receiver has said that it remembers something of the sender's, and so is a summary that no
     * message holds.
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
            // Of a region that was taken over, the base is the old one until its host has confirmed a backup of it.
            if (region.base == null || region.base.epoch() != region.epoch) {
                continue;
            }
            var records = leftOut.contains(Rule.OWES_UNTIL_CONFIRMED) ? region.records() : region.base.records();
            for (var to : partners(region, records, maps)) {
                var target = maps.placement().get(to);
                if (to.equals(region.id) || target.isEmpty() || stopped(to, maps)) {
                    continue;
                }
                var epoch = maps.placement().hosting(to).orElseThrow().epoch();
                summaries.computeIfAbsent(target.get().node(), n -> new ArrayList<>()).add(summary(region, records, to, epoch));
            }
        }
        rememberedBy.clear();
        var nodes = new TreeSet<Digest>(OwnershipMap.NODE_ORDER);
        nodes.addAll(summaries.keySet());
        nodes.addAll(remembered.keySet());
        var sends = new ArrayList<Backups.Send>();
        for (var node : nodes) {
            messages(summaries.getOrDefault(node, List.of()), remembered.getOrDefault(node, new TreeSet<>()))
            .forEach(message -> sends.add(new Backups.Send(node, message)));
        }
        return sends;
    }

    /** What is for one node, as the messages that it goes in: the first says what is remembered. */
    private List<Summaries> messages(List<Summary> summaries, SortedSet<UUID> remembered) {
        var room = room(new Summaries(List.of(), new TreeSet<>()));
        var first = room - (OwnershipCodec.sizeOfMessage(new Summaries(List.of(), remembered))
                            - OwnershipCodec.sizeOfMessage(new Summaries(List.of(), new TreeSet<>())));
        var says = first >= 0;
        if (!says) {
            log.error("What is remembered of {} regions is too much for one message", remembered.size());
        }
        var packed = pack(summaries, OwnershipCodec::sizeOf, says ? first : room, room,
                          s -> log.error("The summary of {} for {} is too big to send", s.from(), s.to()));
        var messages = new ArrayList<Summaries>();
        for (var some : packed) {
            if (messages.isEmpty() && says) {
                messages.add(new Summaries(some, remembered));
            } else if (!some.isEmpty()) {
                messages.add(new Summaries(some, new TreeSet<>(), false));
            }
        }
        return messages;
    }

    /** The regions that the region's base has something to say to, and those of the nodes that ask. */
    private SortedSet<UUID> partners(Region region, HandoverRecords records, OwnershipMaps maps) {
        var partners = new TreeSet<UUID>();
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

    /**
     * @param epoch the present one of {@code to}. Of the arrivals only those from before it are listed: what came under it
     *              is in the slots, and another entity that leaves with the same crossing is not taken for it
     */
    private static Summary summary(Region region, HandoverRecords records, UUID to, long epoch) {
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
            if (a.from().equals(to) && a.epoch() < epoch) {
                accepted.add(crossing);
            }
        });
        return new Summary(region.base.name(), region.id, region.epoch, to, records.given().getOrDefault(to, 0L), slots,
                           owed, records.got().get(to), accepted);
    }

    /**
     * Summaries came in. Each counts once this node has come to the entry that confirms its backup, and also when a later
     * backup of the same run and epoch is confirmed by then: what it says is as true of that one. One that is ahead of the
     * log here waits for it. Of those that wait the first is kept for each pair of regions and sending node: if it were
     * the newest, a node that stays behind the log would never come to the entry of any. The one that waits has no
     * effect, and goes once its backup is confirmed, or its epoch or its run is over; then the next one can wait. All
     * of this holds only if an entity id is never used again (see the class). What a node says that it remembers takes
     * the place of what it said before, so one message has all of it, and the others of that call say nothing of it.
     *
     * @param from the sender, from its TLS identity
     */
    public void take(Digest from, Summaries summaries, OwnershipMaps maps) {
        if (summaries.saysRemembered()) {
            if (summaries.remembered().isEmpty()) {
                rememberedBy.remove(from);
            } else {
                rememberedBy.put(from, summaries.remembered());
            }
        }
        summaries.summaries().stream().filter(s -> s.image().node().equals(from)).forEach(s -> take(s, maps));
    }

    private void take(Summary summary, OwnershipMaps maps) {
        var region = regions.get(summary.to());
        if (region == null || !runs(region, maps)) {
            return;
        }
        var base = maps.base(summary.from());
        if (base.isPresent() && holds(base.get().backup(), summary.image())
            && maps.placement().hosting(summary.from()).orElseThrow().epoch() == summary.epoch()) {
            settle(region, summary);
        } else if (maps.placement().hosting(summary.from()).map(now -> summary.epoch() >= now.epoch()).orElse(false)
                   && mayStillBeConfirmed(summary.image(), maps)) {
            // Only one that can still count waits: none of an epoch that is over, none of a node that the maps do not
            // name, and none of a region that is placed nowhere, of which a sender may name any number. So there is at
            // most one for each node that the maps name and each pair of a placed region and one that runs here.
            early.putIfAbsent(new Place(summary.from(), summary.to(), summary.image().node()), summary);
        }
    }

    /** It is this backup, or a later one of the same run. */
    private static boolean holds(BaseName confirmed, BaseName image) {
        return confirmed.node().equals(image.node()) && confirmed.run() == image.run()
               && confirmed.name().tick() >= image.name().tick();
    }

    private static boolean mayStillBeConfirmed(BaseName image, OwnershipMaps maps) {
        return maps.ownership().nodes().containsKey(image.node())
               && !maps.ownership().isClosed(image.node(), image.run())
               && maps.ownership()
                      .confirmed(image.node(), image.run())
                      .map(last -> last.tick() < image.name().tick())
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
        if (!leftOut.contains(Rule.CLOSES_SLOTS)) {
            var closed = got(region, summary.from(), summary.epoch()).closed(summary.given(), summary.owedSlots());
            if (closed.isEmpty()) {
                region.got.remove(summary.from());
            } else {
                region.got.put(summary.from(), closed);
            }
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
     * A backup that {@link #annotate} has been through: it has the lists of its regions. Only such a one is sent to
     * keepers ({@link DirectBackups#made(Annotated, OwnershipMaps, Collection)}), and only what was sent is confirmed
     * ({@link DirectBackups#confirmation}). Nothing else makes one.
     */
    public static final class Annotated {
        private final Backup backup;

        private Annotated(Backup backup) {
            this.backup = backup;
        }

        public Backup backup() {
            return backup;
        }
    }

    /**
     * The node's backup with what this class has of each of its regions: the number of each resident and the lists.
     *
     * @param backup as {@link RegionStates#backup} made it, from stores that have not changed since
     * @throws IllegalStateException a store and the lists do not agree on who is in a region, or the backup has a region
     *                               of which there are no lists here, or a restored one that has not started
     */
    public Annotated annotate(Backup backup) {
        var annotated = backup.regions().stream().map(state -> {
            var region = regions.get(state.region());
            // Every region of a backup is hosted here, and applied() has lists for each that never had a backup.
            if (region == null || region.epoch != state.epoch()) {
                throw new IllegalStateException(
                "no lists of the region " + state.region() + " at epoch " + state.epoch() + " on " + self
                + ": a backup would say that it owes nothing");
            }
            if (region.restored != null) {
                throw new IllegalStateException(
                "the region " + region.id + " has not started on " + self + ": no backup may have it yet");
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
        return new Annotated(new Backup(backup.node(), backup.run(), backup.name(), annotated, backup.given(),
                                        backup.states(), backup.bases()));
    }

    /** The regions here of which the node has said that it remembers something, until the next summaries go out. */
    SortedSet<UUID> rememberedBy(Digest node) {
        return rememberedBy.getOrDefault(node, new TreeSet<>());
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
        frozen.clear();
        reported.clear();
    }
}
