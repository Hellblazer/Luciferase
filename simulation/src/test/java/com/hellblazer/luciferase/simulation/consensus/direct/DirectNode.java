/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.direct;

import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.Confirm;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.Stop;
import com.hellblazer.luciferase.simulation.consensus.direct.Message.Arrival;
import com.hellblazer.luciferase.simulation.consensus.direct.Message.Handover;
import com.hellblazer.luciferase.simulation.consensus.direct.Message.Report;
import com.hellblazer.luciferase.simulation.consensus.direct.Message.Summary;
import com.hellblazer.luciferase.simulation.consensus.direct.RegionImage.Accepted;
import com.hellblazer.luciferase.simulation.consensus.direct.RegionImage.Owed;
import com.hellblazer.luciferase.simulation.consensus.direct.RegionImage.Resident;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The regions of one node, whose entities go to other regions directly, without an entry in the log. It has no network, no
 * clock and no threads: who calls it brings the messages and the entries of the log, and sends what it gives.
 * <p>
 * It does one thing for a region of its own node and for one elsewhere. A state is taken to be immutable.
 * <p>
 * A node belongs to one thread. One that starts again is a new object with the same number and the next run. Its directory has
 * to have come to its own return in the log.
 *
 * @param <S> the state of an entity
 * @author hal.hildebrand
 */
final class DirectNode<S> {

    /** The rules that a test can have a node leave out, to show that it is needed. */
    enum Rule {
        /** An entity goes on only once a confirmed backup has its arrival. */
        WAITS_UNTIL_CONFIRMED,
        /** What is owed is kept until a confirmed backup of the receiver has it, not only until the receiver has it. */
        OWES_UNTIL_CONFIRMED,
        /** What was accepted is kept after the entity has gone on or died. */
        REMEMBERS_WHAT_LEFT,
        /** Slots that the sender's confirmed backup does not owe any more are closed before their crossings are forgotten. */
        CLOSES_SLOTS,
        /** A message from before the last takeover is refused. */
        REFUSES_OLD_EPOCHS,
        /** A crossing that came already under an earlier epoch is known again. */
        KNOWS_CROSSINGS_AGAIN,
        /** A region that was taken over runs only once all others have reported. */
        WAITS_FOR_ALL_REPORTS,
        /**
         * The report of a stopped region is done without only if the node that made the backup had read by then that the last
         * confirmed backup of that region is confirmed.
         */
        EXCUSES_ONLY_WHOSE_LAST_BACKUP_WAS_KNOWN,
        /** Nothing runs in a region, and nothing is born or accepted there, until the log has a confirmed backup of it. */
        RUNS_ONLY_WITH_A_BACKUP,
        /** A host that has asked for the stop of its region does not start it until it has read that the log refused. */
        WAITS_FOR_THE_ANSWER_TO_A_STOP,
        /** What others have, and no confirmed backup of theirs, is owed to them again. */
        OWES_WHAT_IS_REPORTED,
        /** A birth that others know of has happened. */
        COUNTS_REPORTED_BIRTHS,
        /** A confirmation names the run in which a keeper said that it has the backup, not the one that it is in by now. */
        NAMES_THE_RUN_THAT_ANSWERED
    }

    /** What became of a handover that came. Only the first changes anything that is visible. */
    enum Outcome {
        ACCEPTED, KNOWN, REFUSED,
        /** Another entity has this key here, or came with this crossing. Refused, and no repeat will help: to be reported. */
        CONFLICT
    }

    /**
     * Why a region does not start: a region reports that the entity came with this crossing and went on, although no confirmed
     * backup has its arrival. The wait before an entity goes on is there so that this can't happen.
     */
    record Contradiction(Crossing crossing, int reporter) {
    }

