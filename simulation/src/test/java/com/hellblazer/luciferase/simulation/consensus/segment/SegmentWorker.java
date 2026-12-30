/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.segment;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.consensus.segment.Directory.Command;
import com.hellblazer.luciferase.simulation.consensus.segment.Directory.Configure;
import com.hellblazer.luciferase.simulation.consensus.segment.Directory.Segment;
import com.hellblazer.luciferase.simulation.consensus.segment.Message.AnyLeft;
import com.hellblazer.luciferase.simulation.consensus.segment.Message.Kept;
import com.hellblazer.luciferase.simulation.consensus.segment.Message.Newer;
import com.hellblazer.luciferase.simulation.consensus.segment.Message.NoneLeft;
import com.hellblazer.luciferase.simulation.consensus.segment.Message.Safe;
import com.hellblazer.luciferase.simulation.consensus.segment.Message.Save;
import com.hellblazer.luciferase.simulation.consensus.segment.Message.Silent;
import com.hellblazer.luciferase.simulation.consensus.segment.Message.Transfer;
import com.hellblazer.luciferase.simulation.consensus.segment.SegmentCopy.Arrived;
import com.hellblazer.luciferase.simulation.consensus.segment.SegmentCopy.Body;
import com.hellblazer.luciferase.simulation.consensus.segment.SegmentCopy.Change;
import com.hellblazer.luciferase.simulation.consensus.segment.SegmentCopy.Cleared;
import com.hellblazer.luciferase.simulation.consensus.segment.SegmentCopy.Departed;
import com.hellblazer.luciferase.simulation.consensus.segment.SegmentCopy.Moved;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static com.hellblazer.luciferase.simulation.consensus.segment.SegmentCopy.require;

/**
 * A worker: it owns segments and keeps backups of others, and hands entities to other workers without the log. The
 * prototype of RDR-027's second stage.
 * <p>
 * <b>Saved</b> is what the owner and one of its backups have. <b>A crossing:</b> the owner stops the entity and puts it
 * into its outbox, saves that, and only then sends it, again and again. The receiver runs it, saves its arrival, and
 * only then says that it is safe, upon which the source clears its outbox. Both keep numbers for each pair of segments.
 * <p>
 * <b>The permission to run</b> lasts for {@link Times#lease} from the moment that the owner asked a backup which
 * answered. <b>A takeover</b> needs all backups: each stops answering, waits until the permissions that it gave have run
 * out, and brings the others up to what it has; then the log makes one of them the owner. <b>Another configuration</b>
 * goes through the log too. From the moment that the owner has submitted one until the log has decided, what counts has
 * to count in both: a backup of each has to have it, and a backup of each has to answer.
 * <p>
 * <b>A split or join:</b> the log says that the segment is to be replaced. From then on nobody begins a transfer to or
 * from it. When none is left on the way, and all its backups have the same copy, the log replaces it, and each holder
 * makes the new segments out of its copy.
 * <p>
 * A worker belongs to one thread. One that starts again is another worker with another number.
 *
 * @author hal.hildebrand
 */
final class SegmentWorker {

    private static final long LONG_AGO = Long.MIN_VALUE / 2;

    /** The rules, each of which a test can have the workers break. */
    enum Broken {
        SENDS_BEFORE_IT_IS_SAVED,
        SAYS_SAFE_BEFORE_IT_IS_SAVED,
        BACKUPS_ANSWER_AFTER_AGREEING,
        ONE_BACKUP_TAKES_OVER,
        BACKUPS_DO_NOT_SYNC,
        TAKES_OVER_WITHOUT_WAITING,
        RUNS_WITHOUT_PERMISSION,
        THE_OLD_BACKUPS_COUNT_ALONE,
        SPLITS_WITH_TRANSFERS_UNDER_WAY,
        FORGETS_WHAT_IT_WAS_TO_HOLD,
        CHOOSES_BACKUPS_WITHOUT_A_COPY
    }

    /**
     * In milliseconds.
     *
     * @param ask     how often an owner asks its backups
     * @param lease   how long an answer lets it run, from the question on
     * @param suspect after so long without a word an owner or a backup is taken to be gone
     * @param again   after so long without an answer something is sent again
     * @param moved   how often the places of the entities are saved
     * @param drift   how much faster than another's a clock may run, as a part of it
     */
    record Times(long ask, long lease, long suspect, long again, long moved, double drift) {
        static final Times DEFAULT = new Times(200, 1_000, 700, 150, 1_000, 0.02);

        long waitFor() {
            return (long) Math.ceil(lease * (1 + drift)) + 1;
        }
    }

    /** What carries messages, and commands to the log. Either can get lost. */
    interface Lines {
        void send(int worker, Message message);

