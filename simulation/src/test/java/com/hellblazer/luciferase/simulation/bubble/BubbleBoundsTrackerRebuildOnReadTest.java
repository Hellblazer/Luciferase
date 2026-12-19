package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
    void freshTrackerStartsAtTheRootCellAndAddKeepsItsKey() {
        var tracker = new BubbleBoundsTracker(COARSE);
        var root = BubbleBounds.fromTetreeKey(TetreeKey.create(COARSE, 0L, 0L));
        assertEquals(root, tracker.bounds());
        var p = new Point3f(100, 200, 300);
        tracker.onEntityAdded("a", p);
        assertEquals(root.expand(p), tracker.bounds());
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
            // a move far enough that the rebuilt box has another root key than the one the adds kept
            var far = new Point3f(level == FINE ? 390 : 5000, level == FINE ? 390 : 5000, level == FINE ? 390 : 5000);
            tracker.onEntityMoved("c", null, far);
            ref.move("c", far);
            var extra = fixedPoint("d", level);
            tracker.onEntityAdded("d", extra);
            ref.add("d", extra);

            assertEquals(ref.expected(), tracker.bounds(), "move then add, level " + level);
            if (level == FINE) {
                assertNotEquals(BubbleBounds.fromTetreeKey(TetreeKey.create(level, 0L, 0L)).rootKey(),
                                tracker.bounds().rootKey(), "premise: the move changed the root key");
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

            assertEquals(ref.expected(), tracker.bounds(), "remove then add, level " + level);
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
                        assertEquals(ref.expected(), tracker.bounds(), "seed " + seed + " op " + i);
                    }
                }
                assertEquals(ref.expected(), tracker.bounds(), "seed " + seed + " every " + readEvery + " final");
            }
        }
    }

    // ---- threads ----

    @Test
    void readersRunningAgainstAWriterSeeAValidBoxAndTheFinalOneMatches() throws Exception {
        var tracker = new BubbleBoundsTracker(FINE);
        var ref = new Reference(FINE);
        var rnd = new Random(7);
        for (int i = 0; i < 30; i++) {
            var p = randomPoint(rnd, FINE);
            tracker.onEntityAdded("e" + i, p);
            ref.add("e" + i, p);
        }
        var stop = new java.util.concurrent.atomic.AtomicBoolean();
        var failure = new AtomicReference<Throwable>();
        var started = new CountDownLatch(3);
        var readers = new ArrayList<Thread>();
        for (int t = 0; t < 3; t++) {
            var reader = new Thread(() -> {
                started.countDown();
                try {
                    while (!stop.get()) {
                        var b = tracker.bounds();
                        // 30 entities stay in the bubble throughout, so the box is never null
                        assertNotNull(b);
                        tracker.centroid();
                    }
                } catch (Throwable e) {
                    failure.compareAndSet(null, e);
                }
            });
            reader.start();
            readers.add(reader);
        }
        assertTrue(started.await(10, TimeUnit.SECONDS));
        for (int i = 0; i < 3000; i++) {
            var id = "e" + rnd.nextInt(30);
            var p = randomPoint(rnd, FINE);
            tracker.onEntityMoved(id, null, p);
            ref.move(id, p);
        }
        stop.set(true);
        for (var reader : readers) {
            reader.join(10_000);
            assertFalse(reader.isAlive(), "reader must finish");
        }
        assertNull(failure.get(), "no reader may fail");
        assertEquals(ref.expected(), tracker.bounds());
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
            lastWasMoveOrRemove = kind != 'a';
            if (rnd.nextInt(3) == 0) {
                var actual = tracker.bounds();
                assertEquals(ref.expected(), actual, "seed " + seed + " op " + i + " (" + kind + ")");
                if (actual != null) {
                    rootKeys.add(actual.rootKey());
                }
                var c = tracker.centroid();
                var rc = ref.centroid();
                if (rc == null) {
                    assertNull(c, "seed " + seed + " op " + i);
                } else {
                    assertNotNull(c, "seed " + seed + " op " + i);
                    assertEquals(rc.x, c.x, 1e-9);
                    assertEquals(rc.y, c.y, 1e-9);
                    assertEquals(rc.z, c.z, 1e-9);
                }
            }
        }
        assertEquals(ref.expected(), tracker.bounds(), "seed " + seed + " final");
        return new int[]{adds, addsAfterStale};
    }

    /** One random operation on both. Returns 'a', 'm' or 'r'. */
    private static char step(BubbleBoundsTracker tracker, Reference ref, Random rnd, byte level) {
        int n = ref.size();
        int roll = rnd.nextInt(10);
        // keep the population near 12 entities: mostly moves, some adds and removes, sometimes empty
        if (n == 0 || (roll < 3 && n < 25)) {
            var id = "e" + rnd.nextInt(40);
            if (!ref.has(id)) {
                var p = randomPoint(rnd, level);
                tracker.onEntityAdded(id, p);
                ref.add(id, p);
                return 'a';
            }
        }
        if (roll < 5 || n == 0) {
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
            this.expected = BubbleBounds.fromTetreeKey(TetreeKey.create(level, 0L, 0L));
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