    /** A region that this node has. */
    private final class Region {
        private final int                            id;
        private final long                           epoch;
        private final Map<EntityKey, Resident<S>>    entities = new TreeMap<>();
        private final Map<Crossing, Owed<S>>         owed     = new TreeMap<>();
        private final Map<Crossing, Accepted>        accepted = new TreeMap<>();
        private final Map<Integer, Slots>            got      = new TreeMap<>();
        private final Map<Integer, Long>             given    = new TreeMap<>();
        private final Set<EntityKey>                 births   = new TreeSet<>();
        private final Set<EntityKey>                 died     = new TreeSet<>();
        private final Map<Integer, Report<S>>        reports  = new TreeMap<>();
        /** The confirmed backup of each region that the node which made {@link #base} had read of by then. */
        private       Map<Integer, ImageName>        known    = Map.of();
        private       long                           lastOrdinal;
        /** The region in its confirmed backup, or null if that isn't here yet. */
        private       RegionImage<S>                 base;
        /** It is here and waits for nothing but its first confirmed backup, if it never had one. */
        private       boolean                        runs;
        /** The first backup from after the border was closed, or 0 if it is open. */
        private       long                           closedSince;

        private Region(int id, long epoch) {
            this.id = id;
            this.epoch = epoch;
        }

        private RegionImage<S> image() {
            return new RegionImage<>(id, epoch, copy(entities), copy(owed), copy(accepted), copy(got), copy(given), copy(births), lastOrdinal,
                                     copy(died));
        }

        private void restore(RegionImage<S> image, Map<Integer, ImageName> bases) {
            base = image;
            known = bases;
            entities.putAll(image.entities());
            owed.putAll(image.owed());
            accepted.putAll(image.accepted());
            got.putAll(image.got());
            given.putAll(image.given());
            births.addAll(image.births());
            died.addAll(image.died());
            lastOrdinal = image.lastOrdinal();
        }

        /** It is here with the number that it has in the confirmed backup, or it was born here and never came. */
        private boolean confirmed(EntityKey entity) {
            var number = entities.get(entity).number();
            if (number == 1) {
                return true;
            }
            var there = base == null ? null : base.entities().get(entity);
            return there != null && there.number() == number;
        }
    }

    private final int                                  self;
    private final Directory                            directory;
    private final Set<Rule>                            leftOut;
    private final Map<Integer, Region>                 regions = new TreeMap<>();
    private final Map<ImageName, NodeImage<S>>         kept    = new HashMap<>();
    /**
     * By the sending region, the receiving one and the node that made the backup: a summary whose entry this node has
     * not come to in the log.
     */
    private final Map<List<Integer>, Summary<S>>       early   = new HashMap<>();
    /** What others have said, by backup: they have no copy, in this run. */
    private final Map<ImageName, Map<Integer, Long>>   without = new HashMap<>();
    /** What each region here has reported, by the other region. Nothing in it changes while both keep their epochs. */
    private final Map<List<Integer>, Report<S>>        reported = new HashMap<>();
    /** The requests for a stop that this node has not read the decision of, by region. */
    private final Map<Integer, Stop>                   asked   = new TreeMap<>();
    private       long                                 requests;
    private       long                                 images;

    DirectNode(int self, Directory directory) {
        this(self, directory, Set.of());
    }

    /**
     * @param directory of this node alone. It is changed only through {@link #apply}. For a node that comes back it has all
     *                  entries up to the one that says so
     * @param leftOut   the rules that this node breaks, for a test
     */
    DirectNode(int self, Directory directory, Set<Rule> leftOut) {
        this.self = self;
        this.directory = directory;
        this.leftOut = leftOut.isEmpty() ? EnumSet.noneOf(Rule.class) : EnumSet.copyOf(leftOut);
        for (var id : directory.regionsOf(self)) {
            regions.put(id, given(id));
        }
    }

    /** The log has given the region to this node. One that never had a backup has never held anything. */
    private Region given(int id) {
        var region = new Region(id, directory.epoch(id));
        region.runs = directory.base(id) == null;
        return region;
    }

    /** Whether anything may be in the region yet. */
    private boolean begun(int region) {
        return directory.base(region) != null || leftOut.contains(Rule.RUNS_ONLY_WITH_A_BACKUP);
    }

    // Entities