        void submit(Command command);
    }

    /** Told of each step of an entity. */
    interface Watch {
        void ran(Body body, long segment, long epoch);
    }

    /** What this worker is to do with a segment that it owns. */
    private record Wish(int owner, Set<Integer> backups) {
        private Set<Integer> holders() {
            var holders = new TreeSet<>(backups);
            holders.add(owner);
            return holders;
        }
    }

    /** A segment of which this worker has a copy, as its owner, its backup, or to become its backup. */
    private final class Held {
        private final long                 id;
        /** The epoch that the fields below are of. */
        private       long                 epoch;
        private       SegmentCopy          copy;

        // as the owner
        private       boolean              owner;
        /** The changes after {@link #tailFrom}. */
        private       List<Change>         tail     = new ArrayList<>();
        private       long                 tailFrom;
        /** The entities as they are; the copy has them as they were when they were last saved. */
        private final Map<String, Body>    live     = new TreeMap<>();
        /** The last change that each worker has said it has. */
        private final Map<Integer, Long>   acked    = new HashMap<>();
        /** When this worker sent the last question that each has answered. */
        private final Map<Integer, Long>   answered = new HashMap<>();
        /** What was sent to each, and when. */
        private final Map<Integer, Long>   sentUpTo = new HashMap<>();
        private final Map<Integer, Long>   sentAt   = new HashMap<>();
        private       long                 saved;
        private       long                 ownerSince;
        private       long                 lastMoved;
        /** Whether nothing may change any more until the log has decided. */
        private       boolean              still;
        private       Command              submitted;
        /** The backups of the configuration that is submitted, or null. */
        private       Set<Integer>         next;
        private       long                 submittedAt;
        private       int                  candidate = -1;
        private       long                 candidateSince;
        private final Set<Integer>         failed    = new HashSet<>();
        private       Wish                 wish;
        private       long                 wishUntil;
        private final Set<Long>            drained   = new HashSet<>();
        private final Map<Long, Long>      asked     = new HashMap<>();
        private final Map<Long, Long>      transferredAt = new HashMap<>();
        private final Map<Long, Long>      transferredUpTo = new HashMap<>();

        /** The owners that wait to hear what of theirs is safe here, by segment. */
        private final Map<Long, Integer>   toSay     = new HashMap<>();

        // as a backup
        private       long                 lastHeard = now();
        private       boolean              silent;
        private       long                 saidAt;
        private final Map<Integer, Silent> others    = new HashMap<>();

        private Held(long id) {
            this.id = id;
        }

        private Segment segment() {
            return directory.get(id);
        }

        private void change(Change next) {
            copy.apply(next);
            tail.add(next);
        }
    }

    private final int                self;
    private final Clock              clock;
    private final Times              times;
    private final Lines              lines;
    private final Watch              watch;
    private final Set<Broken>        broken;
    private final Directory          directory = new Directory();
    private final TreeMap<Long, Held> held     = new TreeMap<>();
    /** The other workers that can be given backups. */
    private final TreeSet<Integer>   workers   = new TreeSet<>();
    /** When this worker last let an owner of each segment run on: kept also when it has nothing of the segment. */
    private final Map<Long, Long>    lastAnswers = new HashMap<>();
    /** When each segment's present owner here began, for a backup that has not answered yet. */
    private final Map<Long, Long>    began     = new HashMap<>();
    /** Messages of this worker to itself: two of its segments hand entities to each other in the same way. */
    private final ArrayDeque<Message> toSelf   = new ArrayDeque<>();
    private       long               lastTick;

    SegmentWorker(int self, Clock clock, Times times, Lines lines, Watch watch, Set<Broken> broken) {
        this.self = self;
        this.clock = clock;
        this.times = times;
        this.lines = lines;
        this.watch = watch;
        this.broken = broken.isEmpty() ? Set.of() : EnumSet.copyOf(broken);
        this.lastTick = clock.nanoTime();
    }

    private long now() {
        return clock.nanoTime() / 1_000_000;
    }

    private boolean breaks(Broken rule) {
        return broken.contains(rule);
    }

    Directory directory() {
        return directory;
    }

    /** That there is another worker. It may be gone by the time it is asked for anything. */
    void meet(int worker) {
        if (worker != self) {
            workers.add(worker);
        }
    }

    // ---- the log ----

    /** The next command of the log. */
    void decided(Command command) {
        var replaced = directory.apply(command);
        if (command instanceof Directory.Found) {
            directory.segments().stream().filter(s -> s.holds(self)).forEach(s -> {
                var h = new Held(s.id());
                h.copy = new SegmentCopy(s.epoch());
                held.put(s.id(), h);
            });
        }
        if (!replaced.after().isEmpty()) {
            replace(replaced);
        }
        for (var h : List.copyOf(held.values())) {
            var s = h.segment();
            if (s != null && s.epoch() != h.epoch) {
                begin(h, s);
            }
        }
    }

