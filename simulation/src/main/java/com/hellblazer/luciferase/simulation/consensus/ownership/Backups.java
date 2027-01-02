/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.common.time.Clock;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * The backups that this node sends, those that it keeps for others, and its search for those that a takeover needs
 * (RDR-025, "Backups"). It sends nothing itself: its methods return what is to be sent. A message that gets lost is made
 * up for by the next backup, or asked for again.
 * <p>
 * It belongs to the thread that decides, like the {@link Outbox}.
 */
public final class Backups {

    /**
     * So many other members keep a node's backup. The log of a direct world asks a confirmation for as many
     * ({@link OwnershipMaps}), so it is a rule of the world and not a setting of a node.
     */
    static final int KEEPERS = 2;

    /** So many backups that are not confirmed are remembered, the newest. */
    private static final int UNCONFIRMED = 10;

    /** A message to a member. */
    public record Send(Digest target, NodeMessage message) {
    }

    /**
     * The end of a search.
     *
     * @param backup the newest backup that was found, or null
     */
    public record Found(Backup backup) {
    }

    private record Sent(SubmitRule.Confirmed content, Set<Digest> missing) {
    }

    private static final class Search {
        private final long                      began;
        private final Map<Digest, BackupAnswer> answers = new HashMap<>();
        private       Long                      asked;
        private       Found                     found;

        private Search(long began) {
            this.began = began;
        }
    }

    private final Digest                                          self;
    private final BackupTimes                                     times;
    private final Clock                                           clock;
    private final TreeMap<Long, Sent>                             sent      = new TreeMap<>();
    /** What this node keeps, by node, run and tick: the newest of a run that is open, all that it got of a closed one. */
    private final Map<Digest, Map<Long, TreeMap<Long, Backup>>>   kept      = new HashMap<>();
    private final Map<BackupAsk, Search>                          searches  = new HashMap<>();
    private       SubmitRule.Confirmed                            confirmed = SubmitRule.Confirmed.NOTHING;
    private       Long                                            run;
    private       Long                                            lastMade;
    private       Long                                            lastHeard;