    /** Whether the region runs here. One that was just taken over does not yet, nor one without a confirmed backup. */
    boolean runs(int region) {
        var r = regions.get(region);
        return r != null && r.runs && begun(region);
    }

    /** All that the node has of the region now, for a test that looks at it. */
    Optional<RegionImage<S>> view(int region) {
        return Optional.ofNullable(regions.get(region)).map(Region::image);
    }

    /** The entities that run in the region here, with their states. */
    Map<EntityKey, S> entities(int region) {
        if (!runs(region)) {
            return Map.of();
        }
        var states = new TreeMap<EntityKey, S>();
        regions.get(region).entities.forEach((entity, r) -> states.put(entity, r.state()));
        return Collections.unmodifiableMap(states);
    }

    /** The entity has moved or changed otherwise, within its region. */
    void change(int region, EntityKey entity, S state) {
        if (running(region).entities.computeIfPresent(entity, (k, r) -> new Resident<>(r.number(), state)) == null) {
            throw new IllegalStateException(entity + " is not in region " + region);
        }
    }

    /** Notes a birth for later. Its number is not given again. */
    EntityKey expect(int region) {
        var r = running(region);
        var entity = new EntityKey(region, ++r.lastOrdinal);
        r.births.add(entity);
        return entity;
    }

    /** The births that are noted. After a takeover some may be missing, because they have happened. */
    Set<EntityKey> expected(int region) {
        return runs(region) ? Collections.unmodifiableSet(regions.get(region).births) : Set.of();
    }

    void bear(int region, EntityKey entity, S state) {
        var r = running(region);
        if (!r.births.remove(entity)) {
            throw new IllegalStateException(entity + " is not expected in region " + region);
        }
        r.entities.put(entity, new Resident<>(1, state));
    }

    /** The entity dies. That it came is remembered. */
    void kill(int region, EntityKey entity) {
        var r = running(region);
        var was = r.entities.remove(entity);
        if (was == null) {
            throw new IllegalStateException(entity + " is not in region " + region);
        }
        if (r.accepted.containsKey(new Crossing(entity, was.number()))) {
            r.died.add(entity);
        }
        if (leftOut.contains(Rule.REMEMBERS_WHAT_LEFT)) {
            r.accepted.keySet().removeIf(c -> c.entity().equals(entity));
        }
    }

    /**
     * Whether the entity may start for the other region now. It waits for a confirmed backup of its arrival, between two regions
     * of one node as well. Nothing starts for a region that is stopped, that has no confirmed backup yet, or whose host the log
     * has put out or ended.
     * <p>
     * To exempt crossings inside a node, a change here is not enough. Other places build on the wait:
     * <ul>
     * <li>here, the other region has to run, not only to be on this node</li>
     * <li>{@link #reports}: the state, or the death, has to be found wherever on this node the entity has gone to</li>
     * <li>{@link #kill}: the death is noted only in the region where it happens</li>
     * <li>{@link #start}: an entity that went on unconfirmed is a contradiction there</li>
     * <li>{@link #take(Handover)} and {@link #mayLeave}: a closed border has to end the exemption, also for what is on the
     * way</li>
     * </ul>
     */
    boolean mayHandOver(int region, EntityKey entity, int to) {
        var r = regions.get(region);
        if (!runs(region) || to == region || !directory.regions().contains(to) || !r.entities.containsKey(entity)) {
            return false;
        }
        if (directory.stopped(to) || !directory.hostIsOpen(to) || !begun(to)) {
            return false;
        }
        return leftOut.contains(Rule.WAITS_UNTIL_CONFIRMED) || r.confirmed(entity);
    }

    /** The entity stops here and is owed to the other region. It never runs here again under this number. */
    Handover<S> handOver(int region, EntityKey entity, int to) {
        if (!mayHandOver(region, entity, to)) {
            throw new IllegalStateException(entity + " may not go from region " + region + " to " + to);
        }
        var r = regions.get(region);
        var was = r.entities.remove(entity);
        var crossing = new Crossing(entity, was.number() + 1);
        var owed = new Owed<>(to, r.given.merge(to, 1L, Long::sum), was.state(), false);
        r.owed.put(crossing, owed);
        if (leftOut.contains(Rule.REMEMBERS_WHAT_LEFT)) {
            r.accepted.keySet().removeIf(c -> c.entity().equals(entity));
        }
        return message(r, crossing, owed);
    }