    private void replace(Directory.Replaced replaced) {
        var old = new ArrayList<Held>();
        replaced.before().forEach(b -> {
            var h = held.remove(b.segment());
            if (h != null) {
                old.add(h);
            }
            held.values().stream().filter(o -> o.copy != null).forEach(o -> {
                require(!o.owner || o.segment() == null || o.segment().owner() != self
                        || !o.copy.outbox.containsKey(b.segment()), "a segment went with a transfer to it under way");
                o.copy.forget(b.segment());
            });
        });
        for (var s : replaced.after()) {
            if (!s.holds(self)) {
                continue;
            }
            require(old.size() == replaced.before().size(), "a holder of a new segment has no copy of an old one");
            var h = new Held(s.id());
            h.copy = new SegmentCopy(s.epoch());
            for (int i = 0; i < old.size(); i++) {
                var o = old.get(i);
                var b = replaced.before().get(i);
                require(o.copy.since == b.since() && o.copy.change == b.change(), "a holder has another copy");
                // an entity can stand outside its segment: the half that is nearer has it
                var first = s.from() == replaced.after().getFirst().from();
                var middle = replaced.after().getFirst().to();
                var part = o.copy.part(s.epoch(), at -> replaced.after().size() == 1 || first == at < middle);
                h.copy.entities.putAll(part.entities);
                // a permission given for the old segment is one for the new
                lastAnswers.merge(s.id(), lastAnswers.getOrDefault(o.id, LONG_AGO), Math::max);
                if (o.owner && s.owner() == self) {
                    o.live.forEach((id, body) -> {
                        if (h.copy.entities.containsKey(id)) {
                            h.live.put(id, body);
                        }
                    });
                    o.answered.forEach((w, at) -> h.answered.merge(w, at, Math::min));
                    s.backups().forEach(w -> h.acked.put(w, 0L));
                }
            }
            held.put(s.id(), h);
        }
    }

    /** A new epoch of a segment that this worker holds something of. */
    private void begin(Held h, Segment s) {
        var was = h.owner;
        h.epoch = s.epoch();
        h.silent = false;
        h.others.clear();
        h.lastHeard = now();
        h.still = false;
        h.submitted = null;
        h.next = null;
        h.candidate = -1;
        h.owner = s.owner() == self;
        if (!s.holds(self) || !h.owner && h.copy == null) {
            if (!s.holds(self)) {
                held.remove(h.id);
            }
            h.live.clear();
            return;
        }
        if (!h.owner) {
            h.wish = null;
            h.live.clear();
            h.acked.clear();
            h.answered.clear();
            return;
        }
        require(h.copy != null, "an owner without a copy");
        if (was) {
            h.acked.keySet().retainAll(s.backups());
            h.answered.keySet().retainAll(s.backups());
            if (h.wish != null && h.wish.owner() == self && s.backups().equals(h.wish.backups())) {
                h.wish = null;
            }
            return;
        }
        // a split leaves these as the old segment had them; else the owner is new
        if (h.copy.since != s.epoch()) {
            h.copy = h.copy.copy();
            h.copy.since = s.epoch();
            h.acked.clear();
            h.answered.clear();
            h.live.clear();
        }
        h.ownerSince = s.epoch();
        h.copy.entities.forEach(h.live::putIfAbsent);
        h.tail = new ArrayList<>();
        h.tailFrom = h.copy.change;
        h.saved = -1;
        h.sentAt.clear();
        h.sentUpTo.clear();
        h.failed.clear();
        h.drained.clear();
        h.wish = null;
        h.lastMoved = now();
        s.backups().forEach(b -> h.sentAt.put(b, now() - times.again()));
        began.put(h.id, now());
    }

    // ---- what the world and the operator ask ----

    /** Creates an entity in a segment that this worker owns. For the beginning of the world. */
    void create(Body body) {
        var h = held.get(directory.covering(body.at()).id());
        require(h.owner, "not the owner");
        // as an arrival from nowhere
        h.change(new Arrived(-1, h.copy.had.getOrDefault(-1L, 0L) + 1, body));
        h.live.put(body.id(), body);
    }

    /** Has a segment moved to another worker, which this one then backs up. */
    void give(long segment, int worker) {
        var h = held.get(segment);
        if (h != null && h.owner && worker != self && h.submitted == null) {
            var backups = new TreeSet<Integer>();
            backups.add(self);
            h.segment().backups().stream().filter(b -> b != worker).filter(b -> heard(h, b)).findFirst().ifPresent(
            backups::add);
            h.wish = new Wish(worker, backups);
            h.wishUntil = now() + 5 * times.suspect();
        }
    }

