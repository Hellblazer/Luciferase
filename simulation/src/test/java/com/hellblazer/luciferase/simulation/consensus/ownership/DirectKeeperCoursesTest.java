/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Random courses of one node that backs up to two of two to four other members, with links cut and healed, members that
 * die, are put out and come back, and answers that take up to six seconds. The log is never late. After everything is
 * back, a new backup of the node's has to be confirmed. The repeat to a full keeper is needed for that: without it
 * courses stand still for good.
 */
@Timeout(60)
class DirectKeeperCoursesTest {

    private static final Logger log     = LoggerFactory.getLogger(DirectKeeperCoursesTest.class);
    private static final long   STEP    = 250;
    /** Steps of trouble, and how long after it a confirmation may take before the course counts as standing still. */
    private static final int    TROUBLE = 360, STILL = 240;
    private static final int    COURSES = 300;
    private static final Digest D       = World.digest("D"), E = World.digest("E"), F = World.digest("F");
    private static final UUID   WORLD   = new UUID(0x5eed, 2);

    /**
     * @param still       courses in which nothing new was confirmed after everything was back
     * @param slowest     the longest wait for it among the others, in milliseconds
     * @param outstanding the most backups that counted against one keeper at once
     * @param held        the most backups of the node that one keeper held at once
     */
    private record Courses(int still, long slowest, int outstanding, int held) {
    }

    private record Letter(long at, long order, Digest from, Digest to, int process, NodeMessage message)
    implements Comparable<Letter> {
        @Override
        public int compareTo(Letter other) {
            return at != other.at ? Long.compare(at, other.at) : Long.compare(order, other.order);
        }
    }

    private static final class Member {
        private final Digest        self;
        private       DirectBackups backups;
        private       long          run    = 1;
        private       int           process;
        private       boolean       alive  = true;
        private       boolean       linked = true;
        private       long          outAt;

        private Member(Digest self) {
            this.self = self;
        }
    }

    private static final class Course {
        private final Random                  random;
        private final Set<DirectBackups.Rule> leftOut;
        private final boolean                 deaths;
        private final TestClock               clock   = new TestClock(1000);
        private final OwnershipMaps           maps    = new OwnershipMaps(WorldKind.DIRECT);
        private final Map<Digest, Member>     others  = new HashMap<>();
        private final List<Member>            order   = new ArrayList<>();
        private final PriorityQueue<Letter>   letters = new PriorityQueue<>();
        private final DirectBackups           node;
        private       long                    height, sequence, letter, tick, now;
        private       int                     most, held;
        /** Up to so much longer than a step an answer takes. */
        private       int                     answers = 5500;
        /** When the log last took a confirmation, and the longest that it has gone without one. */
        private       long                    confirmedAt, gap;

        /** @param count how many other members, or 0 for two to four by chance */
        private Course(long seed, int count, boolean deaths, Set<DirectBackups.Rule> leftOut) {
            this.random = new Random(seed);
            this.deaths = deaths;
            this.leftOut = leftOut;
            this.node = new DirectBackups(A, BackupTimes.DEFAULT, clock, leftOut);
            open(A, 1, List.of(new PlacementEntry(new UUID(0, 1), TetreeKey.create((byte) 2, 0, 0), A)));
            for (var each : List.of(B, C, D, E, F).subList(0, count == 0 ? 2 + random.nextInt(3) : count)) {
                var member = new Member(each);
                others.put(each, member);
                order.add(member);
                member.backups = new DirectBackups(each, BackupTimes.DEFAULT, clock, leftOut);
                open(each, member.run, List.of());
            }
        }

        private void open(Digest self, long run, List<PlacementEntry> seed) {
            apply(new Batch(Batch.DIRECT_FORMAT, new BatchId(self, run, 0), false, seed, null, null, 0, List.of(),
                            List.of(), List.of(), List.of(), List.of(), RegionItems.NONE, Batch.Mark.NONE, 0,
                            seed.isEmpty() ? null : WORLD));
        }

        private void apply(Batch batch) {
            maps.apply(batch, ++height);
            node.applied(maps);
            order.forEach(m -> {
                if (m.backups != null) {
                    m.backups.applied(maps);
                }
            });
        }

        private Set<Digest> view() {
            var view = new LinkedHashSet<Digest>();
            view.add(A);
            order.stream().filter(m -> m.alive).forEach(m -> view.add(m.self));
            return view;
        }