    /** All that is owed, to be sent again from time to time. What is owed to a stopped region is kept, but not sent. */
    List<Handover<S>> owed() {
        var messages = new ArrayList<Handover<S>>();
        for (var r : regions.values()) {
            if (r.runs) {
                r.owed.forEach((crossing, owed) -> {
                    if (!directory.stopped(owed.to())) {
                        messages.add(message(r, crossing, owed));
                    }
                });
            }
        }
        return messages;
    }

    /** How many crossings the region remembers, for a test: none is kept for ever. */
    int remembered(int region) {
        return regions.get(region).accepted.size();
    }

    /** How many summaries wait for their entry, for a test. */
    int waiting() {
        return early.size();
    }

    private Handover<S> message(Region r, Crossing crossing, Owed<S> owed) {
        return new Handover<>(directory.world(), r.id, r.epoch, owed.to(), owed.slot(), crossing, owed.state(), owed.dead());
    }

    // Messages

    /** A handover. A refused one comes again if it still counts. */
    Outcome take(Handover<S> h) {
        var r = regions.get(h.to());
        if (!h.world().equals(directory.world()) || !runs(h.to())) {
            return Outcome.REFUSED;
        }
        var epoch = directory.epoch(h.from());
        if (h.epoch() > epoch || (h.epoch() < epoch && !leftOut.contains(Rule.REFUSES_OLD_EPOCHS))) {
            return Outcome.REFUSED;
        }
        var got = r.got.get(h.from());
        if (got == null || got.epoch() != h.epoch()) {
            got = Slots.none(h.epoch());
        }
        if (got.covers(h.slot())) {
            return Outcome.KNOWN;
        }
        var earlier = r.accepted.get(h.crossing());
        // an honest repeat under another slot comes from the same region, under a later epoch than the accepted one
        if (earlier == null ? r.entities.containsKey(h.crossing().entity())
                            : earlier.from() != h.from() || earlier.epoch() >= h.epoch()) {
            return Outcome.CONFLICT;
        }
        r.got.put(h.from(), got.with(h.slot()));
        // it can have come under a slot of an earlier epoch
        if (r.accepted.containsKey(h.crossing()) && !leftOut.contains(Rule.KNOWS_CROSSINGS_AGAIN)) {
            return Outcome.KNOWN;
        }
        r.accepted.put(h.crossing(), new Accepted(h.from(), h.epoch(), h.slot()));
        if (h.dead()) {
            r.died.add(h.crossing().entity());
        } else {
            r.entities.put(h.crossing().entity(), new Resident<>(h.crossing().number(), h.state()));
        }
        return Outcome.ACCEPTED;
    }

    /**
     * What the confirmed backups of the regions here say of their dealings with each other region, to be sent from time to
     * time.
     */
    List<Summary<S>> summaries() {
        var messages = new ArrayList<Summary<S>>();
        for (var r : regions.values()) {
            if (!r.runs || r.base == null || r.base.epoch() != r.epoch) {
                continue;
            }
            for (var to : directory.regions()) {
                if (to == r.id || directory.stopped(to)) {
                    continue;
                }
                var slots = new TreeSet<Long>();
                var owed = new TreeSet<Crossing>();
                r.base.owed().forEach((crossing, o) -> {
                    if (o.to() == to) {
                        slots.add(o.slot());
                        owed.add(crossing);
                    }
                });
                messages.add(new Summary<>(directory.world(), directory.base(r.id).image(), r.id, r.epoch, to,
                                           r.base.given().getOrDefault(to, 0L), slots, owed, r.base.got().get(to),
                                           acceptedFrom(r.base, to, directory.epoch(to))));
            }
        }
        return messages;
    }