    // ---- the tick ----

    void tick() {
        var nanos = clock.nanoTime();
        var seconds = Math.min((nanos - lastTick) / 1e9, 0.2);
        lastTick = nanos;
        for (var h : List.copyOf(held.values())) {
            if (held.get(h.id) != h) {
                continue;
            }
            if (h.owner) {
                run(h, seconds);
                own(h);
            } else if (h.segment() != null && h.segment().backups().contains(self)) {
                back(h);
            } else if (breaks(Broken.FORGETS_WHAT_IT_WAS_TO_HOLD) && now() - h.lastHeard > 4 * times.suspect()) {
                held.remove(h.id); // the log can still make it a holder: only another epoch ends that
            }
        }
        readOwn();
    }

    private void readOwn() {
        while (!toSelf.isEmpty()) {
            read(self, toSelf.poll());
        }
    }

    /** Whether one of these has lately let this owner run. */
    private boolean permits(Held h, Collection<Integer> backups) {
        var now = now();
        return backups.stream().anyMatch(b -> h.answered.containsKey(b) && now - h.answered.get(b) < times.lease());
    }

    private boolean mayRun(Held h) {
        if (breaks(Broken.RUNS_WITHOUT_PERMISSION)) {
            return true;
        }
        var present = h.segment().backups();
        // without a backup nobody can take the segment over
        return (present.isEmpty() || permits(h, present)) && (h.next == null
                                                              || breaks(Broken.THE_OLD_BACKUPS_COUNT_ALONE)
                                                              || permits(h, h.next));
    }

    private void run(Held h, double seconds) {
        if (h.wish != null && h.still || !mayRun(h)) {
            return;
        }
        var s = h.segment();
        for (var body : List.copyOf(h.live.values())) {
            var at = body.at() + body.speed() * seconds;
            var speed = body.speed();
            var end = directory.segments().stream().mapToDouble(Segment::to).max().orElseThrow();
            if (at < 0 || at >= end) {
                speed = -speed;
                at = Math.clamp(at < 0 ? -at : 2 * end - at, 0, Math.nextDown(end));
            }
            var next = new Body(body.id(), at, speed, body.hops(), body.steps() + 1);
            watch.ran(next, h.id, h.epoch);
            h.live.put(next.id(), next);
            if (s.covers(at) || h.still || s.closing() != null) {
                continue;
            }
            var to = directory.covering(at);
            if (to.closing() == null || breaks(Broken.SPLITS_WITH_TRANSFERS_UNDER_WAY)) {
                h.live.remove(next.id());
                h.change(new Departed(to.id(), h.copy.sent.getOrDefault(to.id(), 0L) + 1, next.gone()));
            }
        }
        if (!h.still && now() - h.lastMoved >= times.moved()) {
            saveMovement(h);
        }
    }

    private void saveMovement(Held h) {
        h.lastMoved = now();
        h.change(new Moved(List.copyOf(h.live.values())));
    }

    /** What an owner does at each tick, and when something has come that may let it go on. */
    private void own(Held h) {
        close(h);
        configure(h);
        save(h);
        transfer(h);
        trim(h);
    }

    /** Those that are to have the copy now. */
    private Set<Integer> keepers(Held h) {
        var keepers = new TreeSet<>(h.segment().backups());
        if (h.next != null) {
            keepers.addAll(h.next);
        }
        if (h.wish != null) {
            keepers.addAll(h.wish.holders());
        }
        if (h.candidate >= 0) {
            keepers.add(h.candidate);
        }
        keepers.remove(self);
        return keepers;
    }

    private void save(Held h) {
        var now = now();
        for (var b : keepers(h)) {
            var has = h.acked.getOrDefault(b, -1L);
            var sent = h.sentUpTo.getOrDefault(b, -1L);
            var since = now - h.sentAt.getOrDefault(b, now - times.ask());
            var lags = has < h.copy.change;
            if (!(since >= times.ask() || lags && (sent < h.copy.change || since >= times.again()))) {
                continue;
            }
            h.sentAt.put(b, now);
            h.sentUpTo.put(b, h.copy.change);
            // what it does not have yet is sent again with the rest: it keeps what it can use
            if (has < h.tailFrom) {
                lines.send(b, new Save(h.id, h.epoch, h.ownerSince, h.copy.change, List.of(), h.copy.copy(),
                                   mayRun(h), now));
            } else {
                lines.send(b, new Save(h.id, h.epoch, h.ownerSince, has, List.copyOf(
                h.tail.subList((int) (has - h.tailFrom), h.tail.size())), null, mayRun(h), now));
            }
        }
    }

