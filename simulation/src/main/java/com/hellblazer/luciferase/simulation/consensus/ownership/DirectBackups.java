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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The backups of a direct world (RDR-027, "Direct handover"; RDR-025): those that this node sends, with who has
 * answered for them, and those that it keeps for others. The log holds which backup is confirmed and who keeps it.
 * Like {@link Backups}, which serves a world whose entities go through the log, it sends nothing itself: its methods
 * return what is to be sent.
 * <p>
 * Nothing here bounds how many backups a keeper or the sender holds while the log confirms none. A keeper drops one
 * only when the log has confirmed a newer one, and so does the sender with its own copies.
 * <p>
 * It belongs to the thread that decides, like the {@link Outbox}.
 */
public final class DirectBackups {

    /** The most bytes of one message that the connections between members take: gRPC's limit unless it is raised. */
    static final int ONE_CALL = 4 * 1024 * 1024;

    /** More than a message holds beside its backup. */
    private static final int ENVELOPE = 64;

    private static final Logger log = LoggerFactory.getLogger(DirectBackups.class);

    /**
     * A backup of this node's run.
     *
     * @param made     when it was made, on the clock
     * @param named    the keepers that it was sent to
     * @param answered those of them that have said that they have it, each with its run then
     */
    private record Own(Backup backup, long made, Set<Digest> named, Map<Digest, Long> answered) {
    }

    private final Digest                                        self;
    private final BackupTimes                                   times;
    private final Clock                                         clock;
    private final TreeMap<Long, Own>                            own       = new TreeMap<>();
    /** What this node keeps, by node, run and tick. */
    private final Map<Digest, Map<Long, TreeMap<Long, Backup>>> kept      = new HashMap<>();
    private       SubmitRule.Confirmed                          confirmed = SubmitRule.Confirmed.NOTHING;
    /** The keepers that the newest backup was sent to, each in the run that the maps had then. */
    private       Map<Digest, Long>                             sentTo    = Map.of();
    private       Long                                          run;
    private       Long                                          lastMade;
    private       BackupName                                    tooBig;