    /**
     * A summary. It counts once this node has come to the entry that confirms its backup, and also when a later backup
     * of the same run and epoch is confirmed by then: what it says is as true of that one. Of those that wait the first
     * is kept for each pair of regions and sending node. If it were the newest, a node that stays behind the log would
     * never come to the entry of any. The one that waits goes once its backup is confirmed, or its epoch or its run is
     * over. No entity is named again once it has died ({@link #expect}), and the rule needs that: what a summary lists
     * of the time before a takeover would settle a handover of the new one under the same number.
     */
    void take(Summary<S> s) {
        if (!s.world().equals(directory.world()) || !runs(s.to())) {
            return;
        }
        var base = directory.base(s.from());
        if (base != null && directory.epoch(s.from()) == s.epoch() && holds(base.image(), s.image())) {
            settle(regions.get(s.to()), s);
        } else if (s.epoch() >= directory.epoch(s.from()) && !directory.isOver(s.image())
                   && directory.mayStillBeConfirmed(s.image())) {
            early.putIfAbsent(List.of(s.from(), s.to(), s.image().node()), s);
        }
    }

    /** It is this backup, or a later one of the same run. */
    private static boolean holds(ImageName confirmed, ImageName image) {
        return confirmed.node() == image.node() && confirmed.run() == image.run() && confirmed.number() >= image.number();
    }

    private void settle(Region r, Summary<S> s) {
        r.owed.entrySet().removeIf(e -> e.getValue().to() == s.from()
                                        && (s.accepted().contains(e.getKey())
                                            || (s.got() != null && s.got().epoch() == r.epoch && s.got().covers(e.getValue().slot()))));
        if (!leftOut.contains(Rule.CLOSES_SLOTS)) {
            var got = r.got.get(s.from());
            if (got == null || got.epoch() != s.epoch()) {
                got = Slots.none(s.epoch());
            }
            r.got.put(s.from(), got.closed(s.given(), s.owedSlots()));
        }
        r.accepted.entrySet().removeIf(e -> {
            var a = e.getValue();
            var gone = s.epoch() > a.epoch() || (s.epoch() == a.epoch() && s.given() >= a.slot());
            return a.from() == s.from() && gone && !s.owed().contains(e.getKey());
        });
        r.died.removeIf(entity -> r.accepted.keySet().stream().noneMatch(c -> c.entity().equals(entity)));
    }

    /** For a test that leaves {@link Rule#OWES_UNTIL_CONFIRMED} out: the receiver has it, but no confirmed backup. */
    void received(Handover<S> h) {
        var r = regions.get(h.from());
        if (leftOut.contains(Rule.OWES_UNTIL_CONFIRMED) && r != null && r.epoch == h.epoch()) {
            r.owed.remove(h.crossing());
        }
    }

    // Backups

    /**
     * Whether this node may name these keepers. The log checks it again.
     */
    boolean mayName(Set<Integer> keepers) {
        return directory.mayKeep(self, keepers);
    }

    /** All regions here, as they are now, but those that wait for their backup or for reports. This node keeps the backup too. */
    NodeImage<S> image(Set<Integer> keepers) {
        var of = new TreeMap<Integer, RegionImage<S>>();
        regions.forEach((id, r) -> {
            if (r.runs) {
                of.put(id, r.image());
            }
        });
        var bases = new TreeMap<Integer, ImageName>();
        for (var id : directory.regions()) {
            if (directory.base(id) != null) {
                bases.put(id, directory.base(id).image());
            }
        }
        var image = new NodeImage<>(directory.world(), new ImageName(self, run(), ++images), Set.copyOf(keepers), Collections.unmodifiableMap(of),
                                    Collections.unmodifiableMap(bases));
        kept.put(image.name(), image);
        return image;
    }