        /** The log puts the member out: the others that are open find it silent. */
        private void putOut(Member dead) {
            var silent = new Silent(dead.self, dead.run, maps.ownership().node(dead.self).orElseThrow().beats());
            var witnesses = new ArrayList<Map.Entry<Digest, Long>>();
            witnesses.add(Map.entry(A, 1L));
            order.stream()
                 .filter(m -> m != dead && maps.ownership().isCurrent(m.self, m.run))
                 .forEach(m -> witnesses.add(Map.entry(m.self, m.run)));
            for (var witness : witnesses) {
                if (!maps.ownership().isEvicted(dead.self)) {
                    apply(new Batch(Batch.DIRECT_FORMAT, new BatchId(witness.getKey(), witness.getValue(), ++sequence),
                                    false, List.of(), null, 0, List.of(), List.of(), List.of(), List.of(),
                                    List.of(silent), RegionItems.NONE, 0));
                }
            }
        }

        private void die(Member member) {
            member.alive = false;
            member.backups = null;
            member.outAt = now + 2000 + random.nextInt(18000);
        }

        private void comeBack(Member member) {
            member.alive = true;
            member.process++;
            member.run++;
            member.backups = new DirectBackups(member.self, BackupTimes.DEFAULT, clock, leftOut);
            open(member.self, member.run, List.of());
        }

        private void trouble() {
            for (var member : order) {
                if (member.alive) {
                    if (random.nextInt(40) == 0) {
                        member.linked = !member.linked;
                    }
                    if (deaths && random.nextInt(200) == 0) {
                        die(member);
                    }
                } else if (random.nextInt(80) == 0) {
                    comeBack(member);
                } else if (now >= member.outAt && !maps.ownership().isEvicted(member.self)) {
                    putOut(member);
                }
            }
        }

        private void post(long at, Digest from, Digest to, Member other, NodeMessage message) {
            if (other.linked && other.alive) {
                letters.add(new Letter(at, ++letter, from, to, other.process, message));
            }
        }

        private void deliver() {
            while (!letters.isEmpty() && letters.peek().at() <= now) {
                var l = letters.poll();
                var other = others.get(l.from().equals(A) ? l.to() : l.from());
                if (!other.linked || !other.alive || other.process != l.process()) {
                    continue;
                }
                switch (l.message()) {
                    case Backup backup -> {
                        long delay = STEP + (answers == 0 ? 0 : random.nextInt(answers));
                        for (var send : other.backups.keep(A, backup, other.run, maps)) {
                            post(now + delay, other.self, A, other, send.message());
                        }
                    }
                    case BackupKept kept -> node.kept(l.from(), kept, maps);
                    default -> fail("not expected: " + l.message());
                }
            }
        }

        private void step() {
            now += STEP;
            clock.advance(STEP);
            deliver();
            if (node.due(1, maps, view())) {
                var backup = new Backup(A, 1, new BackupName(++tick, height), List.of(), List.of(), List.of());
                for (var send : node.made(backup, maps, view())) {
                    post(now + STEP, A, send.target(), others.get(send.target()), send.message());
                }
            }
            var candidate = node.confirmed(1);
            if (candidate.name() != null
                && maps.ownership().confirmed(A, 1).filter(n -> n.tick() >= candidate.name().tick()).isEmpty()
                && maps.refusalOfKeepers(A, candidate.keepers()).isEmpty()) {
                apply(new Batch(Batch.DIRECT_FORMAT, new BatchId(A, 1, ++sequence), false, List.of(), null, 0, List.of(),
                                List.of(), List.of(), List.of(), List.of(),
                                new RegionItems(candidate.name(), candidate.keepers(), List.of(), null, List.of()), 0));
                confirmedAt = now;
            }
            gap = Math.max(gap, now - confirmedAt);
            for (var member : order) {
                most = Math.max(most, node.outstanding(member.self, maps));
                if (member.backups != null) {
                    held = Math.max(held, member.backups.held(A, 1));
                }
            }
        }

        private void pass(int steps) {
            for (int i = 0; i < steps; i++) {
                step();
            }
        }

        private long confirmedTick() {
            return maps.ownership().confirmed(A, 1).map(BackupName::tick).orElse(0L);
        }

        /** How long after everything is back a backup made since then is confirmed, or -1 if it never is. */
        private long run() {
            for (int i = 0; i < TROUBLE; i++) {
                trouble();
                step();
            }
            for (var member : order) {
                member.linked = true;
                if (!member.alive) {
                    comeBack(member);
                }
            }
            long back = now, before = tick;
            for (int i = 0; i < STILL; i++) {
                step();
                if (confirmedTick() > before) {
                    return now - back;
                }
            }
            return -1;
        }
    }

