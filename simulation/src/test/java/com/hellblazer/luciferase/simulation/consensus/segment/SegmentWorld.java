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
import com.hellblazer.luciferase.simulation.consensus.segment.SegmentCopy.Body;
import com.hellblazer.luciferase.simulation.consensus.segment.SegmentWorker.Broken;
import com.hellblazer.luciferase.simulation.consensus.segment.SegmentWorker.Times;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;

/**
 * {@link SegmentWorker}s in one thread, on a network and a log that lose, delay, repeat and reorder, with clocks that
 * run at different rates. All of it follows from the seed. A worker can die, stand still, or be cut off, and the log can
 * stand still, before any event.
 * <p>
 * At every step of every entity it is checked that nobody runs it who is behind: in the order of its hops, and within
 * a hop in the order of the epochs of the segment that runs it.
 *
 * @author hal.hildebrand
 */
final class SegmentWorld {

    static final double EDGE = 1_000;
    static final long   TICK = 50_000;
    /** Bytes of an entity's state: the size that RDR-025 counts with. */
    static final int    STATE = 300;

    /** What the network does. Times are in microseconds. */
    record Weather(double lost, double twice, long least, long most, long logLeast, long logMost, double drift) {
        static final Weather CALM  = new Weather(0, 0, 500, 1_500, 100_000, 200_000, 0);
        static final Weather ROUGH = new Weather(0.05, 0.03, 200, 40_000, 50_000, 400_000, 0.01);
    }

    private record Event(long at, long number, int worker, Runnable what) implements Comparable<Event> {
        @Override
        public int compareTo(Event other) {
            return at != other.at ? Long.compare(at, other.at) : Long.compare(number, other.number);
        }
    }

    private record Ran(int hops, long epoch, long segment, int worker) {
        private boolean isBefore(Ran next) {
            return next.hops > hops || next.hops == hops && (next.epoch > epoch
                                                             || next.epoch == epoch && next.segment == segment && next.worker == worker);
        }
    }

    /** One worker, with a clock of its own. */
    private final class Node implements Clock, SegmentWorker.Lines, SegmentWorker.Watch {
        private final int                 id;
        private final double              rate;
        private final long                offset;
        private final SegmentWorker       worker;
        private       int                 heard;
        private       long                standsUntil;
        private       boolean             dead;
        private       boolean             cut;
        private       boolean             deaf;
        /** After it has stood, the log comes to it again only then. */
        private       long                hearsAgain;
        private final ArrayDeque<Runnable> waiting = new ArrayDeque<>();

        private Node(int id) {
            this.id = id;
            this.rate = 1 + weather.drift() * (2 * random.nextDouble() - 1);
            this.offset = random.nextInt(1_000_000_000);
            this.worker = new SegmentWorker(id, this, times, this, this, broken);
        }

        @Override
        public long currentTimeMillis() {
            return nanoTime() / 1_000_000;
        }

        @Override
        public long nanoTime() {
            return offset + (long) (now * 1_000 * rate);
        }

        @Override
        public void send(int to, Message message) {
            messages.merge(message.getClass().getSimpleName(), 1, Integer::sum);
            bytes += size(message);
            var there = nodes.get(to);
            if (there == null || cut || there.cut) {
                return;
            }
            for (int i = random.nextDouble() < weather.twice() ? 2 : 1; i > 0; i--) {
                if (random.nextDouble() >= weather.lost()) {
                    at(between(weather.least(), weather.most()), to, () -> {
                        if (!there.cut && !there.deaf) {
                            there.worker.receive(id, message);
                        }
                    });
                }
            }
        }

        @Override
        public void submit(Command command) {
            if (!cut && random.nextDouble() >= weather.lost()) {
                onTheWay.add(command);
                at(between(weather.logLeast(), weather.logMost()) / 2, 0, () -> decide(command));
            }
        }

        @Override
        public void ran(Body body, long segment, long epoch) {
            var next = new Ran(body.hops(), epoch, segment, id);
            var last = lastRan.put(body.id(), next);
            if (last != null && !last.isBefore(next)) {
                violations.add("%d ms: %s ran as %s after %s".formatted(now / 1_000, body.id(), next, last));
            }
            var gap = now - lastRanAt.getOrDefault(body.id(), now);
            if (last != null && !last.equals(next)) {
                pauses.add(gap);
                if (last.hops() < next.hops()) {
                    hops++;
                }
            }
            lastRanAt.put(body.id(), now);
            var lost = steps.getOrDefault(body.id(), 0L) + 1 - body.steps();
            mostStepsLost = Math.max(mostStepsLost, lost);
            steps.put(body.id(), body.steps());
        }

        private void tick() {
            hear();
            worker.tick();
        }

        /** What of the log has come here by now. */
        private void hear() {
            while (!cut && now >= hearsAgain && heard < log.size() && logAt.get(heard) + lag(heard) <= now) {
                worker.decided(log.get(heard++));
            }
        }

        private long lag(int index) {
            var spread = weather.logMost() - weather.logLeast();
            return weather.logLeast() / 2 + Math.floorMod(31L * index + 17L * id, 97) * spread / 194;
        }