    /**
     * The entry that confirms a backup, to be submitted once all keepers that it names have said that they have it. Neither
     * this class nor the log checks that: the caller keeps count.
     *
     * @param answers each keeper with the run that it was in when it said so
     */
    static Confirm confirmation(NodeImage<?> image, Map<Integer, Long> answers) {
        if (!answers.keySet().equals(image.keepers())) {
            throw new IllegalArgumentException(image.name() + " names the keepers " + image.keepers() + ", and not " + answers.keySet());
        }
        var epochs = new TreeMap<Integer, Long>();
        image.regions().forEach((id, r) -> epochs.put(id, r.epoch()));
        return new Confirm(image.name(), Map.copyOf(answers), epochs);
    }

    /** The run of this node. A keeper's answer says it. */
    long run() {
        return directory.run(self);
    }

    /** Keeps a backup of another node. The confirmed one stays beside a later one until that is confirmed. */
    boolean keep(NodeImage<S> image) {
        if (!image.world().equals(directory.world())) {
            return false;
        }
        if (mayBeNeeded(image.name())) {
            kept.put(image.name(), image);
        }
        return kept.containsKey(image.name());
    }

    Optional<NodeImage<S>> kept(ImageName name) {
        return Optional.ofNullable(kept.get(name));
    }

    private boolean mayBeNeeded(ImageName name) {
        return directory.inUse(name) || directory.mayStillBeConfirmed(name);
    }

    // The log

    /** Applies the next entry. False if it is refused, by every node alike. */
    boolean apply(LogEntry entry) {
        var taken = directory.apply(entry);
        if (entry instanceof Stop s && s.equals(asked.get(s.region()))) {
            asked.remove(s.region());
            without.remove(s.base());
        }
        if (!taken) {
            return false;
        }
        regions.values().removeIf(r -> directory.stopped(r.id) || directory.host(r.id) != self || directory.epoch(r.id) != r.epoch);
        for (var id : directory.regionsOf(self)) {
            regions.computeIfAbsent(id, k -> given(id));
        }
        if (entry instanceof Confirm c && c.image().node() == self) {
            var image = kept.get(c.image());
            regions.forEach((id, r) -> {
                if (directory.base(id) != null && directory.base(id).image().equals(c.image())) {
                    r.base = image.regions().get(id);
                }
            });
        }
        reported.values().removeIf(r -> !regions.containsKey(r.from()) || regions.get(r.from()).epoch != r.fromEpoch()
                                        || !directory.recovering(r.to()) || directory.epoch(r.to()) != r.epoch());
        kept.keySet().removeIf(name -> !mayBeNeeded(name));
        without.keySet().removeIf(name -> !directory.inUse(name));
        var waiting = List.copyOf(early.values());
        early.clear();
        waiting.forEach(this::take);
        return true;
    }

    // Takeovers

    /** The backups that this node needs for the regions that it has taken over, each with those who may have it. */
    Map<ImageName, Set<Integer>> wanted() {
        var names = new HashMap<ImageName, Set<Integer>>();
        for (var r : regions.values()) {
            if (r.base == null && !r.runs) {
                var base = directory.base(r.id);
                names.put(base.image(), base.keepers().keySet());
            }
        }
        return names;
    }

    /**
     * A backup that was {@link #wanted}. Only the confirmed one is used, never a later one. This node keeps it, for others too. A
     * region whose stop this node has asked for doesn't take it. If the log refuses the stop, it is still wanted, and is here.
     */
    void restore(NodeImage<S> image) {
        if (!image.world().equals(directory.world())) {
            return;
        }
        for (var r : regions.values()) {
            if (r.base == null && !r.runs && directory.base(r.id).image().equals(image.name())) {
                kept.put(image.name(), image);
                if (!asked.containsKey(r.id) || leftOut.contains(Rule.WAITS_FOR_THE_ANSWER_TO_A_STOP)) {
                    r.restore(image.regions().get(r.id), image.bases());
                }
            }
        }
    }

    /** Another node has no copy of a backup that was {@link #wanted}, and is in this run. */
    void hasNoCopy(ImageName image, int node, long run) {
        without.computeIfAbsent(image, k -> new TreeMap<>()).put(node, run);
    }