    public DirectBackups(Digest self, BackupTimes times, Clock clock) {
        this.self = Objects.requireNonNull(self, "self");
        this.times = Objects.requireNonNull(times, "times");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    // The node's own backups.

    /**
     * Whether it is time for the next backup of this run: after the interval, and at once when a keeper of the newest
     * one is no longer in the run that it was sent to, or when more keepers can be named than it was sent to.
     */
    public boolean due(long run, OwnershipMaps maps, Collection<Digest> view) {
        is(run);
        return lastMade == null || clock.nanoTime() - lastMade >= times.interval().toNanos()
               || !sentTo.entrySet().stream().allMatch(k -> maps.ownership().isCurrent(k.getKey(), k.getValue()))
               || chosen(maps, view).size() > sentTo.size();
    }

    /**
     * This is the node's new backup. It is sent to as many keepers as the log asks a confirmation for, or to none while
     * the view does not have so many, since the log would not take it.
     */
    public List<Backups.Send> made(Backup backup, OwnershipMaps maps, Collection<Digest> view) {
        if (!backup.node().equals(self)) {
            throw new IllegalArgumentException("a backup of another node: " + backup.node());
        }
        is(backup.run());
        lastMade = clock.nanoTime();
        var keepers = chosen(maps, view);
        sentTo = keepers.stream()
                        .collect(Collectors.toMap(Function.identity(),
                                                  k -> maps.ownership().node(k).orElseThrow().run()));
        if (!keepers.isEmpty()) {
            own.put(backup.name().tick(), new Own(backup, lastMade, Set.copyOf(keepers), new HashMap<>()));
        }
        measure(backup);
        return keepers.stream().map(k -> new Backups.Send(k, backup)).toList();
    }

    private void measure(Backup backup) {
        int size = OwnershipCodec.sizeOf(backup);
        tooBig = size > ONE_CALL - ENVELOPE ? backup.name() : null;
        if (tooBig != null) {
            log.warn("Backup {} of {} has {} bytes, and one call takes {}: no keeper gets it", tooBig, self, size,
                     ONE_CALL);
        }
    }

    /** The newest backup, if it is too large for one call, so that nobody can keep it. */
    public Optional<BackupName> tooBig() {
        return Optional.ofNullable(tooBig);
    }

    /**
     * Who is to keep the next backup: other members of the view with an open run that are no padding members, in
     * rendezvous order, as many as the maps ask for; none if the view has fewer.
     */
    private List<Digest> chosen(OwnershipMaps maps, Collection<Digest> view) {
        int wanted = Math.toIntExact(maps.keepersWanted(self));
        var eligible = view.stream()
                           .filter(m -> !m.equals(self))
                           .filter(m -> maps.ownership()
                                            .node(m)
                                            .filter(n -> !n.padding() && maps.ownership().isCurrent(m, n.run()))
                                            .isPresent())
                           .toList();
        return eligible.size() < wanted ? List.of() : Backups.keepers(self, eligible).subList(0, wanted);
    }

    /**
     * A member says that it keeps a backup of this node's. It counts in the run that it says, and not if that run is
     * over here.
     */
    public void kept(Digest from, BackupKept message, OwnershipMaps maps) {
        long tick = message.name().tick();
        var backup = run != null && run == message.run() ? own.get(tick) : null;
        if (backup == null || !backup.backup().name().equals(message.name()) || !backup.named().contains(from)
            || maps.ownership().isClosed(from, message.keeperRun())) {
            return;
        }
        backup.answered().put(from, message.keeperRun());
        if (backup.answered().size() == backup.named().size()
            && (confirmed.name() == null || confirmed.name().tick() <= tick)) {
            confirmed = new SubmitRule.Confirmed(message.name(), SubmitRule.Confirmed.of(backup.backup()).regions(),
                                                 new Keepers(backup.answered()));
        }
    }

    /**
     * What {@link SubmitRule.Inputs#confirmed} takes: the newest backup of the run that all its keepers have answered,
     * with them. The log has confirmed it only once the maps say so.
     */
    public SubmitRule.Confirmed confirmed(long run) {
        is(run);
        return confirmed;
    }

    /** The node's own copy of a backup of this run, held until the log has confirmed a newer one. */
    public Optional<Backup> own(long run, long tick) {
        return this.run != null && this.run == run ? Optional.ofNullable(own.get(tick)).map(Own::backup)
                                                   : Optional.empty();
    }

    /**
     * How old the last confirmed backup of the run is: the time since it was made. What the node would lose to a crash
     * now is no more than that. Empty while the log has confirmed none of the run.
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
            confirmed = SubmitRule.Confirmed.NOTHING;
            sentTo = Map.of();
            lastMade = null;
            tooBig = null;
        }
    }

    // Those of others.

    /**
     * A backup came in. It is kept unless the run is closed or the log has confirmed a newer one, and answered if this
     * node has an open run, which the answer names.
     *
     * @param from   the sender, from its TLS identity
     * @param ownRun this node's run
     */
    public List<Backups.Send> keep(Digest from, Backup backup, long ownRun, OwnershipMaps maps) {
        long tick = backup.name().tick();
        if (!from.equals(backup.node()) || from.equals(self) || maps.ownership().isClosed(from, backup.run())
            || maps.ownership().confirmed(from, backup.run()).filter(n -> n.tick() > tick).isPresent()) {
            return List.of();
        }
        kept.computeIfAbsent(from, n -> new HashMap<>())
            .computeIfAbsent(backup.run(), r -> new TreeMap<>())
            .put(tick, backup);
        return maps.ownership().isCurrent(self, ownRun)
               ? List.of(new Backups.Send(from, new BackupKept(backup.run(), backup.name(), ownRun))) : List.of();
    }

    /** A backup of another node's that this one keeps. */
    public Optional<Backup> kept(Digest node, long run, long tick) {
        return Optional.ofNullable(of(node, run).get(tick));
    }

    /**
     * A member asks for a backup of a closed run. It gets any that is held here, by name, and the newest without one.
     * No answer before the end of the run is applied here, or without an open run of this node's to name.
     */
    public List<Backups.Send> asked(Digest from, BackupAsk ask, long ownRun, OwnershipMaps maps) {
        if (!maps.ownership().isClosed(ask.node(), ask.run()) || !maps.ownership().isCurrent(self, ownRun)) {
            return List.of();
        }
        var ofRun = of(ask.node(), ask.run());
        Backup backup = null;
        if (ask.name() == null) {
            backup = ofRun.isEmpty() ? null : ofRun.lastEntry().getValue();
        } else {
            var held = ofRun.get(ask.name().tick());
            backup = held != null && held.name().equals(ask.name()) ? held : null;
        }
        return List.of(new Backups.Send(from, new BackupAnswer(ask, backup, ownRun)));
    }

    private TreeMap<Long, Backup> of(Digest node, long run) {
        return kept.getOrDefault(node, Map.of()).getOrDefault(run, new TreeMap<>());
    }

    /**
     * To be called when a batch has been applied, or a checkpoint restored: drops what is behind a confirmed backup,
     * and what is kept of closed runs that the maps name no more.
     */
    public void applied(OwnershipMaps maps) {
        if (run != null) {
            maps.ownership().confirmed(self, run).ifPresent(n -> own.headMap(n.tick(), false).clear());
        }
        kept.forEach((node, runs) -> {
            runs.forEach((r, ofRun) -> maps.ownership()
                                           .confirmed(node, r)
                                           .ifPresent(n -> ofRun.headMap(n.tick(), false).clear()));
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