        @Override
        public String toString() {
            return (dead ? "dead " : "") + (cut ? "cut off " : "") + (deaf ? "deaf " : "") + (now < standsUntil ? "standing " : "") + worker.describe();
        }
    }

    final Weather                      weather;
    final Random                       random;
    private final Times                times;
    private final Set<Broken>          broken;
    private final PriorityQueue<Event> events     = new PriorityQueue<>();
    final TreeMap<Integer, Node>       nodes      = new TreeMap<>();
    final List<Command>                log        = new ArrayList<>();
    private final List<Long>           logAt      = new ArrayList<>();
    private final ArrayDeque<Command>  held       = new ArrayDeque<>();
    private final List<Command>        onTheWay   = new ArrayList<>();
    /** What the log says, without delay. */
    final Directory                    truth      = new Directory();
    final Set<String>                  created    = new TreeSet<>();
    private final Map<String, Ran>     lastRan    = new HashMap<>();
    private final Map<String, Long>    lastRanAt  = new HashMap<>();
    private final Map<String, Long>    steps      = new HashMap<>();
    final List<String>                 violations = new ArrayList<>();
    final List<Long>                   pauses     = new ArrayList<>();
    final Map<String, Integer>         messages   = new TreeMap<>();
    /** How often an entity has begun to run in another segment. */
    int                                hops;
    /** What the workers have sent each other. */
    long                               bytes;
    long                               mostStepsLost;
    long                               now;
    private long                       numbers;
    private boolean                    logStands;
    private int                        nextWorker = 1;
    /** How many events have happened. */
    int                                happened;
    /** Called before each event. */
    Runnable                           before     = () -> { };

    SegmentWorld(long seed, Weather weather, Times times, Set<Broken> broken, int workers, int segments, int entities,
                 double speed) {
        this.random = new Random(seed);
        this.weather = weather;
        this.times = times;
        this.broken = broken;
        for (int i = 0; i < workers; i++) {
            start();
        }
        var founded = new ArrayList<Segment>();
        for (int i = 0; i < segments; i++) {
            founded.add(new Segment(0, 0, i * EDGE / segments, (i + 1) * EDGE / segments, 1 + i % workers,
                                    Set.of(1 + (i + 1) % workers, 1 + (i + 2) % workers), null));
        }
        decide(new Directory.Found(founded));
        nodes.values().forEach(n -> n.worker.decided(log.get(n.heard++)));
        for (int i = 0; i < entities; i++) {
            var body = new Body("e" + i, random.nextDouble() * EDGE, (random.nextDouble() * 2 - 1) * speed, 0, 0);
            nodes.get(truth.covering(body.at()).owner()).worker.create(body);
            created.add(body.id());
        }
    }

    /** Starts a worker that holds nothing, and says so to the others. */
    int start() {
        var node = new Node(nextWorker++);
        nodes.values().forEach(n -> {
            n.worker.meet(node.id);
            node.worker.meet(n.id);
        });
        nodes.put(node.id, node);
        at(random.nextInt((int) TICK), node.id, () -> tick(node));
        return node.id;
    }

    private void tick(Node node) {
        node.tick();
        at((long) (TICK / node.rate), node.id, () -> tick(node));
    }

    private long between(long least, long most) {
        return least + (long) (random.nextDouble() * (most - least));
    }

    /** @param worker whose event it is, or 0 */
    private void at(long in, int worker, Runnable what) {
        events.add(new Event(now + in, numbers++, worker, what));
    }

    private void decide(Command command) {
        if (logStands) {
            held.add(command);
            return;
        }
        onTheWay.remove(command);
        log.add(command);
        logAt.add(now);
        truth.apply(command);
    }

    boolean stands(int worker) {
        return now < nodes.get(worker).standsUntil;
    }

    /** The next event. */
    void next() {
        before.run();
        var event = events.poll();
        now = event.at();
        happened++;
        var node = nodes.get(event.worker());
        if (event.worker() == 0) {
            event.what().run();
        } else if (node.dead) {
            return;
        } else if (now < node.standsUntil) {
            // all that comes meanwhile is there when it goes on, in any order
            events.add(new Event(node.standsUntil + random.nextInt(2_000), numbers++, event.worker(), event.what()));
        } else {
            event.what().run();
        }
    }

    void run(long micros) {
        var end = now + micros;
        while (events.peek().at() <= end) {
            next();
        }
    }

    boolean runUntil(long micros, BooleanSupplier done) {
        var end = now + micros;
        while (now < end) {
            run(TICK);
            if (done.getAsBoolean()) {
                return true;
            }
        }
        return false;
    }

    /** About the bytes of a message, with {@link #STATE} for an entity. */
    private static long size(Message message) {
        return 40 + switch (message) {
            case Message.Save save -> 16 + save.changes().stream().mapToLong(SegmentWorld::size).sum()
                                      + (save.whole() == null ? 0 : save.whole().entities.size() * (long) STATE);
            case Message.Kept ignored -> 24;
            case Message.Newer newer -> newer.copy().entities.size() * (long) STATE;
            case Message.Transfer transfer -> transfer.bodies().size() * (STATE + 8L);
            case Message.Silent ignored -> 17;
            case Message.Safe ignored -> 8;
            case Message.AnyLeft ignored -> 8;
            case Message.NoneLeft ignored -> 8;
        };
    }