    private long most(Held h, Collection<Integer> backups) {
        return backups.stream().mapToLong(b -> h.acked.getOrDefault(b, -1L)).max().orElse(-1);
    }

    /** The last change that is saved: one backup has it, and one of the next configuration if there may be one. */
    private long saved(Held h) {
        var by = most(h, h.segment().backups());
        if (h.next != null && !breaks(Broken.THE_OLD_BACKUPS_COUNT_ALONE)) {
            by = Math.min(by, most(h, h.next));
        }
        h.saved = Math.max(h.saved, by);
        return h.saved;
    }

    /** The changes that all backups have need not be sent again. */
    private void trim(Held h) {
        var all = keepers(h).stream().mapToLong(b -> h.acked.getOrDefault(b, h.tailFrom)).min().orElse(h.copy.change);
        if (all - h.tailFrom > 64) {
            h.tail = new ArrayList<>(h.tail.subList((int) (all - h.tailFrom), h.tail.size()));
            h.tailFrom = all;
        }
    }

    /** Sends what waits in the outbox, as far as it is saved. */
    private void transfer(Held h) {
        if (h.copy.outbox.isEmpty()) {
            return;
        }
        var saved = breaks(Broken.SENDS_BEFORE_IT_IS_SAVED) ? h.copy.change : saved(h);
        h.copy.outbox.forEach((to, bodies) -> {
            // what is not saved is at the end of the tail
            var last = bodies.lastKey();
            for (var i = h.tail.size() - 1; i >= 0 && h.tailFrom + i + 1 > saved; i--) {
                if (h.tail.get(i) instanceof Departed d && d.to() == to) {
                    last = d.number() - 1;
                }
            }
            if (h.tailFrom > saved) {
                return; // a new owner whose backups have not answered yet
            }
            var ready = bodies.headMap(last, true);
            var now = now();
            if (!ready.isEmpty() && (h.transferredUpTo.getOrDefault(to, 0L) < last
                                     || now - h.transferredAt.getOrDefault(to, 0L) >= times.again())) {
                h.transferredUpTo.put(to, last);
                h.transferredAt.put(to, now);
                var there = directory.get(to);
                require(there != null, "a transfer to a segment that is gone");
                pass(there.owner(), new Transfer(to, h.id, new TreeMap<>(ready)));
            }
        });
    }

    private void pass(int worker, Message message) {
        if (worker == self) {
            toSelf.add(message);
        } else {
            lines.send(worker, message);
        }
    }

    // ---- other holders ----

    private boolean heard(Held h, int backup) {
        var last = Math.max(h.answered.getOrDefault(backup, Long.MIN_VALUE), began.getOrDefault(h.id, 0L));
        return now() - last < times.suspect();
    }

    private void submit(Held h, Command command) {
        h.submitted = command;
        h.submittedAt = now();
        lines.submit(command);
    }

    private boolean isCurrent(Directory.Split split) {
        var s = directory.get(split.segment());
        return s != null && s.epoch() == split.epoch();
    }

    private void configure(Held h) {
        var now = now();
        if (h.submitted instanceof Directory.Join join && !(isCurrent(join.left()) && isCurrent(join.right()))) {
            h.submitted = null; // one of the two was taken over: the log can only drop this
            h.still = false;
        }
        if (h.submitted != null) {
            if (now - h.submittedAt >= 2 * times.again()) {
                submit(h, h.submitted);
            }
            return;
        }
        var s = h.segment();
        if (h.wish == null && s.closing() != null && !s.closing().isSplit() && s.closing().partner() < h.id) {
            // the two that are joined need the same holders: this one goes to the other's
            var partner = directory.get(s.closing().partner());
            var wish = new Wish(partner.owner(), partner.backups());
            if (!wish.equals(new Wish(self, s.backups()))) {
                h.wish = wish;
                h.wishUntil = now + times.suspect();
            }
        }
        if (h.wish != null) {
            if (now > h.wishUntil) {
                h.wish = null; // one of them does not answer
                h.still = false;
            } else {
                wished(h, s);
                return;
            }
        }
        replaceBackups(h, s);
    }