    public Backups(Digest self, BackupTimes times, Clock clock) {
        this.self = Objects.requireNonNull(self, "self");
        this.times = Objects.requireNonNull(times, "times");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** The members that keep the node's backups: two others of the view, by rendezvous hashing; fewer if there are not two. */
    static List<Digest> keepers(Digest node, Collection<Digest> view) {
        return ranked(node, view).stream().limit(KEEPERS).toList();
    }

    /** The other members of the view in the order of their claim to keep the node's backups, by rendezvous hashing. */
    static List<Digest> ranked(Digest node, Collection<Digest> view) {
        return view.stream()
                   .filter(m -> !m.equals(node))
                   .sorted(Comparator.<Digest>comparingLong(m -> RendezvousOwnershipFunction.weight(node, m))
                                     .thenComparing(OwnershipMap.NODE_ORDER)
                                     .reversed())
                   .toList();
    }

    // The node's own backups.

    /** Whether it is time for the next backup of this run. */
    public boolean due(long run) {
        is(run);
        return lastMade == null || past(lastMade, times.interval().toNanos());
    }

    /** This is the node's new backup. */
    public List<Send> made(Backup backup, Collection<Digest> view) {
        if (!backup.node().equals(self)) {
            throw new IllegalArgumentException("a backup of another node: " + backup.node());
        }
        is(backup.run());
        lastMade = clock.nanoTime();
        var keepers = keepers(self, view);
        if (!keepers.isEmpty()) {
            sent.put(backup.name().tick(), new Sent(SubmitRule.Confirmed.of(backup), new HashSet<>(keepers)));
            while (sent.size() > UNCONFIRMED) {
                sent.pollFirstEntry();
            }
        }
        return keepers.stream().map(k -> new Send(k, backup)).toList();
    }

    /** A member says that it keeps a backup of this node's. */
    public void kept(Digest from, BackupKept message) {
        var tick = message.name().tick();
        var backup = run != null && run == message.run() ? sent.get(tick) : null;
        if (backup == null || !backup.content().name().equals(message.name()) || !backup.missing().remove(from)) {
            return;
        }
        lastHeard = clock.nanoTime();
        if (backup.missing().isEmpty()) {
            confirmed = backup.content(); // those before it are not remembered any more, so it is the newest
            sent.headMap(tick, true).clear();
        }
    }

    /** A batch of this node's run was applied. */
    public void applied(long run) {
        is(run);
        lastHeard = clock.nanoTime();
    }

    /** What {@link SubmitRule.Inputs#confirmed} takes: the newest backup of the run that all its keepers have confirmed. */
    public SubmitRule.Confirmed confirmed(long run) {
        is(run);
        return confirmed;
    }

    /** Whether nobody has heard this node for so long that it is to stop running its entities. */
    public boolean alone() {
        return lastHeard != null && past(lastHeard, times.alone().toNanos());
    }

    private void is(long run) {
        if (this.run == null || this.run != run) {
            this.run = run;
            sent.clear();
            confirmed = SubmitRule.Confirmed.NOTHING;
            lastMade = null;
            lastHeard = null;
        }
    }

    // Those of others.

    /**
     * A backup came in. It is not taken once the maps say that its run is closed: a takeover may name the one that is
     * here.
     *
     * @param from the sender, from its TLS identity
     */
    public List<Send> keep(Digest from, Backup backup, OwnershipMaps maps) {
        if (!from.equals(backup.node()) || from.equals(self) || maps.ownership().isClosed(from, backup.run())) {
            return List.of();
        }
        var tick = backup.name().tick();
        var newest = newest(from, backup.run());
        if (newest != null && newest.name().tick() > tick) {
            return List.of();
        }
        var ofRun = of(from, backup.run());
        ofRun.clear();
        ofRun.put(tick, backup);
        return List.of(new Send(from, new BackupKept(backup.run(), backup.name())));
    }

    /** A member asks for a backup. It gets no answer before the end of the run is applied here, and asks again. */
    public List<Send> asked(Digest from, BackupAsk ask, OwnershipMaps maps) {
        if (!maps.ownership().isClosed(ask.node(), ask.run())) {
            return List.of();
        }
        return List.of(new Send(from, new BackupAnswer(ask, own(ask))));
    }

    private Backup own(BackupAsk ask) {
        if (ask.name() == null) {
            return newest(ask.node(), ask.run());
        }
        var backup = kept.getOrDefault(ask.node(), Map.of()).getOrDefault(ask.run(), new TreeMap<>())
                         .get(ask.name().tick());
        return backup != null && backup.name().equals(ask.name()) ? backup : null;
    }

    private Backup newest(Digest node, long run) {
        var ofRun = kept.getOrDefault(node, Map.of()).get(run);
        return ofRun == null || ofRun.isEmpty() ? null : ofRun.lastEntry().getValue();
    }

    private TreeMap<Long, Backup> of(Digest node, long run) {
        return kept.computeIfAbsent(node, n -> new HashMap<>()).computeIfAbsent(run, r -> new TreeMap<>());
    }

    // The search.

    /**
     * The backup for a takeover that this node leads. The first call begins the search, and it is to be called on every
     * tick until it ends. It ends when all members of the view have answered, or after a while with the newest backup so
     * far; later if the map says that there was one and none so new has come. What it has found stays the same.
     */
    public Optional<Found> forTakeover(Takeovers.Due due, OwnershipMaps maps, Collection<Digest> view) {
        var ask = new BackupAsk(due.node(), due.run(), null);
        var search = search(ask);
        if (search.found == null) {
            var newest = own(ask); // the answers that came are kept here
            var known = maps.ownership().confirmed(due.node(), due.run()).orElse(null);
            var enough = known == null || newest != null && newest.name().tick() >= known.tick();
            if (unanswered(search, view).isEmpty() || past(search.began, times.answers().toNanos()) && enough
                || past(search.began, times.known().toNanos())) {
                search.found = new Found(newest);
            }
        }
        return Optional.ofNullable(search.found);
    }

    /** The backup that a region of this node's waits for, or null as long as no member has sent it. */
    public Backup forRegion(Hosting.Wait wait) {
        var ask = new BackupAsk(wait.from(), wait.run(), wait.backup());
        var backup = own(ask);
        if (backup == null) {
            search(ask);
        } else {
            searches.remove(ask);
        }
        return backup;
    }

    private Search search(BackupAsk ask) {
        return searches.computeIfAbsent(ask, a -> new Search(clock.nanoTime()));
    }

    private List<Digest> unanswered(Search search, Collection<Digest> view) {
        return view.stream().filter(m -> !m.equals(self) && !search.answers.containsKey(m)).toList();
    }

    /** What to ask now, of the members that have not answered. */
    public List<Send> asks(Collection<Digest> view) {
        var sends = new ArrayList<Send>();
        searches.forEach((ask, search) -> {
            if (search.found != null || search.asked != null && !past(search.asked, times.repeat().toNanos())) {
                return;
            }
            if (ask.name() != null && unanswered(search, view).isEmpty()) {
                search.answers.clear(); // one that did not have it may have got it since
            }
            search.asked = clock.nanoTime();
            unanswered(search, view).forEach(m -> sends.add(new Send(m, ask)));
        });
        return sends;
    }

    /** A member's answer. The backup is kept here too, for others that may need it. */
    public void answered(Digest from, BackupAnswer answer) {
        var search = searches.get(answer.ask());
        if (search == null) {
            return;
        }
        search.answers.put(from, answer);
        var backup = answer.backup();
        if (backup != null) {
            of(backup.node(), backup.run()).putIfAbsent(backup.name().tick(), backup);
        }
    }

    /** To be called when a batch has been applied: forgets the backups of closed runs that the maps name no more. */
    public void applied(OwnershipMaps maps) {
        searches.keySet().removeIf(a -> isOver(a.node(), a.run(), maps));
        kept.forEach((node, runs) -> runs.keySet().removeIf(r -> isOver(node, r, maps)));
        kept.values().removeIf(Map::isEmpty);
    }

    private static boolean isOver(Digest node, long run, OwnershipMaps maps) {
        return maps.ownership().isClosed(node, run) && !maps.names(node, run);
    }

    private boolean past(long since, long nanos) {
        return clock.nanoTime() - since >= nanos;
    }

    @Override
    public String toString() {
        var runs = new ArrayList<String>();
        kept.forEach((node, ofNode) -> ofNode.forEach((r, ofRun) -> runs.add(node + " " + r + " " + ofRun.keySet())));
        return "Backups[confirmed=" + confirmed.name() + ", kept=" + runs + ", searches=" + searches.keySet() + "]";
    }
}