    private static long size(SegmentCopy.Change change) {
        return switch (change) {
            case SegmentCopy.Departed ignored -> STATE + 16;
            case SegmentCopy.Arrived ignored -> STATE + 16;
            case SegmentCopy.Cleared ignored -> 16;
            case SegmentCopy.Moved moved -> moved.bodies().size() * (long) STATE;
        };
    }

    // ---- faults ----

    void kill(int worker) {
        nodes.get(worker).dead = true;
    }

    boolean lives(int worker) {
        return !nodes.get(worker).dead;
    }

    void stand(int worker, long micros) {
        var node = nodes.get(worker);
        node.standsUntil = now + micros;
        node.hearsAgain = node.standsUntil + random.nextInt(8) * TICK;
    }

    /** Neither the others nor the log can be reached. */
    void cut(int worker, boolean off) {
        nodes.get(worker).cut = off;
    }

    /** What it sends arrives, and nothing comes to it but the log. */
    void deafen(int worker, boolean deaf) {
        nodes.get(worker).deaf = deaf;
    }

    void logStands(boolean stands) {
        logStands = stands;
        while (!stands && !held.isEmpty()) {
            decide(held.poll());
        }
    }

    List<Integer> living() {
        return nodes.values().stream().filter(n -> !n.dead).map(n -> n.id).toList();
    }

    /**
     * Whether the worker can die without two of the three holders of a segment being gone, as the log has them or as it
     * will have them: all segments that it holds, and all configurations that an owner has chosen and that name it or are for one of
     * these, have an owner and two backups that live. They may be cut off, stand, or be behind.
     */
    boolean canSpare(int worker) {
        var undecided = new ArrayList<Configure>();
        onTheWay.stream().filter(c -> c instanceof Configure).forEach(c -> undecided.add((Configure) c));
        nodes.values().stream().filter(n -> !n.dead).forEach(n -> undecided.addAll(n.worker.intended()));
        return truth.segments().stream().filter(s -> s.holds(worker)).allMatch(s -> live(s.owner(), s.backups()))
               && undecided.stream().allMatch(c -> {
            var s = truth.get(c.segment());
            return s == null || s.epoch() != c.epoch()
                   || !s.holds(worker) && c.owner() != worker && !c.backups().contains(worker)
                   || live(c.owner(), c.backups());
        });
    }

    private boolean live(int owner, Set<Integer> backups) {
        return backups.size() == 2 && lives(owner) && backups.stream().allMatch(this::lives);
    }

    boolean isWhole(Segment s) {
        return s.backups().size() == 2 && isUp(s.owner(), s) && s.backups().stream().allMatch(b -> isUp(b, s));
    }

    private boolean isUp(int worker, Segment s) {
        var node = nodes.get(worker);
        return !node.dead && !node.cut && !node.deaf && now >= node.standsUntil && node.worker.directory().applied() == truth.applied()
               && node.worker.hasCopy(s.id());
    }

    void split(long segment, double middle) {
        decide(new Directory.CloseToSplit(segment, middle));
    }

    void join(long left, long right) {
        decide(new Directory.CloseToJoin(left, right));
    }

    void give(long segment, int worker) {
        var s = truth.get(segment);
        if (lives(s.owner())) {
            nodes.get(s.owner()).worker.give(segment, worker);
        }
    }

    // ---- what became of it ----

    /** Whether every segment has an owner and two backups that live, none is to be replaced, and every entity is run. */
    boolean isQuiet() {
        return truth.segments().stream().allMatch(s -> isWhole(s) && s.closing() == null)
               && notRunFor(TICK * 10).isEmpty();
    }

    /** The entities that have not been run for so long. */
    Set<String> notRunFor(long micros) {
        var still = new TreeSet<String>();
        created.forEach(id -> {
            if (now - lastRanAt.getOrDefault(id, Long.MIN_VALUE / 2) > micros) {
                still.add(id);
            }
        });
        return still;
    }

    String describe() {
        var lines = new StringBuilder("at %d ms, %d events, not run %s".formatted(now / 1_000, happened, notRunFor(TICK * 10)));
        truth.segments().forEach(s -> lines.append("%n%s".formatted(s)));
        nodes.values().stream().filter(n -> !n.dead).forEach(n -> lines.append("%n%s".formatted(n)));
        notRunFor(TICK * 10).forEach(e -> lines.append("%n%s was last run at %d ms: %s".formatted(e, lastRanAt.getOrDefault(e, 0L) / 1_000, lastRan.get(e))));
        for (int i = 0; i < log.size(); i++) {
            lines.append("%n%d at %d ms: %s".formatted(i + 1, logAt.get(i) / 1_000, log.get(i)));
        }
        return lines.toString();
    }
}