    private void wished(Held h, Segment s) {
        var others = new TreeSet<>(h.wish.holders());
        others.remove(self);
        if (h.wish.owner() == self) {
            // each of them needs a copy, also while nothing of a new owner is saved yet
            var least = breaks(Broken.CHOOSES_BACKUPS_WITHOUT_A_COPY) ? saved(h) : Math.max(0, saved(h));
            if (!h.wish.backups().isEmpty() && others.stream().allMatch(b -> h.acked.getOrDefault(b, -1L) >= least)) {
                h.next = h.wish.backups();
                submit(h, new Configure(h.id, h.epoch, self, h.next));
            }
            return;
        }
        // the new owner has to have everything: nothing changes any more
        if (!h.still && others.stream().allMatch(b -> h.acked.getOrDefault(b, -1L) >= h.copy.change - 16
                                                      && now() - h.answered.getOrDefault(b, LONG_AGO) < times.suspect())) {
            saveMovement(h);
            h.still = true;
            h.wishUntil = now() + times.suspect(); // the entities stand meanwhile
        }
        if (h.still && others.stream().allMatch(b -> h.acked.getOrDefault(b, -1L) == h.copy.change)) {
            submit(h, new Configure(h.id, h.epoch, h.wish.owner(), h.wish.backups()));
        }
    }

    /** Puts another worker into the place of a backup that does not answer. */
    private void replaceBackups(Held h, Segment s) {
        if (h.still) {
            return;
        }
        var now = now();
        var good = new TreeSet<Integer>();
        s.backups().stream().filter(b -> heard(h, b)).forEach(good::add);
        if (good.size() == 2) {
            h.candidate = -1;
            h.failed.clear();
            return;
        }
        if (h.candidate >= 0) {
            if (h.acked.getOrDefault(h.candidate, -1L) >= Math.max(0, saved(h)) && h.answered.containsKey(h.candidate)) {
                good.add(h.candidate);
                h.next = good;
                submit(h, new Configure(h.id, h.epoch, self, Set.copyOf(good)));
                return;
            }
            if (now - h.candidateSince < times.suspect()) {
                return;
            }
            h.failed.add(h.candidate);
            h.acked.remove(h.candidate);
            h.answered.remove(h.candidate);
            h.candidate = -1;
        }
        var unknown = new TreeSet<>(workers);
        unknown.removeAll(s.backups());
        unknown.removeAll(h.failed);
        if (!s.backups().isEmpty() && (good.isEmpty() && !h.failed.contains(self) || unknown.isEmpty())) {
            // they may have fallen silent and not taken over: a new epoch has them answer again
            h.failed.clear();
            h.failed.add(self);
            h.next = s.backups();
            submit(h, new Configure(h.id, h.epoch, self, s.backups()));
            return;
        }
        if (unknown.isEmpty()) {
            h.failed.clear();
            return;
        }
        // another one for each segment, so that they spread
        var all = List.copyOf(unknown);
        h.candidate = all.get((int) ((h.id + h.epoch) % all.size()));
        h.candidateSince = now;
        h.acked.remove(h.candidate);
        h.answered.remove(h.candidate);
    }

    // ---- splits and joins ----

    private void close(Held h) {
        var s = h.segment();
        if (s.closing() == null || h.submitted != null || h.wish != null) {
            return;
        }
        var now = now();
        var closing = s.closing();
        var waits = false;
        for (var other : closing.mustDrain()) {
            if (h.drained.contains(other)) {
                continue;
            }
            waits = true;
            if (now - h.asked.getOrDefault(other, now - times.again()) >= times.again()) {
                h.asked.put(other, now);
                pass(directory.get(other).owner(), new AnyLeft(other, h.id, closing.since()));
            }
        }
        if (waits && !h.drained.containsAll(closing.mustDrain()) || !h.copy.outbox.isEmpty()) {
            if (!breaks(Broken.SPLITS_WITH_TRANSFERS_UNDER_WAY)) {
                return;
            }
        }
        if (s.backups().size() < 2 || !s.backups().stream().allMatch(b -> heard(h, b))) {
            h.still = false; // it needs another backup first
            return;
        }
        if (!h.still) {
            saveMovement(h);
            h.still = true;
        }
        if (!ready(h, s)) {
            return;
        }
        var split = new Directory.Split(h.id, h.epoch, h.copy.since, h.copy.change);
        if (closing.isSplit()) {
            submit(h, split);
            return;
        }
        var other = held.get(closing.partner());
        var there = directory.get(closing.partner());
        if (other == null || !other.owner || other.wish != null || !s.backups().equals(there.backups())
            || other.submitted != null || !other.still || !ready(other, there) || h.id > other.id) {
            return;
        }
        var join = new Directory.Join(split, new Directory.Split(other.id, other.epoch, other.copy.since,
                                                                 other.copy.change));
        submit(h, s.to() == there.from() ? join : new Directory.Join(join.right(), join.left()));
        submit(other, h.submitted);
    }

    private boolean ready(Held h, Segment s) {
        return h.still && s.backups().stream().allMatch(b -> h.acked.getOrDefault(b, -1L) == h.copy.change);
    }

    // ---- a backup ----