    /**
     * The request to stop a region whose backup counts as lost. Until this node has read what the log decided, there is no other
     * for the region, and the caller submits this same one again if it may have got lost. If the log refuses it, all have to be
     * asked again.
     */
    Optional<Stop> askToStop(int region) {
        var r = regions.get(region);
        if (r == null || r.runs || r.base != null || asked.containsKey(region)) {
            return Optional.empty();
        }
        var image = directory.base(region).image();
        var answered = without.getOrDefault(image, Map.of());
        if (kept.containsKey(image) || !directory.lost(region, answered)) {
            return Optional.empty();
        }
        var stop = new Stop(region, r.epoch, image, self, run(), ++requests, Map.copyOf(answered));
        asked.put(region, stop);
        return Optional.of(stop);
    }

    /** Whether the region runs here, or has its backup, or never had one and so needs none to begin. */
    boolean has(int region) {
        var r = regions.get(region);
        return r != null && (r.runs || r.base != null);
    }

    /**
     * What the regions here have accepted, for each region that was taken over. A region that was taken over itself reports
     * from its backup. This node has come to the takeover in the log, so nothing from before it is accepted after the report.
     * So the first report says enough, and is repeated as it is. Parts of two that were made at different times don't make one:
     * an entity can have come in between.
     */
    List<Report<S>> reports() {
        var messages = new ArrayList<Report<S>>();
        for (var q : regions.values()) {
            if (!q.runs && q.base == null) {
                continue;
            }
            for (var to : directory.regions()) {
                if (to != q.id && directory.recovering(to)) {
                    messages.add(reported.computeIfAbsent(List.of(q.id, to), k -> report(q, to)));
                }
            }
        }
        return messages;
    }

    private Report<S> report(Region q, int to) {
        var arrivals = new ArrayList<Arrival<S>>();
        q.accepted.forEach((crossing, a) -> {
            if (a.from() != to) {
                return;
            }
            var here = q.entities.get(crossing.entity());
            var confirmed = q.base != null && q.base.accepted().containsKey(crossing);
            var stands = here != null && here.number() == crossing.number();
            arrivals.add(new Arrival<>(crossing, confirmed, stands ? here.state() : null, !stands && q.died.contains(crossing.entity())));
        });
        return new Report<>(directory.world(), q.id, q.epoch, to, directory.epoch(to), List.copyOf(arrivals), copy(q.accepted.keySet()));
    }

    /**
     * A report counts only from the host that the reporting region has by this node's directory. One that is here stays if that
     * region is taken over later.
     */
    void take(Report<S> report) {
        var r = regions.get(report.to());
        if (report.world().equals(directory.world()) && r != null && !r.runs && report.epoch() == r.epoch
            && report.fromEpoch() == directory.epoch(report.from())) {
            r.reports.putIfAbsent(report.from(), report);
        }
    }

    /**
     * Whether the region has its backup, and a report from every other region. Two kinds are done without. One that had no
     * confirmed backup when this region was taken over has never accepted anything from before. And a stopped region can't
     * report. It is done without if the node that made the backup of this region had read by then that the backup is
     * confirmed from which the stopped region would start again. An entity goes on from a region only once a confirmed backup has it,
     * so nothing has gone on by way of the stopped region since. Otherwise this region waits until an operator starts the other
     * one.
     */
    boolean mayStart(int region) {
        var r = regions.get(region);
        return r != null && !r.runs && r.base != null
               && (leftOut.contains(Rule.WAITS_FOR_ALL_REPORTS)
                   || directory.regions().stream().allMatch(q -> q == region || r.reports.containsKey(q) || directory.hadNoBackup(region, q) || excused(r, q)));
    }

    private boolean excused(Region r, int other) {
        return directory.stopped(other)
               && (directory.base(other).image().equals(r.known.get(other)) || leftOut.contains(Rule.EXCUSES_ONLY_WHOSE_LAST_BACKUP_WAS_KNOWN));
    }

