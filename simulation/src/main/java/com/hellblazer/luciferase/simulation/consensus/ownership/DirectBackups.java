/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.common.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The backups of a direct world (RDR-027, "Direct handover"; RDR-025): those that this node sends, with who has
 * answered for them, and those that it keeps for others. The log holds which backup is confirmed and who keeps it.
 * Like {@link Backups}, which serves a world whose entities go through the log, it sends nothing itself: its methods
 * return what is to be sent.
 * <p>
 * A new backup names two keepers in rendezvous order, passing over one that is silent: one that has left a backup
 * unanswered for two intervals and has answered nothing of this node's in that time. With too few that are not silent,
 * the silent one that was sent something longest ago is named too, so that each is tried again.
 * <p>
 * A keeper is full when {@link #UNCONFIRMED} that it was sent are not confirmed, in whatever runs of its, and whether
 * the log could still take them or not. If one of the two is full, nothing goes while a backup that all its keepers have
 * answered only waits for the log. Else the newest backup that names exactly these two goes again, to those of them that
 * have not answered it or whose answer names a run that is over by the maps; with none of that kind the new one goes all
 * the same. The same backup so serves for the later runs of its keepers, and nothing goes while the only answer that is
 * of no use yet names a run that this node's maps do not have: it is behind the log then.
 * <p>
 * The sender applies this bound: it is on what is sent and not yet confirmed. Of each run of the sender's that its maps
 * have or still name, a keeper that has applied the log as far as the sender has so holds at most, beside those that a
 * base of the maps names, the confirmed backup, {@link #UNCONFIRMED} more, and one for each further member that it was
 * paired with: with n other members, n + 3 for n of two or more, and five with one. An earlier run that the maps still
 * name adds its own to those of the open run. It does not matter how often a keeper starts again or opens a run, nor
 * how far the sender is behind the log. A keeper that is behind the log itself holds in addition those that were
 * confirmed since, about one a second: it drops none before its own maps show a newer one confirmed. Where the log at
 * times had only one other member with an open run, it is one more. n counts every member that there was since the last
 * confirmation. A keeper bounds only what comes of a run that its maps do not have yet.
 * The node holds a copy of each of its own that is not confirmed: with n other members and two keepers wanted all the
 * time, at most n(n + 2) / 2 of them beside the confirmed one; where at times only one was wanted, n(n + 7) / 2.
 * <p>
 * A keeper drops a backup when the log has confirmed a newer one and no base of the maps names it, and all that it has
 * of a closed run when the maps name that run no more. The sender drops its own copy when the log has confirmed a
 * newer one, and all of them when it makes the first backup of another run.
 * <p>
 * Every method, those that only read too, is to be called under the node's log lock, and {@link #applied} from where
 * batches are applied. Nothing here synchronizes.
 */
public final class DirectBackups {

    /** The most bytes of one message that the connections between members take: gRPC's limit unless it is raised. */
    static final int ONE_CALL = 4 * 1024 * 1024;

    /**
     * So many backups that a keeper was sent and that are not confirmed, and it gets a new one only if none of them went
     * to exactly the keepers that the new one names.
     */
    static final int UNCONFIRMED = 4;

    /** A rule of the bound that a test leaves out, to show what it is for. */
    enum Rule {
        /** Where one of the keepers is full, the backup that the two have together is sent again. */
        REPEATS_WHILE_FULL
    }

    /** So many intervals without an answer, and a keeper is silent. */
    private static final int SILENT_AFTER = 2;

    private static final Logger log = LoggerFactory.getLogger(DirectBackups.class);

    /**
     * A backup of this node's run that was sent.
     *
     * @param made     when it was made, on the clock
     * @param sent     the keepers that it was sent to, each with the run that the maps had when it was last sent to it, in
     *                 rendezvous order
     * @param answered those of them that have said that they have it, each with its run then
     */
    private record Own(Backup backup, long made, Map<Digest, Long> sent, Map<Digest, Long> answered) {
    }

    /**
     * What a keeper has not answered.
     *
     * @param run   its run
     * @param since when it was sent the first of what it has answered nothing of
     * @param last  when it was sent something last, a backup sent again included
     */
    private record Unanswered(long run, long since, long last) {
    }

    /**
     * Who is to get a backup now.
     *
     * @param keepers none while nothing can go
     * @param again   the backup that goes to them again, one of them being full; null where they get the new one
     */
    private record Choice(List<Digest> keepers, Own again) {
        private static final Choice NONE = new Choice(List.of(), null);
    }

    private final Digest                                        self;
    private final BackupTimes                                   times;
    private final Clock                                         clock;
    private final Set<Rule>                                     leftOut;
    private final TreeMap<Long, Own>                            own        = new TreeMap<>();
    private final Map<Digest, Unanswered>                       unanswered = new HashMap<>();
    /** What this node keeps, by node, run and tick. */
    private final Map<Digest, Map<Long, TreeMap<Long, Backup>>> kept       = new HashMap<>();
    private       SubmitRule.Confirmed                          confirmed  = SubmitRule.Confirmed.NOTHING;
    /** The last backup of the run that {@link #made} took, sent or not. */
    private       Backup                                        last;
    /** The keepers that the newest backup that was sent went to, each in the run that the maps had then. */
    private       Map<Digest, Long>                             sentTo     = Map.of();
    private       Long                                          run;
    private       Long                                          lastMade;
    private       BackupName                                    tooBig;

    public DirectBackups(Digest self, BackupTimes times, Clock clock) {
        this(self, times, clock, Set.of());
    }

    DirectBackups(Digest self, BackupTimes times, Clock clock, Set<Rule> leftOut) {
        this.self = Objects.requireNonNull(self, "self");
        this.times = Objects.requireNonNull(times, "times");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.leftOut = Set.copyOf(leftOut);
    }

    // The node's own backups.

    /**
     * Whether it is time for the next backup of this run: after the interval, and at once when a keeper of the newest
     * one that was sent has left the view or the run that it was sent to, or when more keepers can be named than that
     * one had, if a new backup can be sent then: one that would be sent again waits for the interval.
     */
    public boolean due(long run, OwnershipMaps maps, Collection<Digest> view) {
        if (this.run == null || this.run != run || lastMade == null
            || clock.nanoTime() - lastMade >= times.interval().toNanos()) {
            return true;
        }
        if (tooBig != null) {
            return false;
        }
        var choice = choose(maps, view);
        var next = choice.again() == null ? choice.keepers() : List.<Digest>of();
        var gone = sentTo.entrySet()
                         .stream()
                         .anyMatch(k -> !view.contains(k.getKey()) || !maps.ownership()
                                                                           .isCurrent(k.getKey(), k.getValue()));
        return gone && !next.isEmpty() || next.size() > sentTo.size();
    }

    /**
     * This is the node's new backup, with its lists. It is sent to its keepers ({@link #made(Backup, OwnershipMaps,
     * Collection)} says how).
     */
    public List<Backups.Send> made(RegionHandovers.Annotated backup, OwnershipMaps maps, Collection<Digest> view) {
        return made(backup.backup(), maps, view);
    }

    /**
     * This is the node's new backup. It is sent to as many keepers as the log asks a confirmation for, or to none while
     * the view does not have so many, since the log would not take it, or while it is too large for one call. Where one
     * of the keepers is full and the two have a backup together, it is that one which is returned, for those of them that
     * have not answered it in a run that could still count; and while only the log is awaited, nothing is. Nothing is
     * done with a backup of a run that is over by these maps.
     * <p>
     * Within a run the tick has to rise. A keeper's answer is counted for the backup that this class has under its tick,
     * and the arrivals that rest on a backup, like what the log and the other nodes are told of it from then on, go by
     * the tick. So another backup under a tick that is not above the last one given is refused, with an exception and
     * nothing changed: a caller whose tick stands still hears of it. The last one may be given again, and is sent again.
     *
     * @throws IllegalArgumentException for a backup of another node, and for one whose tick is not above that of the
     *                                  last one given in this run, unless it is that one
     */
    List<Backups.Send> made(Backup backup, OwnershipMaps maps, Collection<Digest> view) {
        if (!backup.node().equals(self)) {
            throw new IllegalArgumentException("a backup of another node: " + backup.node());
        }
        if (maps.ownership().isClosed(self, backup.run())) {
            return List.of();
        }
        is(backup.run());
        if (last != null && backup.name().tick() <= last.name().tick() && !backup.equals(last)) {
            throw new IllegalArgumentException(
            "a backup under tick " + backup.name().tick() + ", which is not above that of the last one, "
            + last.name().tick());
        }
        last = backup;
        long now = clock.nanoTime();
        lastMade = now;
        measure(backup);
        var choice = choose(maps, view);
        if (choice.keepers().isEmpty()) {
            return List.of();
        }
        if (choice.again() != null) {
            sentTo = runs(choice.keepers(), maps);
            return repeat(choice.again(), maps, now);
        }
        if (tooBig != null) {
            return List.of();
        }
        sentTo = runs(choice.keepers(), maps);
        own.put(backup.name().tick(), new Own(backup, now, new LinkedHashMap<>(sentTo), new HashMap<>()));
        sentTo.forEach((keeper, keeperRun) -> awaits(keeper, keeperRun, now));
        return choice.keepers().stream().map(k -> new Backups.Send(k, backup)).toList();
    }

    /** The keepers, each with the run that the maps have open, in the order given. */
    private static Map<Digest, Long> runs(List<Digest> keepers, OwnershipMaps maps) {
        return keepers.stream()
                      .collect(Collectors.toMap(Function.identity(),
                                                k -> maps.ownership().node(k).orElseThrow().run(), (a, b) -> a,
                                                LinkedHashMap::new));
    }

    private void measure(Backup backup) {
        int size = OwnershipCodec.sizeOfAnswer(backup);
        tooBig = size > ONE_CALL ? backup.name() : null;
        if (tooBig != null) {
            log.warn("A message that answers with backup {} of {} has {} bytes, and one call takes {}: it is not sent",
                     tooBig, self, size, ONE_CALL);
        }
    }

    /** The newest backup, if it is too large for one call: it is not sent, so the keepers have none so new. */
    public Optional<BackupName> tooBig() {
        return Optional.ofNullable(tooBig);
    }

    /**
     * Who is to get a backup: as many as the maps ask for, of the other members of the view with an open run that are
     * no padding members, whether they are full or not. Where one of them is full, it is nobody while only the log is
     * awaited for a backup that all its keepers have answered, and else the newest that they have together goes
     * again, if they have one.
     */
    private Choice choose(OwnershipMaps maps, Collection<Digest> view) {
        int wanted = Math.toIntExact(maps.keepersWanted(self));
        var eligible = Backups.ranked(self, view)
                              .stream()
                              .filter(m -> maps.ownership()
                                               .node(m)
                                               .filter(n -> !n.padding() && maps.ownership().isCurrent(m, n.run()))
                                               .isPresent())
                              .toList();
        if (wanted == 0 || eligible.size() < wanted) {
            return Choice.NONE;
        }
        var keepers = pick(eligible, wanted, maps);
        if (keepers.stream().allMatch(k -> outstanding(k, maps) < UNCONFIRMED)) {
            return new Choice(keepers, null);
        }
        if (awaitsTheLog(maps)) {
            return Choice.NONE;
        }
        return new Choice(keepers, together(keepers, maps).orElse(null));
    }

    /** The newest backup that names exactly these, in whatever runs of theirs. */
    private Optional<Own> together(List<Digest> keepers, OwnershipMaps maps) {
        var named = Set.copyOf(keepers);
        return own.tailMap(confirmedTick(maps), false)
                  .descendingMap()
                  .values()
                  .stream()
                  .filter(b -> b.sent().keySet().equals(named))
                  .findFirst();
    }

    /**
     * Of these, in rendezvous order, the first that are not silent; if there are not so many, all of those and then the
     * silent ones that were sent something longest ago.
     */
    private List<Digest> pick(List<Digest> from, int wanted, OwnershipMaps maps) {
        var answering = from.stream().filter(k -> !silent(k, maps)).toList();
        if (answering.size() >= wanted) {
            return answering.subList(0, wanted);
        }
        long now = clock.nanoTime();
        var tried = from.stream()
                        .filter(k -> !answering.contains(k))
                        .sorted(Comparator.comparingLong((Digest k) -> now - unanswered.get(k).last()).reversed());
        return Stream.concat(answering.stream(), tried).limit(wanted).toList();
    }

    private void awaits(Digest keeper, long keeperRun, long now) {
        unanswered.merge(keeper, new Unanswered(keeperRun, now, now),
                         (was, is) -> was.run() == is.run() ? new Unanswered(is.run(), was.since(), is.last()) : is);
    }

    /** Whether the keeper has left what it was sent unanswered for so long that a new backup passes over it. */
    boolean silent(Digest keeper, OwnershipMaps maps) {
        var since = unanswered.get(keeper);
        return since != null && maps.ownership().isCurrent(keeper, since.run())
               && clock.nanoTime() - since.since() >= times.interval().multipliedBy(SILENT_AFTER).toNanos();
    }

    private long confirmedTick(OwnershipMaps maps) {
        return maps.ownership().confirmed(self, run).map(BackupName::tick).orElse(Long.MIN_VALUE);
    }

    /** Whether the log would take the backup now, with the keepers that it names. */
    private boolean couldBeConfirmed(Own backup, OwnershipMaps maps) {
        var runs = new HashMap<>(backup.sent());
        runs.putAll(backup.answered());
        return maps.refusalOfKeepers(self, new Keepers(runs)).isEmpty();
    }

    /** How many backups that the log has not confirmed the keeper was sent, in whatever runs of its. */
    int outstanding(Digest keeper, OwnershipMaps maps) {
        if (run == null) {
            return 0;
        }
        return (int) own.tailMap(confirmedTick(maps), false)
                        .values()
                        .stream()
                        .filter(b -> b.sent().containsKey(keeper))
                        .count();
    }

    /** Whether the backup to be confirmed is newer than the log's and the log would take it. */
    private boolean awaitsTheLog(OwnershipMaps maps) {
        return confirmed.name() != null && confirmed.name().tick() > confirmedTick(maps)
               && maps.refusalOfKeepers(self, confirmed.keepers()).isEmpty();
    }

    /**
     * The backup again, to those of its keepers that have not answered it, or that answered it in a run that is over by
     * these maps. An answer in a run that they do not have yet counts: this node is behind the log then.
     */
    private List<Backups.Send> repeat(Own backup, OwnershipMaps maps, long now) {
        if (leftOut.contains(Rule.REPEATS_WHILE_FULL)) {
            return List.of();
        }
        var sends = new ArrayList<Backups.Send>();
        backup.answered().entrySet().removeIf(a -> maps.ownership().isClosed(a.getKey(), a.getValue()));
        backup.sent().replaceAll((keeper, was) -> maps.ownership().node(keeper).orElseThrow().run());
        backup.sent().forEach((keeper, keeperRun) -> {
            if (!backup.answered().containsKey(keeper)) {
                awaits(keeper, keeperRun, now);
                sends.add(new Backups.Send(keeper, backup.backup()));
            }
        });
        return sends;
    }

    /**
     * A member says that it keeps a backup of this node's. It counts in the run that it says, and not if that run is
     * over here. Any such answer ends the member's silence. Runs are random values, so a higher one is not a newer one.
     * One that the maps do not have yet is newer than the one that they have open, since they forget no closed run: an
     * answer in the open run does not replace one in such a run. Of two runs that the maps do not have yet, the answer
     * that comes last counts; if that is the older one, the backup goes again once the maps have caught up.
     */
    public void kept(Digest from, BackupKept message, OwnershipMaps maps) {
        if (run == null || run != message.run() || maps.ownership().isClosed(from, message.keeperRun())) {
            return;
        }
        unanswered.remove(from);
        var backup = own.get(message.name().tick());
        if (backup == null || !backup.backup().name().equals(message.name()) || !backup.sent().containsKey(from)) {
            return;
        }
        var earlier = backup.answered().get(from);
        if (earlier != null && !maps.ownership().isClosed(from, earlier)
            && maps.ownership().isCurrent(from, message.keeperRun())) {
            return; // a late one: the maps do not have the run of the earlier answer yet, so it is the newer run
        }
        backup.answered().put(from, message.keeperRun());
        candidate(maps);
    }

    /**
     * Takes as the backup to be confirmed the newest that all its keepers have answered and that the log has, or would
     * take. With none of that kind it stays what it was, and the maps say no to it.
     */
    private void candidate(OwnershipMaps maps) {
        long tick = confirmedTick(maps);
        own.tailMap(tick, true)
           .descendingMap()
           .values()
           .stream()
           .filter(b -> b.answered().size() == b.sent().size())
           .filter(b -> b.backup().name().tick() == tick || couldBeConfirmed(b, maps))
           .findFirst()
           .ifPresent(b -> confirmed = new SubmitRule.Confirmed(b.backup().name(),
                                                                SubmitRule.Confirmed.of(b.backup()).regions(),
                                                                new Keepers(b.answered())));
    }

    /**
     * What {@link SubmitRule.Inputs#confirmed} takes: the newest backup of the run that all its keepers have answered
     * and that the log would take, with them. With none of that kind it is what it was before, which the maps may refuse.
     * The log has confirmed a backup only once the maps say so.
     */
    public SubmitRule.Confirmed confirmed(long run) {
        return this.run != null && this.run == run ? confirmed : SubmitRule.Confirmed.NOTHING;
    }

    /**
     * What the entry says that confirms the backup that the keepers have answered for ({@link #confirmed}): its name,
     * who keeps it, and the arrivals that rest on it ({@link SubmitRule.Confirmed#arrivals}). Empty while there is no
     * such backup, and when the maps have ended its run. {@link RegionItems} carries no run, so what this returns goes
     * into a batch at once. All of it is what this class has from {@link #made} and from the keepers' answers, so a
     * backup that was not sent, or that is of another run or node, cannot be named, and no name goes with the keepers of
     * another backup.
     * <p>
     * {@link SubmitRule} builds its batches from the same two things, {@link #confirmed} and the arrivals of it.
     * <p>
     * The log cannot see what a backup holds or who has it. It takes what the host says, and trusts it. So
     * {@link RegionItems} stays open to build: it is what the log is told, read from bytes like any entry.
     *
     * @param maps the node's
     */
    public Optional<RegionItems> confirmation(OwnershipMaps maps) {
        if (confirmed.name() == null || !maps.ownership().isCurrent(self, run)) {
            return Optional.empty();
        }
        return Optional.of(new RegionItems(confirmed.name(), confirmed.keepers(), confirmed.arrivals(maps),
                                           null, List.of()));
    }

    /**
     * The node's own copy of a backup of this run, held until the log has confirmed a newer one.
     * {@link RegionHandovers#applied} needs it: the caller hands it this, by the name that the maps confirm.
     */
    public Optional<Backup> own(long run, long tick) {
        return this.run != null && this.run == run ? Optional.ofNullable(own.get(tick)).map(Own::backup)
                                                   : Optional.empty();
    }

    /**
     * How old the last confirmed backup of the run is: the time since it was made. A crash can lose more than that: a
     * region whose arrival on that backup is still missing, one that was taken over and has not arrived above all,
     * starts again from the older base that it has; and a confirmed backup whose keepers have all started again since
     * is gone. Empty while the log has confirmed none of the run.
     */
    public Optional<Duration> age(long run, OwnershipMaps maps) {
        if (this.run == null || this.run != run) {
            return Optional.empty();
        }
        return maps.ownership()
                   .confirmed(self, run)
                   .map(name -> own.get(name.tick()))
                   .map(backup -> Duration.ofNanos(clock.nanoTime() - backup.made()));
    }

    private void is(long run) {
        if (this.run == null || this.run != run) {
            this.run = run;
            own.clear();
            unanswered.clear();
            confirmed = SubmitRule.Confirmed.NOTHING;
            sentTo = Map.of();
            last = null;
            lastMade = null;
            tooBig = null;
        }
    }

    // Those of others.

    /**
     * A backup came in. It is kept unless the run is closed, the log has confirmed a newer one, or the run is one that
     * the maps do not have yet and no room is left for such, and answered if this node has an open run, which the answer
     * names.
     *
     * @param from   the sender, from its TLS identity
     * @param ownRun this node's run
     */
    public List<Backups.Send> keep(Digest from, Backup backup, long ownRun, OwnershipMaps maps) {
        long tick = backup.name().tick();
        if (!from.equals(backup.node()) || from.equals(self) || maps.ownership().isClosed(from, backup.run())
            || maps.ownership().confirmed(from, backup.run()).filter(n -> n.tick() > tick).isPresent()
            || !room(from, backup, maps)) {
            return List.of();
        }
        kept.computeIfAbsent(from, n -> new HashMap<>())
            .computeIfAbsent(backup.run(), r -> new TreeMap<>())
            .put(tick, backup);
        return maps.ownership().isCurrent(self, ownRun)
               ? List.of(new Backups.Send(from, new BackupKept(backup.run(), backup.name(), ownRun))) : List.of();
    }

    /**
     * Whether there is room for the backup. Of a run that the maps have open there is no limit here: the sender bounds
     * what it has unconfirmed, which bounds nothing that a keeper behind the log holds. Such a keeper does not refuse:
     * its copy is good, and a refusal would leave the node longer without a confirmed backup. Of the runs of a node that
     * the maps do not have yet, no more are taken than a sender may have unconfirmed and one: this node cannot tell which
     * of them the log has confirmed, so it refuses a further one and drops none that it took.
     */
    private boolean room(Digest from, Backup backup, OwnershipMaps maps) {
        if (maps.ownership().isCurrent(from, backup.run()) || of(from, backup.run()).containsKey(backup.name().tick())) {
            return true;
        }
        return kept.getOrDefault(from, Map.of())
                   .entrySet()
                   .stream()
                   .filter(e -> !maps.ownership().isCurrent(from, e.getKey())
                                && !maps.ownership().isClosed(from, e.getKey()))
                   .mapToInt(e -> e.getValue().size())
                   .sum() <= UNCONFIRMED;
    }

    /** A backup of another node's that this one keeps. */
    public Optional<Backup> kept(Digest node, long run, long tick) {
        return Optional.ofNullable(of(node, run).get(tick));
    }

    /**
     * A member asks for a backup of a closed run. It gets any that is held here, by name, and the newest without one,
     * whether this node keeps it for the other or has fetched it for a region of its own. No answer before the end of the
     * run is applied here, or without an open run of this node's to name.
     */
    public List<Backups.Send> asked(Digest from, BackupAsk ask, long ownRun, OwnershipMaps maps, RegionStates fetched) {
        if (!maps.ownership().isClosed(ask.node(), ask.run()) || !maps.ownership().isCurrent(self, ownRun)) {
            return List.of();
        }
        var backup = Stream.concat(of(ask.node(), ask.run()).values().stream(),
                                   fetched.fetched(ask.node(), ask.run()).stream())
                           .filter(b -> ask.name() == null || ask.name().equals(b.name()))
                           .max(Comparator.comparingLong(b -> b.name().tick()))
                           .orElse(null);
        return List.of(new Backups.Send(from, new BackupAnswer(ask, backup, ownRun)));
    }

    /** How many backups of that run of another node's are kept here. */
    int held(Digest node, long run) {
        return of(node, run).size();
    }

    private TreeMap<Long, Backup> of(Digest node, long run) {
        return kept.getOrDefault(node, Map.of()).getOrDefault(run, new TreeMap<>());
    }

    /**
     * To be called when a batch has been applied, or a checkpoint restored: drops what is behind a confirmed backup and
     * named by no base, and what is kept of closed runs that the maps name no more.
     */
    public void applied(OwnershipMaps maps) {
        applied(maps, maps.bases().values());
    }

    /** {@link #applied(OwnershipMaps)}, with the backups that are in use given. */
    void applied(OwnershipMaps maps, Collection<BaseName> inUse) {
        if (run != null) {
            own.headMap(confirmedTick(maps), false).clear();
            candidate(maps);
        }
        var named = Set.copyOf(inUse);
        kept.forEach((node, runs) -> {
            runs.forEach((r, ofRun) -> maps.ownership()
                                           .confirmed(node, r)
                                           .ifPresent(n -> ofRun.headMap(n.tick(), false)
                                                                .values()
                                                                .removeIf(b -> !named.contains(
                                                                new BaseName(node, r, b.name())))));
            runs.entrySet()
                .removeIf(e -> e.getValue().isEmpty()
                               || maps.ownership().isClosed(node, e.getKey()) && !maps.names(node, e.getKey()));
        });
        kept.values().removeIf(Map::isEmpty);
    }

    @Override
    public String toString() {
        var runs = new ArrayList<String>();
        kept.forEach((node, ofNode) -> ofNode.forEach((r, ofRun) -> runs.add(node + " " + r + " " + ofRun.keySet())));
        return "DirectBackups[confirmed=" + confirmed.name() + ", own=" + own.keySet() + ", kept=" + runs + "]";
    }
}
