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

import java.util.ArrayDeque;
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
import java.util.stream.LongStream;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Random courses of one node that backs up to two of two to four other members, with links cut and healed, members that
 * die, are put out and come back, and answers that take up to six seconds. Where a course says so, the log reaches the
 * node late, and a member that comes back still holds what it held. After everything is back, a new backup of the node's
 * has to be confirmed. The repeat to a full keeper is needed for that: without it courses stand still for good.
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
     * @param overHeld    the most by which a keeper held more than the other members and four more
     * @param overOwn     the most by which the node held more copies than its bound where one keeper may be wanted
     */
    private record Courses(int still, long slowest, int outstanding, int held, int overHeld, long overOwn) {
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
        /** The maps that the node has: the log's, or older ones while the log is late. */
        private final OwnershipMaps           mine    = new OwnershipMaps(WorldKind.DIRECT);
        private final ArrayDeque<Batch>       unread  = new ArrayDeque<>();
        private       long                    read, lateUntil, own;
        /** Up to so many seconds the log reaches the node late. */
        private       int                     late;
        /** A member that comes back holds what it held. */
        private       boolean                 memory;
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
            unread.add(batch);
            read();
            order.forEach(m -> {
                if (m.backups != null) {
                    m.backups.applied(maps);
                }
            });
        }

        /** The node applies what the log has, unless the log is late for it. */
        private void read() {
            if (now < lateUntil) {
                return;
            }
            while (!unread.isEmpty()) {
                mine.apply(unread.poll(), ++read);
                node.applied(mine);
            }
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
            if (!memory) {
                member.backups = null;
            }
            member.outAt = now + 2000 + random.nextInt(18000);
        }

        private void comeBack(Member member) {
            member.alive = true;
            member.process++;
            member.run++;
            if (!memory) {
                member.backups = new DirectBackups(member.self, BackupTimes.DEFAULT, clock, leftOut);
            }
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
                    case BackupKept kept -> node.kept(l.from(), kept, mine);
                    default -> fail("not expected: " + l.message());
                }
            }
        }

        private void step() {
            now += STEP;
            clock.advance(STEP);
            if (late > 0 && now >= lateUntil && random.nextInt(40) == 0) {
                lateUntil = now + 1000L * (1 + random.nextInt(late));
            }
            read();
            deliver();
            if (node.due(1, mine, view())) {
                var backup = new Backup(A, 1, new BackupName(++tick, read), List.of(), List.of(), List.of());
                for (var send : node.made(backup, mine, view())) {
                    post(now + STEP, A, send.target(), others.get(send.target()), send.message());
                }
            }
            var candidate = node.confirmed(1);
            if (candidate.name() != null && takes(mine, candidate) && takes(maps, candidate)) {
                apply(new Batch(Batch.DIRECT_FORMAT, new BatchId(A, 1, ++sequence), false, List.of(), null, 0, List.of(),
                                List.of(), List.of(), List.of(), List.of(),
                                new RegionItems(candidate.name(), candidate.keepers(), List.of(), null, List.of()), 0));
                confirmedAt = now;
            }
            gap = Math.max(gap, now - confirmedAt);
            own = Math.max(own, LongStream.rangeClosed(1, tick).filter(t -> node.own(1, t).isPresent()).count());
            for (var member : order) {
                most = Math.max(most, node.outstanding(member.self, mine));
                if (member.backups != null) {
                    held = Math.max(held, member.backups.held(A, 1));
                }
            }
        }

        /** Whether these maps take a confirmation of that candidate, and have none so new. */
        private boolean takes(OwnershipMaps of, SubmitRule.Confirmed candidate) {
            return of.ownership().confirmed(A, 1).filter(n -> n.tick() >= candidate.name().tick()).isEmpty()
                   && of.refusalOfKeepers(A, candidate.keepers()).isEmpty();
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
            late = 0;
            lateUntil = 0;
            read();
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
        return courses(count, deaths, 0, false, leftOut);
    }

    private static Courses courses(int count, boolean deaths, int late, boolean memory,
                                   Set<DirectBackups.Rule> leftOut) {
        int still = 0, most = 0, held = 0, overHeld = Integer.MIN_VALUE;
        long slowest = 0, overOwn = Long.MIN_VALUE;
        for (int seed = 0; seed < COURSES; seed++) {
            var course = new Course(seed, count, deaths, leftOut);
            course.late = late;
            course.memory = memory;
            long took = course.run();
            if (took < 0) {
                still++;
            }
            slowest = Math.max(slowest, took);
            most = Math.max(most, course.most);
            held = Math.max(held, course.held);
            int n = course.order.size();
            overHeld = Math.max(overHeld, course.held - (n + 4));
            overOwn = Math.max(overOwn, course.own - (n * (n + 7) / 2 + 1));
        }
        var courses = new Courses(still, slowest, most, held, overHeld, overOwn);
        log.info("{} courses, {} others, deaths {}, log late up to {} s, memory kept {}, without {}: {}", COURSES,
                 count == 0 ? "2-4" : count, deaths, late, memory, leftOut, courses);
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
     * The log reaches the node up to a minute late, and the keepers have it at once. No run ends: a keeper holds no more
     * than while the log is in time.
     */
    private static void heldWhileTheLogIsLate(int others) {
        var courses = courses(others, false, 60, false, all());
        assertEquals(0, courses.still());
        assertTrue(courses.held() <= 3 + others, () -> "held " + courses.held());
    }

    @Test
    void aKeeperHoldsNoMoreOfANodeWithTwoOtherMembersForALateLog() {
        heldWhileTheLogIsLate(2);
    }

    @Test
    void aKeeperHoldsNoMoreOfANodeWithFourOtherMembersForALateLog() {
        heldWhileTheLogIsLate(4);
    }

    /**
     * Members die, are put out and come back, some or all of the time with what they held, with the log in time or late
     * for the node. However many runs end, a keeper holds at most the confirmed backup, four more and one for each
     * further member, and one more where only one keeper was wanted at times.
     */
    private static void heldThroughRunsThatEnd(int late, boolean memory) {
        var courses = courses(0, true, late, memory, all());
        assertEquals(0, courses.still());
        assertTrue(courses.slowest() <= 20_000, () -> "slowest " + courses.slowest());
        assertTrue(courses.overHeld() <= 0, () -> "a keeper held " + courses.overHeld() + " too many");
        assertTrue(courses.overOwn() <= 0, () -> "the node held " + courses.overOwn() + " too many");
    }

    @Test
    void membersThatComeBackWithTheirMemoryAddNothingToWhatIsHeld() {
        heldThroughRunsThatEnd(0, true);
    }

    @Test
    void membersThatComeBackAddNothingToWhatIsHeldForALateLog() {
        heldThroughRunsThatEnd(60, false);
    }

    @Test
    void membersThatComeBackWithTheirMemoryAddNothingToWhatIsHeldForALateLog() {
        heldThroughRunsThatEnd(60, true);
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