    /** What keeps the region from its start although all have reported. Null if nothing does. */
    private Contradiction contradiction(Region r) {
        for (var report : r.reports.values()) {
            for (var a : report.arrivals()) {
                if (!a.confirmed() && a.state() == null && !a.dead() && !r.owed.containsKey(a.crossing())) {
                    return new Contradiction(a.crossing(), report.from());
                }
            }
        }
        return null;
    }

    /**
     * Runs a region that was taken over. No backup of it is needed before that. All reports are looked at first: if there is a
     * contradiction in them, it is returned, nothing has changed, and the region does not run.
     */
    Optional<Contradiction> start(int region) {
        if (!mayStart(region)) {
            throw new IllegalStateException("region " + region + " may not start");
        }
        var r = regions.get(region);
        var contradiction = leftOut.contains(Rule.OWES_WHAT_IS_REPORTED) ? null : contradiction(r);
        if (contradiction != null) {
            return Optional.of(contradiction);
        }
        // An entity is taken out if any region has got it under a higher number, whatever region that got it from.
        for (var report : r.reports.values()) {
            for (var crossing : report.all()) {
                var entity = crossing.entity();
                var here = r.entities.get(entity);
                if (here != null && here.number() < crossing.number()) {
                    r.entities.remove(entity);
                }
                if (entity.birthRegion() == region && !leftOut.contains(Rule.COUNTS_REPORTED_BIRTHS)) {
                    r.births.remove(entity);
                    r.lastOrdinal = Math.max(r.lastOrdinal, entity.ordinal());
                }
            }
        }
        // What a confirmed backup of the receiver has is settled. What the receiver has only just got is owed, as it stands there.
        for (var report : r.reports.values()) {
            for (var a : report.arrivals()) {
                if (a.confirmed()) {
                    r.owed.remove(a.crossing());
                } else if (!r.owed.containsKey(a.crossing()) && !leftOut.contains(Rule.OWES_WHAT_IS_REPORTED)) {
                    r.owed.put(a.crossing(), new Owed<>(report.from(), 0, a.state(), a.dead()));
                }
            }
        }
        // The slots of the new epoch begin at one, with what is owed.
        r.given.clear();
        r.owed.replaceAll((crossing, o) -> new Owed<>(o.to(), r.given.merge(o.to(), 1L, Long::sum), o.state(), o.dead()));
        r.reports.clear();
        r.runs = true;
        return Optional.empty();
    }

    // For a region that is to leave its node

    /**
     * From now on crossings between this region and the others of this node are treated as if they went to another node. They
     * are already, so this only notes from when on. Regions do not move yet, and only the check is here.
     */
    void closeBorder(int region) {
        running(region).closedSince = images + 1;
    }

    void openBorder(int region) {
        running(region).closedSince = 0;
    }

    /** A region may leave its node only when a confirmed backup from after its border was closed has it. */
    boolean mayLeave(int region) {
        if (!runs(region) || !closed(region)) {
            return false;
        }
        var base = directory.base(region);
        return base != null && base.image().node() == self && base.image().run() == run()
               && base.image().number() >= regions.get(region).closedSince;
    }

    private boolean closed(int region) {
        var r = regions.get(region);
        return r != null && r.closedSince > 0;
    }

    private Region running(int region) {
        var r = regions.get(region);
        if (!runs(region)) {
            throw new IllegalStateException("region " + region + " does not run on node " + self);
        }
        return r;
    }

    /**
     * What came under an earlier epoch of the other region than the present one. What came under that one is in the slots.
     */
    private static Set<Crossing> acceptedFrom(RegionImage<?> image, int region, long epoch) {
        var from = new TreeSet<Crossing>();
        image.accepted().forEach((crossing, a) -> {
            if (a.from() == region && a.epoch() < epoch) {
                from.add(crossing);
            }
        });
        return from;
    }

    private static <K, V> Map<K, V> copy(Map<K, V> map) {
        return Collections.unmodifiableMap(new TreeMap<>(map));
    }

    private static <T> SortedSet<T> copy(Collection<T> all) {
        return Collections.unmodifiableSortedSet(new TreeSet<>(all));
    }
}
