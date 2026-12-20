package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-024 step 1a (Luciferase-1510l): {@link BubbleBoundsTracker} rebuilds a bubble's bounds when
 * they are read, not on every move or remove. {@code bounds()} values stay what they were.
 * <p>
 * Two kinds of test. The value tests compare the tracker with {@link Reference}, an independent
 * restatement of the rule the tracker followed before this change (an add expands the current box
 * and keeps its root key; a move or remove rebuilds the box from every position), over seeded
 * random sequences. The work tests count rebuilds through the package-private
 * {@code rebuildCount()} probe and never measure time.
 * <p>
 * Positions are multiples of 1/8, so sums of them are exact in a double and the order the tracker
 * visits its entities in cannot change a centroid.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class BubbleBoundsTrackerRebuildOnReadTest {

    private static final byte COARSE = 10;  // cell edge 2048: root keys rarely change
    private static final byte FINE = 18;    // cell edge 8: root keys change as entities move

    // ---- work: no rebuild per move, one per read ----

    @Test
    void movesWithoutAReadRebuildNothing() {
        var tracker = new BubbleBoundsTracker(FINE);
        var rnd = new Random(1);
        for (int i = 0; i < 50; i++) {
            tracker.onEntityAdded("e" + i, randomPoint(rnd, FINE));
        }
        assertEquals(0, tracker.rebuildCount(), "adds expand the box and rebuild nothing");

        for (int i = 0; i < 1000; i++) {
            tracker.onEntityMoved("e" + (i % 50), null, randomPoint(rnd, FINE));
        }
        assertEquals(0, tracker.rebuildCount(), "1000 moves with no read must not rebuild");

        assertNotNull(tracker.bounds());
        assertEquals(1, tracker.rebuildCount(), "the first read rebuilds once");
        tracker.bounds();
        tracker.bounds();
        assertEquals(1, tracker.rebuildCount(), "a read of an up-to-date box rebuilds nothing");
    }

    @Test
    void removesWithoutAReadRebuildNothing() {
        var tracker = new BubbleBoundsTracker(FINE);
        var rnd = new Random(2);
        for (int i = 0; i < 50; i++) {
            tracker.onEntityAdded("e" + i, randomPoint(rnd, FINE));
        }
        for (int i = 0; i < 49; i++) {
            tracker.onEntityRemoved("e" + i);
        }
        assertEquals(0, tracker.rebuildCount(), "49 removes with no read must not rebuild");
        assertNotNull(tracker.bounds());
        assertEquals(1, tracker.rebuildCount());
    }

    @Test
    void eachReadAfterAMoveRebuildsOnce() {
        var tracker = new BubbleBoundsTracker(FINE);
        var rnd = new Random(3);
        tracker.onEntityAdded("a", randomPoint(rnd, FINE));
        tracker.onEntityAdded("b", randomPoint(rnd, FINE));
        for (int i = 1; i <= 10; i++) {
            tracker.onEntityMoved("a", null, randomPoint(rnd, FINE));
            tracker.onEntityMoved("b", null, randomPoint(rnd, FINE));
            tracker.bounds();
            tracker.bounds();
            assertEquals(i, tracker.rebuildCount(), "one rebuild per read that follows moves");
        }
    }

    @Test
    void centroidAfterMovesRebuildsNothing() {
        var tracker = new BubbleBoundsTracker(FINE);
        tracker.onEntityAdded("a", new Point3f(10, 10, 10));
        tracker.onEntityAdded("b", new Point3f(30, 10, 10));
        tracker.onEntityMoved("b", null, new Point3f(50, 10, 10));
        var c = tracker.centroid();
        assertNotNull(c);
        assertEquals(30.0, c.x, 1e-9);
        assertEquals(0, tracker.rebuildCount(), "centroid comes from positions and needs no rebuilt box");
    }

    @Test
    void addAfterMoveRebuildsOnceBeforeTheAdd() {
        var tracker = new BubbleBoundsTracker(FINE);
        tracker.onEntityAdded("a", new Point3f(10, 10, 10));
        tracker.onEntityAdded("b", new Point3f(20, 10, 10));
        tracker.onEntityMoved("b", null, new Point3f(300, 200, 100));
        assertEquals(0, tracker.rebuildCount());

        tracker.onEntityAdded("c", new Point3f(40, 10, 10));
        assertEquals(1, tracker.rebuildCount(), "an add on a stale box rebuilds it first");
        tracker.onEntityAdded("d", new Point3f(50, 10, 10));
        tracker.bounds();
        assertEquals(1, tracker.rebuildCount(), "adds on an up-to-date box rebuild nothing");
    }

    @Test
    void explicitRecalculateRebuildsNowAndLeavesTheBoxUpToDate() {
        var tracker = new BubbleBoundsTracker(FINE);
        tracker.onEntityAdded("a", new Point3f(10, 10, 10));
        tracker.onEntityMoved("a", null, new Point3f(60, 10, 10));
        tracker.recalculateBounds();
        assertEquals(1, tracker.rebuildCount());
        tracker.bounds();
        assertEquals(1, tracker.rebuildCount(), "the read after recalculateBounds() has nothing left to rebuild");
    }

    // ---- value: same bounds() as before ----

    @Test
    void freshTrackerHasNoBoundsTheFirstAddStartsThemAndLaterAddsKeepTheirKey() {
        // Luciferase-59ui2: a fresh tracker used to start at the level root cell, so every bubble's bounds shared it
        var tracker = new BubbleBoundsTracker(COARSE);
        assertNull(tracker.bounds(), "no entity, no bounds");
        assertNull(tracker.centroid());
        var p = new Point3f(100, 200, 300);
        tracker.onEntityAdded("a", p);
        var first = BubbleBounds.fromEntityPositions(java.util.List.of(p), COARSE);
        assertEquals(first, tracker.bounds(), "the first entity's box");
        var q = new Point3f(150, 220, 330);
        tracker.onEntityAdded("b", q);
        assertEquals(first.expand(q), tracker.bounds(), "a later add expands the box and keeps its root key");
    }

    @Test
    void boundsOfTwoSeparatedBubblesDoNotOverlap() {
        // Luciferase-59ui2: before, both started at the level-10 root cell and overlapped whatever they held
        var a = new BubbleBoundsTracker(COARSE);
        var b = new BubbleBoundsTracker(COARSE);
        a.onEntityAdded("a1", new Point3f(10, 10, 10));
        a.onEntityAdded("a2", new Point3f(20, 20, 20));
        b.onEntityAdded("b1", new Point3f(500, 500, 500));
        b.onEntityAdded("b2", new Point3f(520, 520, 520));
        assertFalse(a.bounds().overlaps(b.bounds()), "boxes of entities 480 units apart must not overlap");
        assertTrue(a.bounds().contains(new Point3f(15, 15, 15)));
        assertFalse(a.bounds().contains(new Point3f(500, 500, 500)));
    }

    @Test
    void moveThenAddMatchesTheEagerRule() {
        for (byte level : new byte[]{COARSE, FINE}) {
            var tracker = new BubbleBoundsTracker(level);
            var ref = new Reference(level);
            for (var e : new String[]{"a", "b", "c"}) {
                var p = fixedPoint(e, level);
                tracker.onEntityAdded(e, p);
                ref.add(e, p);
            }
            var keptKey = tracker.bounds().rootKey();  // the key the adds kept: that of the first entity's box
            // a move far enough that the rebuilt box has another root key than the one the adds kept
            var far = new Point3f(level == FINE ? 390 : 5000, level == FINE ? 390 : 5000, level == FINE ? 390 : 5000);
            tracker.onEntityMoved("c", null, far);
            ref.move("c", far);
            var extra = fixedPoint("d", level);
            tracker.onEntityAdded("d", extra);
            ref.add("d", extra);

            assertMatches(ref, tracker, "move then add, level " + level);
            if (level == FINE) {
                assertNotEquals(keptKey, tracker.bounds().rootKey(), "premise: the move changed the root key");
            }
        }
    }

    @Test
    void removeThenAddMatchesTheEagerRule() {
        for (byte level : new byte[]{COARSE, FINE}) {
            var tracker = new BubbleBoundsTracker(level);
            var ref = new Reference(level);
            for (var e : new String[]{"a", "b", "c", "d"}) {
                var p = fixedPoint(e, level);
                tracker.onEntityAdded(e, p);
                ref.add(e, p);
            }
            tracker.onEntityRemoved("d");
            ref.remove("d");
            tracker.onEntityRemoved("a");
            ref.remove("a");
            var extra = new Point3f(level == FINE ? 380 : 5500, 12, 12);
            tracker.onEntityAdded("e", extra);
            ref.add("e", extra);

            assertMatches(ref, tracker, "remove then add, level " + level);
        }
    }

    @Test
    void emptiedBubbleReturnsNullAndRecoversOnAdd() {
        var tracker = new BubbleBoundsTracker(FINE);
        tracker.onEntityAdded("a", new Point3f(10, 10, 10));
        tracker.onEntityMoved("a", null, new Point3f(90, 10, 10));
        tracker.onEntityRemoved("a");
        assertNull(tracker.bounds(), "move then remove of the only entity, read after");
        assertNull(tracker.centroid());

        tracker.onEntityAdded("b", new Point3f(20, 20, 20));
        tracker.onEntityRemoved("b");
        tracker.onEntityAdded("c", new Point3f(70, 70, 70));
        tracker.onEntityRemoved("c");
        assertNull(tracker.bounds(), "remove, add, remove, read after");

        var p = new Point3f(40, 40, 40);
        tracker.onEntityAdded("d", p);
        assertEquals(BubbleBounds.fromEntityPositions(java.util.List.of(p), FINE), tracker.bounds(),
                     "an add to an emptied bubble builds the box from that one position");
    }

    @Test
    void emptiedBubbleWithoutAReadBetweenStaysNull() {
        var tracker = new BubbleBoundsTracker(FINE);
        tracker.onEntityAdded("a", new Point3f(10, 10, 10));
        tracker.onEntityAdded("b", new Point3f(80, 10, 10));
        tracker.onEntityMoved("a", null, new Point3f(15, 10, 10));
        tracker.onEntityRemoved("a");
        tracker.onEntityRemoved("b");
        assertNull(tracker.bounds());
    }

    @Test
    void randomSequencesAtFineLevelMatchTheEagerRule() {
        int adds = 0, addsAfterStale = 0;
        var rootKeys = new HashSet<TetreeKey<?>>();
        for (long seed = 1; seed <= 25; seed++) {
            var tracker = new BubbleBoundsTracker(FINE);
            var counts = runSequence(tracker, new Reference(FINE), seed, FINE, 400, rootKeys);
            adds += counts[0];
            addsAfterStale += counts[1];
        }
        assertTrue(addsAfterStale > 100, "non-vacuity: adds that follow a move or remove, got " + addsAfterStale);
        assertTrue(rootKeys.size() > 5, "non-vacuity: root keys seen across reads, got " + rootKeys.size());
        assertTrue(adds > addsAfterStale);
    }

    @Test
    void randomSequencesAtCoarseLevelMatchTheEagerRule() {
        var rootKeys = new HashSet<TetreeKey<?>>();
        int addsAfterStale = 0;
        for (long seed = 100; seed <= 124; seed++) {
            var tracker = new BubbleBoundsTracker(COARSE);
            addsAfterStale += runSequence(tracker, new Reference(COARSE), seed, COARSE, 400, rootKeys)[1];
        }
        assertTrue(addsAfterStale > 100, "non-vacuity, got " + addsAfterStale);
    }

    @Test
    void readingRarelyGivesTheSameValuesAsReadingAfterEveryOperation() {
        // Same operations, different read schedules: values read must agree with the reference.
        for (long seed = 200; seed < 210; seed++) {
            for (int readEvery : new int[]{1, 7, 1000}) {
                var tracker = new BubbleBoundsTracker(FINE);
                var ref = new Reference(FINE);
                var rnd = new Random(seed);
                for (int i = 0; i < 300; i++) {
                    step(tracker, ref, rnd, FINE);
                    if (i % readEvery == 0) {
                        assertMatches(ref, tracker, "seed " + seed + " op " + i);
                    }
                }
                assertMatches(ref, tracker, "seed " + seed + " every " + readEvery + " final");
            }
        }
    }

    @Test
    void moveOfAnUnknownIdRecordsItsPositionLikeAnAdd() {
        for (byte level : new byte[]{COARSE, FINE}) {
            var tracker = new BubbleBoundsTracker(level);
            var ref = new Reference(level);
            var p = fixedPoint("q", level);
            tracker.onEntityMoved("ghost", null, p);  // never added
            ref.move("ghost", p);
            assertMatches(ref, tracker, "unknown-id move on a fresh tracker, level " + level);

            var q = fixedPoint("t", level);
            tracker.onEntityAdded("a", q);
            ref.add("a", q);
            var r = fixedPoint("w", level);
            tracker.onEntityMoved("ghost2", null, r);
            ref.move("ghost2", r);
            assertMatches(ref, tracker, "unknown-id move after an add, level " + level);
        }
    }

    @Test
    void removeOfAnUnknownIdMatchesTheEagerRule() {
        for (byte level : new byte[]{COARSE, FINE}) {
            var fresh = new BubbleBoundsTracker(level);
            var freshRef = new Reference(level);
            fresh.onEntityRemoved("nobody");
            freshRef.remove("nobody");
            assertNull(freshRef.expected(), "premise: a rebuild from no entities is null");
            assertMatches(freshRef, fresh, "unknown-id remove on a fresh tracker, level " + level);

            var tracker = new BubbleBoundsTracker(level);
            var ref = new Reference(level);
            for (var e : new String[]{"a", "b", "c"}) {
                tracker.onEntityAdded(e, fixedPoint(e, level));
                ref.add(e, fixedPoint(e, level));
            }
            tracker.onEntityRemoved("nobody");
            ref.remove("nobody");
            assertMatches(ref, tracker, "unknown-id remove with entities held, level " + level);
        }
    }

    @Test
    void addOfAnIdAlreadyPresentReplacesItsPositionAndOnlyGrowsTheBox() {
        for (byte level : new byte[]{COARSE, FINE}) {
            var tracker = new BubbleBoundsTracker(level);
            var ref = new Reference(level);
            tracker.onEntityAdded("a", fixedPoint("a", level));
            ref.add("a", fixedPoint("a", level));
            tracker.onEntityAdded("b", fixedPoint("b", level));
            ref.add("b", fixedPoint("b", level));
            var far = new Point3f(level == FINE ? 380 : 5000, 15, 15);
            tracker.onEntityAdded("a", far);
            ref.add("a", far);
            assertMatches(ref, tracker, "duplicate add, level " + level);
            // and after a move the rebuilt box uses the replaced position, not the original one
            tracker.onEntityMoved("b", null, fixedPoint("c", level));
            ref.move("b", fixedPoint("c", level));
            assertMatches(ref, tracker, "duplicate add then move, level " + level);
        }
    }

    @Test
    void recalculateBoundsOnFreshAndEmptiedTrackersMatchesTheEagerRule() {
        for (byte level : new byte[]{COARSE, FINE}) {
            var fresh = new BubbleBoundsTracker(level);
            var freshRef = new Reference(level);
            fresh.recalculateBounds();
            freshRef.recalculate();
            assertNull(freshRef.expected(), "premise: a rebuild from no entities is null");
            assertMatches(freshRef, fresh, "recalculate on a fresh tracker, level " + level);
            assertEquals(0, fresh.rebuildCount(), "a rebuild with no entities builds no box");

            var tracker = new BubbleBoundsTracker(level);
            var ref = new Reference(level);
            tracker.onEntityAdded("a", fixedPoint("a", level));
            ref.add("a", fixedPoint("a", level));
            tracker.onEntityRemoved("a");
            ref.remove("a");
            tracker.recalculateBounds();
            ref.recalculate();
            assertMatches(ref, tracker, "recalculate on an emptied tracker, level " + level);

            tracker.onEntityAdded("b", fixedPoint("b", level));
            ref.add("b", fixedPoint("b", level));
            assertMatches(ref, tracker, "add after recalculate on an emptied tracker, level " + level);
        }
    }

    // Item 5 of the review follow-up: through BubbleEntityStore a negative or out-of-range position is rejected
    // by Tetree.insert before any listener runs, so this path is reachable only by calling the listener
    // directly. The rebuild is where such a position is converted to bounds, so it throws at the read.
    @Test
    void aPositionThatMakesTheRebuildThrowSurfacesAtTheNextReadAndKeepsThrowingUntilFixed() {
        var tracker = new BubbleBoundsTracker(FINE);
        tracker.onEntityAdded("a", new Point3f(10, 10, 10));
        // the only entity, so the centroid the rebuild locates is the negative position itself
        tracker.onEntityMoved("a", null, new Point3f(-5, 10, 10));  // recorded; nothing is built yet
        assertThrows(IllegalArgumentException.class, tracker::bounds);
        assertThrows(IllegalArgumentException.class, tracker::bounds, "still stale, so still throws");
        assertThrows(IllegalArgumentException.class, () -> tracker.onEntityAdded("c", new Point3f(30, 10, 10)));

        tracker.onEntityMoved("a", null, new Point3f(25, 10, 10));
        assertNotNull(tracker.bounds(), "moving the entity to a valid position repairs the box");
    }

    // ---- threads ----

    /**
     * Invariant: every box a reader gets equals the reference box after some number k of the writer's moves,
     * with (moves completed before the read began) &lt;= k &lt;= (moves started when the read ended).
     * <p>
     * Why it holds for every valid interleaving: a move's writes happen under the tracker's monitor between
     * the writer setting {@code started = i} and {@code completed = i}. A box is built from the positions after
     * some whole number k of moves (writers are serialized, and a rebuild holds the monitor). A move completed
     * before the read began is visible to it (completed is set after the monitor was released), so k is at least
     * that count; a move that had not started when the read ended cannot be in it, so k is at most that count.
     * The k = 0 box is the one the adds built. An implementation that returned a stale box after a move had
     * completed, or a box mixing two states, fails the check.
     */
    @Test
    void everyBoxAReaderGetsIsTheReferenceBoxAfterSomeNumberOfWritesInTheWindowOfThatRead() throws Exception {
        final int movers = 30, moves = 2000, readerCount = 3;
        var tracker = new BubbleBoundsTracker(FINE);
        var ref = new Reference(FINE);
        var rnd = new Random(7);
        for (int i = 0; i < movers; i++) {
            var p = randomPoint(rnd, FINE);
            tracker.onEntityAdded("e" + i, p);
            ref.add("e" + i, p);
        }
        // the writer's whole script and the reference box after each prefix of it, computed before any thread runs
        var ids = new String[moves];
        var targets = new Point3f[moves];
        var expectedAfter = new ArrayList<BubbleBounds>();
        expectedAfter.add(ref.expected());
        for (int i = 0; i < moves; i++) {
            ids[i] = "e" + rnd.nextInt(movers);
            targets[i] = randomPoint(rnd, FINE);
            ref.move(ids[i], targets[i]);
            expectedAfter.add(ref.expected());
        }
        assertTrue(new HashSet<>(expectedAfter).size() > 100, "non-vacuity: the script yields many distinct boxes");

        var started = new AtomicInteger();
        var completed = new AtomicInteger();
        var stop = new AtomicBoolean();
        var failure = new AtomicReference<Throwable>();
        var firstReads = new CountDownLatch(readerCount);
        var reads = new AtomicInteger();
        var readers = new ArrayList<Thread>();
        for (int t = 0; t < readerCount; t++) {
            var reader = new Thread(() -> {
                boolean first = true;
                try {
                    while (!stop.get()) {
                        int lo = completed.get();
                        var box = tracker.bounds();
                        tracker.centroid();
                        int hi = started.get();
                        boolean found = false;
                        for (int k = lo; k <= hi && !found; k++) {
                            found = expectedAfter.get(k).equals(box);
                        }
                        assertTrue(found, "box is not the reference box after any of moves " + lo + ".." + hi);
                        reads.incrementAndGet();
                        if (first) {
                            first = false;
                            firstReads.countDown();
                        }
                    }
                } catch (Throwable e) {
                    failure.compareAndSet(null, e);
                    stop.set(true);
                    while (first && firstReads.getCount() > 0) {  // release the writer's wait
                        firstReads.countDown();
                    }
                }
            }, "bounds-reader-" + t);
            reader.setDaemon(true);
            readers.add(reader);
        }
        try {
            readers.forEach(Thread::start);
            // the writer starts only once every reader has read, so reads and writes overlap
            assertTrue(firstReads.await(30, TimeUnit.SECONDS), "readers must start reading");
            for (int i = 0; i < moves && !stop.get(); i++) {
                started.set(i + 1);
                tracker.onEntityMoved(ids[i], null, targets[i]);
                completed.set(i + 1);
            }
        } finally {
            stop.set(true);
            for (var reader : readers) {
                reader.join(10_000);
            }
        }
        for (var reader : readers) {
            assertFalse(reader.isAlive(), "reader must finish");
        }
        if (failure.get() != null) {
            throw new AssertionError("a reader failed", failure.get());
        }
        assertTrue(reads.get() >= readerCount, "every reader read at least once");
        assertEquals(moves, completed.get(), "the writer ran its whole script");
        assertEquals(expectedAfter.get(moves), tracker.bounds());
    }

    // ---- support ----

    /** Random adds, moves and removes; reads on a random schedule. Returns {adds, addsAfterMoveOrRemove}. */
    private static int[] runSequence(BubbleBoundsTracker tracker, Reference ref, long seed, byte level, int ops,
                                     Set<TetreeKey<?>> rootKeys) {
        var rnd = new Random(seed);
        int adds = 0, addsAfterStale = 0;
        boolean lastWasMoveOrRemove = false;
        for (int i = 0; i < ops; i++) {
            var kind = step(tracker, ref, rnd, level);
            if (kind == 'a') {
                adds++;
                if (lastWasMoveOrRemove) {
                    addsAfterStale++;
                }
            }
            if (kind != 'c') {
                lastWasMoveOrRemove = kind != 'a';
            }
            if (rnd.nextInt(3) == 0) {
                var actual = assertMatches(ref, tracker, "seed " + seed + " op " + i + " (" + kind + ")");
                if (actual != null) {
                    rootKeys.add(actual.rootKey());
                }
            }
        }
        assertMatches(ref, tracker, "seed " + seed + " final");
        return new int[]{adds, addsAfterStale};
    }

    /**
     * One random operation on both. Returns 'a' (add), 'm' (move), 'r' (remove) or 'c' (recalculateBounds()).
     * Some operations name an id the bubble does not hold (a move or remove of an unknown id) or already
     * holds (an add of a present id); the reference applies the same rule to them.
     */
    private static char step(BubbleBoundsTracker tracker, Reference ref, Random rnd, byte level) {
        int n = ref.size();
        int roll = rnd.nextInt(20);
        if (roll == 0) {
            tracker.recalculateBounds();
            ref.recalculate();
            return 'c';
        }
        if (roll == 1) {  // move of an id never added: the tracker records its position as it would an add
            var id = "u" + rnd.nextInt(5);
            var p = randomPoint(rnd, level);
            tracker.onEntityMoved(id, null, p);
            ref.move(id, p);
            return 'm';
        }
        if (roll == 2) {  // remove of an id not held: positions unchanged, the box is still rebuilt
            var id = "x" + rnd.nextInt(5);
            tracker.onEntityRemoved(id);
            ref.remove(id);
            return 'r';
        }
        if (roll == 3 && n > 0) {  // add of an id already present: its position is replaced, the box only grows
            var id = ref.anyId(rnd);
            var p = randomPoint(rnd, level);
            tracker.onEntityAdded(id, p);
            ref.add(id, p);
            return 'a';
        }
        // keep the population near 12 entities: mostly moves, some adds and removes, sometimes empty
        if (n == 0 || (roll < 8 && n < 25)) {
            var id = "e" + rnd.nextInt(40);
            if (!ref.has(id)) {
                var p = randomPoint(rnd, level);
                tracker.onEntityAdded(id, p);
                ref.add(id, p);
                return 'a';
            }
        }
        if (roll < 11 || n == 0) {
            if (n > 0) {
                var id = ref.anyId(rnd);
                tracker.onEntityRemoved(id);
                ref.remove(id);
                return 'r';
            }
            var id = "e" + rnd.nextInt(40);
            var p = randomPoint(rnd, level);
            tracker.onEntityAdded(id, p);
            ref.add(id, p);
            return 'a';
        }
        var id = ref.anyId(rnd);
        var p = randomPoint(rnd, level);
        tracker.onEntityMoved(id, null, p);
        ref.move(id, p);
        return 'm';
    }

    /** Compares bounds() and centroid() with the reference. Centroid is read first, while a box may be stale. */
    private static BubbleBounds assertMatches(Reference ref, BubbleBoundsTracker tracker, String message) {
        var firstCentroid = tracker.centroid();
        var actual = tracker.bounds();
        assertEquals(ref.expected(), actual, message);
        for (var c : new javax.vecmath.Point3d[]{firstCentroid, tracker.centroid()}) {
            var rc = ref.centroid();
            if (rc == null) {
                assertNull(c, message + " centroid");
            } else {
                assertNotNull(c, message + " centroid");
                assertEquals(rc.x, c.x, 1e-9, message + " centroid.x");
                assertEquals(rc.y, c.y, 1e-9, message + " centroid.y");
                assertEquals(rc.z, c.z, 1e-9, message + " centroid.z");
            }
        }
        return actual;
    }

    private static Point3f randomPoint(Random rnd, byte level) {
        int span = level == FINE ? 3200 : 48000;  // eighths: 0..400 at the fine level, 0..6000 at the coarse
        return new Point3f(rnd.nextInt(span) / 8f, rnd.nextInt(span) / 8f, rnd.nextInt(span) / 8f);
    }

    private static Point3f fixedPoint(String id, byte level) {
        float base = level == FINE ? 20f : 300f;
        return new Point3f(base + id.charAt(0) - 'a', base + 2 * (id.charAt(0) - 'a'), base);
    }

    /**
     * The rule {@link BubbleBoundsTracker} followed before it rebuilt on read, restated over
     * {@link BubbleBounds} so the tests do not compare the tracker with its own output.
     */
    private static final class Reference {
        private final byte level;
        private final Map<String, Point3f> positions = new LinkedHashMap<>();
        private BubbleBounds expected;

        Reference(byte level) {
            this.level = level;
            this.expected = null;  // a tracker with no entity has no bounds (Luciferase-59ui2)
        }

        void add(String id, Point3f p) {
            positions.put(id, p);
            expected = expected == null ? BubbleBounds.fromEntityPositions(java.util.List.of(p), level)
                                        : expected.expand(p);
        }

        void move(String id, Point3f p) {
            positions.put(id, p);
            rebuild();
        }

        void recalculate() {
            rebuild();
        }

        void remove(String id) {
            positions.remove(id);
            rebuild();
        }

        private void rebuild() {
            expected = positions.isEmpty() ? null
                                           : BubbleBounds.fromEntityPositions(new ArrayList<>(positions.values()), level);
        }

        BubbleBounds expected() {
            return expected;
        }

        javax.vecmath.Point3d centroid() {
            if (expected == null) {
                return null;
            }
            if (positions.isEmpty()) {
                return expected.centroid();
            }
            double x = 0, y = 0, z = 0;
            for (var p : positions.values()) {
                x += p.x;
                y += p.y;
                z += p.z;
            }
            int n = positions.size();
            return new javax.vecmath.Point3d(x / n, y / n, z / n);
        }

        int size() {
            return positions.size();
        }

        boolean has(String id) {
            return positions.containsKey(id);
        }

        String anyId(Random rnd) {
            return new ArrayList<>(positions.keySet()).get(rnd.nextInt(positions.size()));
        }
    }
}