    private void back(Held h) {
        var now = now();
        if (!h.silent && now - h.lastHeard > times.suspect()) {
            h.silent = true;
            h.saidAt = now - times.again();
        }
        if (!h.silent) {
            return;
        }
        var others = new TreeSet<>(h.segment().backups());
        others.remove(self);
        if (now - h.saidAt >= times.again()) {
            h.saidAt = now;
            var said = said(h);
            others.forEach(b -> lines.send(b, said));
        }
        takeOver(h, others);
    }

    private boolean waited(Held h) {
        return breaks(Broken.TAKES_OVER_WITHOUT_WAITING) || now() - lastAnswers.getOrDefault(h.id, LONG_AGO) >= times.waitFor();
    }

    private Silent said(Held h) {
        return new Silent(h.id, h.epoch, h.copy == null ? -1 : h.copy.since, h.copy == null ? -1 : h.copy.change,
                          waited(h));
    }

    private void takeOver(Held h, Set<Integer> others) {
        if (h.copy == null || !waited(h)) {
            return;
        }
        for (var b : others) {
            var other = h.others.get(b);
            if (breaks(Broken.ONE_BACKUP_TAKES_OVER)) {
                continue;
            }
            if (other == null || !other.waited()) {
                return;
            }
            if (!breaks(Broken.BACKUPS_DO_NOT_SYNC) && (other.since() != h.copy.since
                                                        || other.change() != h.copy.change)) {
                return;
            }
        }
        var now = now();
        if (h.submitted == null || now - h.submittedAt >= 2 * times.again()) {
            submit(h, new Configure(h.id, h.epoch, self, Set.copyOf(others)));
        }
    }

    // ---- messages ----

    void receive(int from, Message message) {
        read(from, message);
        readOwn();
    }

    private void read(int from, Message message) {
        switch (message) {
            case Save save -> save(from, save);
            case Kept kept -> kept(from, kept);
            case Silent silent -> silent(from, silent);
            case Newer newer -> newer(from, newer);
            case Transfer transfer -> transferred(from, transfer);
            case Safe safe -> safe(safe);
            case AnyLeft any -> anyLeft(from, any);
            case NoneLeft none -> {
                var h = held.get(none.segment());
                if (h != null && h.owner && h.segment().closing() != null
                    && h.segment().closing().since() == none.since()) {
                    h.drained.add(none.from());
                    own(h);
                }
            }
        }
    }

    private void save(int from, Save save) {
        var s = directory.get(save.segment());
        if (s == null || s.epoch() != save.epoch() || s.owner() != from) {
            return; // an owner of the past, or one whose epoch this worker has not heard of yet
        }
        var h = held.computeIfAbsent(save.segment(), id -> {
            var made = new Held(id);
            made.epoch = s.epoch();
            return made;
        });
        if (h.silent && !breaks(Broken.BACKUPS_ANSWER_AFTER_AGREEING)) {
            return;
        }
        if (save.whole() != null && (h.copy == null || save.whole().isNewerThan(h.copy))) {
            h.copy = save.whole().copy();
        }
        var fits = h.copy != null && h.copy.since == save.since();
        if (fits && save.after() <= h.copy.change) {
            save.changes().stream().skip(h.copy.change - save.after()).forEach(h.copy::apply);
        }
        // one that sends and gets no answers can't run: to its backups it is as good as silent
        if (save.runs()) {
            h.lastHeard = now();
        }
        lastAnswers.put(h.id, now());
        lines.send(from, new Kept(h.id, save.epoch(), save.since(), fits ? h.copy.change : -1, save.asked()));
    }

    private void kept(int from, Kept kept) {
        var h = held.get(kept.segment());
        if (h == null || !h.owner || kept.epoch() != h.epoch || kept.since() != h.ownerSince
            || !keepers(h).contains(from)) {
            return;
        }
        h.answered.merge(from, kept.asked(), Math::max);
        if (kept.change() >= 0) {
            h.acked.merge(from, kept.change(), Math::max);
        } else {
            h.acked.remove(from);
        }
        sayWhatIsSafe(h);
        own(h);
    }

    private void silent(int from, Silent silent) {
        var h = held.get(silent.segment());
        if (h == null || h.owner || h.epoch != silent.epoch() || h.segment() == null) {
            return;
        }
        h.others.put(from, silent);
        if (!h.silent) {
            return;
        }
        if (h.copy != null && (h.copy.since > silent.since()
                               || h.copy.since == silent.since() && h.copy.change > silent.change())) {
            lines.send(from, new Newer(h.id, h.epoch, h.copy.copy()));
        }
        var others = new TreeSet<>(h.segment().backups());
        others.remove(self);
        if (h.segment().backups().contains(self)) {
            takeOver(h, others);
        }
    }