    private static Courses courses(int count, boolean deaths, Set<DirectBackups.Rule> leftOut) {
        int still = 0, most = 0, held = 0;
        long slowest = 0;
        for (int seed = 0; seed < COURSES; seed++) {
            var course = new Course(seed, count, deaths, leftOut);
            long took = course.run();
            if (took < 0) {
                still++;
            }
            slowest = Math.max(slowest, took);
            most = Math.max(most, course.most);
            held = Math.max(held, course.held);
        }
        var courses = new Courses(still, slowest, most, held);
        log.info("{} courses, {} others, deaths {}, without {}: {}", COURSES, count == 0 ? "2-4" : count, deaths,
                 leftOut, courses);
        return courses;
    }

    private static Set<DirectBackups.Rule> all() {
        return EnumSet.noneOf(DirectBackups.Rule.class);
    }

    @Test
    void afterEverythingIsBackANewBackupIsConfirmedInEveryCourse() {
        var courses = courses(0, true, all());
        assertEquals(0, courses.still());
        assertTrue(courses.slowest() <= 20_000, () -> "slowest " + courses.slowest());
    }

    @Test
    void coursesStandStillWhileNothingIsRepeatedToAFullKeeper() {
        assertTrue(courses(0, true, EnumSet.of(DirectBackups.Rule.REPEATS_WHILE_FULL)).still() > 0);
    }

    /**
     * With links alone cut, so that no run ends: a keeper holds at most the confirmed backup, four more, and one for each
     * further member.
     */
    private static void heldWhileNoRunEnds(int others) {
        var courses = courses(others, false, all());
        assertEquals(0, courses.still());
        assertEquals(3 + others, courses.held());
    }

    @Test
    void aKeeperHoldsAtMostFiveBackupsOfANodeWithTwoOtherMembers() {
        heldWhileNoRunEnds(2);
    }

    @Test
    void aKeeperHoldsAtMostSixBackupsOfANodeWithThreeOtherMembers() {
        heldWhileNoRunEnds(3);
    }

    @Test
    void aKeeperHoldsAtMostSevenBackupsOfANodeWithFourOtherMembers() {
        heldWhileNoRunEnds(4);
    }

    /**
     * The second keeper is cut off for 5 s and the third takes its place; 20 s after it is back, the third is cut off for
     * a minute. The first two are reachable all that time, so the second has to be tried again.
     */
    @Test
    void aKeeperThatWasSilentIsTriedAgain() {
        var course = new Course(0, 3, false, all());
        course.answers = 0;
        var keepers = Backups.ranked(A, List.of(B, C, D)).stream().map(course.others::get).toList();
        course.pass(20);
        keepers.get(1).linked = false;
        course.pass(20);
        keepers.get(1).linked = true;
        course.pass(80);
        course.gap = 0;
        keepers.get(2).linked = false;
        course.pass(240);
        assertTrue(course.gap <= 5000, () -> "without a confirmation for " + course.gap + " ms");
    }

    /**
     * Never more than so many links are cut at once, each for 1 to 30 s, and no run ends, so that two members can be
     * reached all the time: the log is not left without a confirmation for long.
     */
    private static void linksCut(int others, int atOnce) {
        long worst = 0;
        int over = 0, held = 0;
        for (int seed = 0; seed < COURSES; seed++) {
            var course = new Course(seed, others, false, all());
            course.answers = 0;
            course.pass(20);
            course.gap = 0;
            var back = new HashMap<Member, Integer>();
            for (int step = 0; step < 900; step++) {
                for (var member : course.order) {
                    if (back.getOrDefault(member, -1) == step) {
                        member.linked = true;
                        back.remove(member);
                    }
                }
                if (back.size() < atOnce && course.random.nextInt(8) == 0) {
                    var member = course.order.get(course.random.nextInt(others));
                    if (member.linked) {
                        member.linked = false;
                        back.put(member, step + 4 + course.random.nextInt(117));
                    }
                }
                course.step();
            }
            worst = Math.max(worst, course.gap);
            over += course.gap > 9000 ? 1 : 0;
            held = Math.max(held, course.held);
        }
        log.info("{} courses of links cut, {} others, {} at once: longest without a confirmation {} ms, over 9 s {}, "
                 + "held {}", COURSES, others, atOnce, worst, over, held);
        long longest = worst;
        int most = held;
        assertTrue(longest <= 10_000, () -> "without a confirmation for " + longest + " ms");
        assertTrue(most <= 3 + others, () -> "held " + most);
    }

    @Test
    void withOneLinkOfThreeCutAtATimeTheConfirmationsGoOn() {
        linksCut(3, 1);
    }

    @Test
    void withOneLinkOfFourCutAtATimeTheConfirmationsGoOn() {
        linksCut(4, 1);
    }

    @Test
    void withTwoLinksOfFourCutAtATimeTheConfirmationsGoOn() {
        linksCut(4, 2);
    }

    @Test
    void withTwoLinksOfFiveCutAtATimeTheConfirmationsGoOn() {
        linksCut(5, 2);
    }
}