    private void newer(int from, Newer newer) {
        var h = held.get(newer.segment());
        if (h != null && !h.owner && h.silent && h.epoch == newer.epoch() && newer.copy().isNewerThan(h.copy)
            && !breaks(Broken.BACKUPS_DO_NOT_SYNC)) {
            h.copy = newer.copy().copy();
            lines.send(from, said(h));
        }
    }

    private void transferred(int from, Transfer transfer) {
        var h = held.get(transfer.segment());
        // one that is gone sends nothing; one that this worker has not heard of yet sends again
        if (h == null || !h.owner || h.still || directory.get(transfer.from()) == null) {
            return;
        }
        transfer.bodies().forEach((number, body) -> {
            if (number == h.copy.had.getOrDefault(transfer.from(), 0L) + 1) {
                h.change(new Arrived(transfer.from(), number, body));
                h.live.put(body.id(), body);
            }
        });
        h.toSay.put(transfer.from(), from);
        sayWhatIsSafe(h);
        own(h);
    }

    /** Tells the sources of transfers what they can clear from their outboxes. */
    private void sayWhatIsSafe(Held h) {
        if (h.toSay.isEmpty()) {
            return;
        }
        var saved = breaks(Broken.SAYS_SAFE_BEFORE_IT_IS_SAVED) ? h.copy.change : saved(h);
        if (h.tailFrom > saved) {
            return;
        }
        for (var source : new TreeMap<>(h.toSay).entrySet()) {
            var had = h.copy.had.getOrDefault(source.getKey(), 0L);
            var last = had;
            for (var i = h.tail.size() - 1; i >= 0 && h.tailFrom + i + 1 > saved; i--) {
                if (h.tail.get(i) instanceof Arrived a && a.from() == source.getKey()) {
                    last = a.number() - 1;
                }
            }
            if (last == had) {
                h.toSay.remove(source.getKey());
            }
            if (last > 0) {
                pass(source.getValue(), new Safe(source.getKey(), h.id, last));
            }
        }
    }

    private void safe(Safe safe) {
        var h = held.get(safe.segment());
        if (h == null || !h.owner || h.still) {
            return;
        }
        var waiting = h.copy.outbox.get(safe.by());
        if (waiting != null && waiting.firstKey() <= safe.number()) {
            h.change(new Cleared(safe.by(), safe.number()));
            own(h);
        }
    }

    private void anyLeft(int from, AnyLeft any) {
        var h = held.get(any.segment());
        var closing = directory.get(any.closing());
        // it has to know from the log that the segment is to be replaced, so that it begins no other transfer to it
        if (h != null && h.owner && closing != null && closing.closing() != null
            && closing.closing().since() == any.since() && !h.copy.outbox.containsKey(any.closing())
            && saved(h) >= lastTouch(h, any.closing())) {
            pass(from, new NoneLeft(any.closing(), h.id, any.since()));
        }
    }

    /** The last change of the tail that is about transfers to this segment. */
    private static long lastTouch(Held h, long to) {
        for (var i = h.tail.size() - 1; i >= 0; i--) {
            var change = h.tail.get(i);
            if (change instanceof Cleared c && c.to() == to || change instanceof Departed d && d.to() == to) {
                return h.tailFrom + i + 1;
            }
        }
        return h.tailFrom;
    }

    // ---- for the tests ----

    /** The configurations that it has submitted, or is about to, and that are not decided as far as it knows. */
    List<Configure> intended() {
        var intended = new ArrayList<Configure>();
        for (var h : held.values()) {
            if (h.submitted instanceof Configure c) {
                intended.add(c);
            }
            if (h.owner && h.wish != null) {
                intended.add(new Configure(h.id, h.epoch, h.wish.owner(), h.wish.backups()));
            }
        }
        return intended;
    }

    /** The segments that this worker takes itself to own. */
    List<Long> owned() {
        return held.values().stream().filter(h -> h.owner).map(h -> h.id).toList();
    }

    /** Whether it has a copy of the segment. */
    boolean hasCopy(long segment) {
        return held.containsKey(segment) && held.get(segment).copy != null;
    }

    Set<String> entities(long segment) {
        return Set.copyOf(held.get(segment).live.keySet());
    }

    String describe() {
        var lines = new StringBuilder("worker " + self + " at " + directory.applied());
        held.values().forEach(h -> lines.append("%n   %d epoch %d %s saved %d acked %s still=%s silent=%s submitted=%s wish=%s candidate=%d drained=%s %s".formatted(
        h.id, h.epoch, h.owner ? "owner" : "backup", h.saved, h.acked, h.still, h.silent, h.submitted, h.wish,
        h.candidate, h.drained, h.copy)));
        return lines.toString();
    }
}
