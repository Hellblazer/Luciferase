/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.cache;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.BulkOperationConfig;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.entity.EntityIDGenerator;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every k-NN answer, cached or not, equals a brute-force scan of the entities: the entities within
 * {@code maxDistance} of the query point, ordered by distance and then by entity id, the first {@code k} of them.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class KnnCacheCorrectnessTest {

    @BeforeAll
    static void failOnABrokenRangeInsteadOfScanning() {
        KnnSearcher.propagateRangeFailures = true;
    }

    @AfterAll
    static void scanOnABrokenRange() {
        KnnSearcher.propagateRangeFailures = false;
    }

    enum Kind {
        OCTREE, TETREE, SFC_ARRAY, PRISM, PYRAMID;

        AbstractSpatialIndex<?, Id, String> create(EntitySpanningPolicy policy) {
            var generator = new IdGenerator();
            return switch (this) {
                case OCTREE -> new Octree<Id, String>(generator, 10, (byte) 21, policy);
                case TETREE -> new Tetree<Id, String>(generator, 10, (byte) 21, policy);
                case SFC_ARRAY -> new SFCArrayIndex<Id, String>(generator, 10, (byte) 21, policy);
                default -> throw new IllegalArgumentException(name() + " is not built with a policy here");
            };
        }

        AbstractSpatialIndex<?, Id, String> create() {
            var generator = new IdGenerator();
            return switch (this) {
                case OCTREE -> new Octree<Id, String>(generator);
                case TETREE -> new Tetree<Id, String>(generator);
                case SFC_ARRAY -> new SFCArrayIndex<Id, String>(generator);
                case PRISM -> new Prism<Id, String>(generator, 2097152f, 21);
                case PYRAMID -> new PyramidIndex<Id, String>(generator);
            };
        }
    }

    /** An entity id whose hash code can run a hook, which puts a test inside a search or a mutation. */
    static final class Id implements EntityID {
        static final AtomicReference<Runnable> HOOK = new AtomicReference<>();
        static volatile Thread hookThread;

        private final long value;

        Id(long value) {
            this.value = value;
        }

        static void hookOnce(Thread thread, Runnable action) {
            hookThread = thread;
            HOOK.set(action);
        }

        @Override
        public int hashCode() {
            if (Thread.currentThread() == hookThread) {
                var action = HOOK.getAndSet(null);
                if (action != null) {
                    action.run();
                }
            }
            return Long.hashCode(value);
        }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof Id other && other.value == value;
        }

        @Override
        public int compareTo(EntityID other) {
            return Long.compare(value, ((Id) other).value);
        }

        @Override
        public String toDebugString() {
            return "Id(" + value + ")";
        }

        @Override
        public String toString() {
            return toDebugString();
        }
    }

    static final class IdGenerator implements EntityIDGenerator<Id> {
        private final AtomicLong next = new AtomicLong();

        @Override
        public Id generateID() {
            return new Id(next.getAndIncrement());
        }

        @Override
        public void reset() {
            next.set(0);
        }
    }

    // ---- the same level-15 cell, two query points ------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Kind.class)
    void twoQueryPointsInOneCellGetTheirOwnNearestNeighbour(Kind kind) {
        // y >= z >= x at x = 65 and x >= y >= z at x = 126: one cube cell, two Kuhn tetrahedra
        assertNearest(kind.create(), 10, 10);
        // x >= y >= z for both points: one cube cell, one tetrahedron, one prism triangle
        assertNearest(kind.create(), 0.75f, 0.5f);
    }

    private void assertNearest(AbstractSpatialIndex<?, Id, String> index, float y, float z) {
        var id0 = new Id(0);
        var id1 = new Id(1);
        index.insert(id0, new Point3f(64, y, z), (byte) 10, "zero");
        index.insert(id1, new Point3f(127, y, z), (byte) 10, "one");

        assertEquals(List.of(id0), index.kNearestNeighbors(new Point3f(65, y, z), 1, Float.MAX_VALUE));
        assertEquals(List.of(id1), index.kNearestNeighbors(new Point3f(126, y, z), 1, Float.MAX_VALUE));
        assertEquals(List.of(id0), index.kNearestNeighbors(new Point3f(65, y, z), 1, 1000));
        assertEquals(List.of(id1), index.kNearestNeighbors(new Point3f(126, y, z), 1, 1000));
    }

    // ---- equal distances are ordered by entity id -----------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Kind.class)
    void equalDistancesAreOrderedByEntityId(Kind kind) {
        var index = kind.create();
        var centre = new Point3f(512, 512, 512);
        var offsets = new float[][] { { 0, 0, 100 }, { 0, 100, 0 }, { 100, 0, 0 }, { 0, 0, -100 }, { 0, -100, 0 },
                                      { -100, 0, 0 } };
        for (int i = offsets.length - 1; i >= 0; i--) {
            index.insert(new Id(i), new Point3f(centre.x + offsets[i][0], centre.y + offsets[i][1],
                                                centre.z + offsets[i][2]), (byte) 14, "tie");
        }

        for (int k = 1; k <= offsets.length; k++) {
            var expected = new ArrayList<Id>();
            for (int i = 0; i < k; i++) {
                expected.add(new Id(i));
            }
            assertEquals(expected, index.kNearestNeighbors(centre, k, 200), "k=" + k);
        }
    }

    // ---- seeded property test against a brute-force scan ----------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Kind.class)
    void everyAnswerEqualsABruteForceScan(Kind kind) {
        var failures = runProperty(kind, false);
        assertEquals(0, failures.wrong, failures.toString());
    }

    /** As above, with a mutation far away before every query, so that no answer can come from the cache. */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void everyFreshSearchEqualsABruteForceScan(Kind kind) {
        var failures = runProperty(kind, true);
        assertEquals(0, failures.wrong, failures.toString());
    }

    /**
     * Radii whose query box is wider than half the coordinate domain (2^20) and narrower than all of it, with entities
     * over the whole domain, most of them beside the planes x = y, y = z and x = z, where the tetrahedron types meet.
     */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void everyAnswerAtAWideRadiusEqualsABruteForceScan(Kind kind) {
        var random = new Random(0x1D3AL);
        var index = kind.create();
        Map<Id, Point3f> live = new LinkedHashMap<>();
        for (int i = 0; i < 600; i++) {
            var id = new Id(i);
            var position = besideAPlane(random, i % 4);
            index.insert(id, position, (byte) (8 + 3 * random.nextInt(3)), "e");
            live.put(id, position);
        }

        var failures = new Failures();
        for (int round = 0; round < 40; round++) {
            var query = besideAPlane(random, random.nextInt(4));
            for (var maxDistance : new float[] { 1_200_000f, 2_000_000f }) {
                for (var k : new int[] { 1, 10, 200, 600 }) {
                    check(index, live, query, k, maxDistance, failures);
                }
            }
        }
        assertEquals(0, failures.wrong, failures.toString());
    }

    /** A point of the domain; for plane 0, 1 or 2, within 1000 of x = y, y = z or x = z. */
    private static Point3f besideAPlane(Random random, int plane) {
        var domain = 2_000_000f;
        var point = randomPoint(random, domain);
        var offset = (random.nextFloat() - 0.5f) * 2000;
        switch (plane) {
            case 0 -> point.y = Math.max(0, point.x + offset);
            case 1 -> point.z = Math.max(0, point.y + offset);
            case 2 -> point.x = Math.max(0, point.z + offset);
            default -> {
            }
        }
        return point;
    }

    private static final class Failures {
        int    queries;
        int    wrong;
        String first;

        @Override
        public String toString() {
            return wrong + " of " + queries + " answers differ from brute force; first: " + first;
        }
    }

    private Failures runProperty(Kind kind, boolean fresh) {
        var failures = new Failures();
        for (var region : new float[] { 1000f, 100_000f }) {
            var random = new Random(0x5EEDL + (long) region);
            var index = kind.create();
            Map<Id, Point3f> live = new LinkedHashMap<>();
            var nextId = new AtomicInteger();
            for (int i = 0; i < 250; i++) {
                insertRandom(index, live, nextId, random, region);
            }

            var maxDistances = new float[] { region / 20, region / 4, region, 3_000_000f, Float.MAX_VALUE };
            var ks = new int[] { 1, 3, 10 };
            for (int round = 0; round < 120; round++) {
                // the first point of a pair, and a second point in the same 64-unit cell
                var first = randomPoint(random, region);
                var second = new Point3f(cellBase(first.x) + random.nextFloat() * 63,
                                         cellBase(first.y) + random.nextFloat() * 63,
                                         cellBase(first.z) + random.nextFloat() * 63);
                var k = ks[random.nextInt(ks.length)];
                var maxDistance = maxDistances[random.nextInt(maxDistances.length)];

                for (var query : new Point3f[] { first, second, first, second }) {
                    if (fresh) {
                        dropCachedAnswers(index);
                    }
                    check(index, live, query, k, maxDistance, failures);
                }

                switch (random.nextInt(4)) {
                    case 0 -> insertRandom(index, live, nextId, random, region);
                    case 1 -> {
                        var ids = new ArrayList<>(live.keySet());
                        var id = ids.get(random.nextInt(ids.size()));
                        var target = near(first, random, region);
                        index.updateEntity(id, target, (byte) 12);
                        live.put(id, target);
                    }
                    case 2 -> {
                        var ids = new ArrayList<>(live.keySet());
                        var id = ids.get(random.nextInt(ids.size()));
                        assertTrue(index.removeEntity(id));
                        live.remove(id);
                    }
                    default -> {
                    }
                }
                if (fresh) {
                    dropCachedAnswers(index);
                }
                check(index, live, first, k, maxDistance, failures);
            }
        }
        return failures;
    }

    /** A mutation that leaves the entities as they were, which makes every cached answer stale. */
    private static void dropCachedAnswers(AbstractSpatialIndex<?, Id, String> index) {
        var id = new Id(1_000_000);
        index.insert(id, new Point3f(1_500_000, 1_500_000, 1_500_000), (byte) 10, "far");
        index.removeEntity(id);
    }

    private static float cellBase(float coordinate) {
        return (float) (Math.floor(coordinate / 64) * 64);
    }

    private static Point3f randomPoint(Random random, float region) {
        return new Point3f(random.nextFloat() * region, random.nextFloat() * region, random.nextFloat() * region);
    }

    private static Point3f near(Point3f point, Random random, float region) {
        var spread = region / 10;
        return new Point3f(Math.max(0, point.x + (random.nextFloat() - 0.5f) * spread),
                           Math.max(0, point.y + (random.nextFloat() - 0.5f) * spread),
                           Math.max(0, point.z + (random.nextFloat() - 0.5f) * spread));
    }

    private static void insertRandom(AbstractSpatialIndex<?, Id, String> index, Map<Id, Point3f> live,
                                     AtomicInteger nextId, Random random, float region) {
        var id = new Id(nextId.getAndIncrement());
        var position = randomPoint(random, region);
        var level = (byte) (8 + 3 * random.nextInt(3));
        index.insert(id, position, level, "e");
        live.put(id, position);
    }

    private static List<Id> bruteForce(Map<Id, Point3f> live, Point3f query, int k, float maxDistance) {
        return live.entrySet()
                   .stream()
                   .filter(e -> query.distance(e.getValue()) <= maxDistance)
                   .sorted(Comparator.<Map.Entry<Id, Point3f>>comparingDouble(e -> query.distance(e.getValue()))
                                     .thenComparing(Map.Entry::getKey))
                   .limit(k)
                   .map(Map.Entry::getKey)
                   .toList();
    }

    private static void check(AbstractSpatialIndex<?, Id, String> index, Map<Id, Point3f> live, Point3f query, int k,
                              float maxDistance, Failures failures) {
        var expected = bruteForce(live, query, k, maxDistance);
        var actual = index.kNearestNeighbors(query, k, maxDistance);
        failures.queries++;
        if (!expected.equals(actual)) {
            failures.wrong++;
            if (failures.first == null) {
                failures.first = "query=" + query + " k=" + k + " maxDistance=" + maxDistance + " expected=" + expected
                                 + " actual=" + actual;
            }
        }
    }

    // ---- every write path leaves nothing stale --------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aBatchDoesNotTakeALiveId(Kind kind) {
        var index = kind.create();
        var first = new Point3f(100, 100, 100);
        var second = new Point3f(900, 900, 900);
        index.insert(new Id(0), first, (byte) 12, "explicit"); // the id the generator would hand out first
        assertEquals(List.of(), index.kNearestNeighbors(second, 1, 50));

        var inserted = index.insertBatch(List.of(second), List.of("batch"), (byte) 12);

        assertTrue(!inserted.contains(new Id(0)), "the batch took the id of a live entity: " + inserted);
        assertEquals(inserted, index.kNearestNeighbors(second, 1, 50));
        assertEquals(List.of(new Id(0)), index.kNearestNeighbors(first, 1, 50));
        assertEquals(2, index.entityCount());
    }

    @Test
    void aGeneratorThatCannotLeaveALiveIdFails() {
        var index = new Octree<Id, String>(() -> new Id(7));
        index.insert(new Point3f(100, 100, 100), (byte) 12, "one");

        assertThrows(IllegalStateException.class,
                     () -> index.insert(new Point3f(200, 200, 200), (byte) 12, "two"));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aSecondInsertUnderOneIdReplacesThePosition(Kind kind) {
        var index = kind.create();
        var id = new Id(1);
        var first = new Point3f(100, 100, 100);
        var second = new Point3f(900, 900, 900);
        index.insert(id, first, (byte) 12, "before");
        assertEquals(List.of(id), index.kNearestNeighbors(first, 1, 50));
        assertEquals(first, index.getEntityPosition(id));

        index.insert(id, second, (byte) 12, "after");

        assertEquals(second, index.getEntityPosition(id));
        assertEquals(List.of(id), index.kNearestNeighbors(second, 1, 50));
        assertEquals(List.of(), index.kNearestNeighbors(first, 1, 50));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aWriteThroughTheEntityManagerLeavesNothingStale(Kind kind) {
        var index = kind.create();
        var id = new Id(1);
        var first = new Point3f(100, 100, 100);
        var second = new Point3f(900, 900, 900);
        index.insert(id, first, (byte) 12, "moved");
        assertEquals(List.of(id), index.kNearestNeighbors(first, 1, 50));
        assertEquals(first, index.getEntityPosition(id));

        index.getEntityManager().updateEntityPosition(id, second);
        assertEquals(second, index.getEntityPosition(id), "position after a direct move");
        assertEquals(List.of(), index.kNearestNeighbors(first, 1, 50), "old point after a direct move");

        var bounds = new EntityBounds(new Point3f(890, 890, 890), new Point3f(910, 910, 910));
        index.getEntityManager().setEntityBounds(id, bounds);
        assertEquals(bounds, index.getEntityBounds(id), "bounds after a direct change");

        index.getEntityManager().removeEntity(id);
        assertNull(index.getEntityPosition(id), "position after a direct removal");
        assertNull(index.getEntityBounds(id), "bounds after a direct removal");
        assertEquals(List.of(), index.kNearestNeighbors(first, 1, 2000), "answer after a direct removal");
    }

    // ---- a zero maximum distance ------------------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aZeroMaximumDistanceFindsTheEntitiesAtThePoint(Kind kind) {
        var index = kind.create();
        var point = new Point3f(512, 512, 512); // on cell faces at the finer levels
        index.insert(new Id(2), point, (byte) 12, "second");
        index.insert(new Id(1), point, (byte) 16, "first");
        index.insert(new Id(3), new Point3f(513, 512, 512), (byte) 12, "beside");

        assertEquals(List.of(new Id(1), new Id(2)), index.kNearestNeighbors(point, 10, 0));
        assertEquals(List.of(), index.kNearestNeighbors(new Point3f(511, 512, 512), 10, 0));
        assertThrows(IllegalArgumentException.class, () -> index.kNearestNeighbors(point, 10, -1));
    }

    // ---- what the cache holds ---------------------------------------------------------------------------------------

    @Test
    void aLargeResultIsNotCached() {
        var index = new Octree<Id, String>(new IdGenerator());
        for (int i = 0; i < 1500; i++) {
            index.insert(new Id(i), new Point3f(i, i, i), (byte) 12, "e");
        }
        var centre = new Point3f(750, 750, 750);

        assertEquals(1500, index.kNearestNeighbors(centre, Integer.MAX_VALUE, Float.MAX_VALUE).size());
        assertEquals(1500, index.kNearestNeighbors(centre, Integer.MAX_VALUE, Float.MAX_VALUE).size());

        assertEquals(0, index.getKNNPerformanceMetrics().cacheHits());
    }

    @Test
    void theCacheHoldsABoundedNumberOfIds() {
        var cache = new KNNCache<MortonKey, Id>();
        var ids = IntStream.range(0, 100).mapToObj(Id::new).toList();
        var distances = Collections.nCopies(ids.size(), 1.0f);
        for (int i = 0; i < 5000; i++) {
            cache.put(new KNNQueryKey<>(new MortonKey(i, (byte) 21), 100, 10.0f), ids, distances, 1);
        }

        assertTrue(cache.size() * ids.size() <= 100_000, cache.size() + " results of " + ids.size() + " ids held");
        assertTrue(cache.size() > 500, "the budget is not used: " + cache.size());
    }

    @Test
    void aWriteFreesTheCachedAnswers() {
        var index = new Octree<Id, String>(new IdGenerator()) {
            int cachedAnswers() {
                return core.knnCache().size();
            }
        };
        var point = new Point3f(100, 100, 100);
        index.insert(new Id(1), point, (byte) 12, "e");
        index.kNearestNeighbors(point, 1, 50);
        assertEquals(1, index.cachedAnswers());

        index.insert(new Id(2), point, (byte) 12, "e");
        assertEquals(0, index.cachedAnswers(), "after an insert");

        index.kNearestNeighbors(point, 1, 50);
        index.getEntityManager().removeEntity(new Id(2));
        assertEquals(0, index.cachedAnswers(), "after a direct removal");
    }

    @Test
    void aPositionIsInvalidatedWhereTheKeyCarriesNoCell() {
        var cell = new MortonKey(42, (byte) 15);
        var cache = new KNNCache<MortonKey, Id>(point -> point.x < 100 ? cell : new MortonKey(7, (byte) 15));
        var near = new KNNQueryKey<MortonKey>(null, new Point3f(1, 1, 1), 1, 10.0f);
        var far = new KNNQueryKey<MortonKey>(null, new Point3f(200, 1, 1), 1, 10.0f);
        cache.put(near, List.of(new Id(1)), 1);
        cache.put(far, List.of(new Id(2)), 1);

        cache.invalidatePosition(cell);

        assertNull(cache.get(near, 1));
        assertEquals(List.of(new Id(2)), cache.get(far, 1).entityIds());
    }

    /**
     * Entities loaded in bulk, with and without the stack builder, and entities with bounds that span cells: the
     * search prunes nodes by their cells, so every way of filling a node has to keep its entities findable.
     */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void everyAnswerOfABulkLoadedIndexEqualsABruteForceScan(Kind kind) {
        var random = new Random(0xB01CL);
        var failures = new Failures();
        for (var stackBuilt : new boolean[] { false, true }) {
            for (var region : new float[] { 2000f, 1_500_000f }) {
                var index = kind.create();
                if (stackBuilt) {
                    index.configureBulkOperations(BulkOperationConfig.highPerformance()
                                                                     .withStackBasedBuilder(true)
                                                                     .withStackBuilderThreshold(100));
                }
                Map<Id, Point3f> live = new LinkedHashMap<>();
                var points = IntStream.range(0, 1200).mapToObj(i -> randomPoint(random, region)).toList();
                index.insertBatch(points, Collections.nCopies(points.size(), "bulk"), (byte) 12);
                // taken from the index: a batch sorts its input, and the stack builder configured here returns no ids
                live.putAll(index.getEntitiesWithPositions());
                assertEquals(new HashSet<>(points), new HashSet<>(live.values()), "positions of the batch");
                for (int i = 0; i < 150; i++) {
                    var id = new Id(1_000_000 + i);
                    var centre = randomPoint(random, region);
                    var half = random.nextFloat() * region / 40;
                    var bounds = new EntityBounds(
                    new Point3f(Math.max(0, centre.x - half), Math.max(0, centre.y - half),
                                Math.max(0, centre.z - half)),
                    new Point3f(centre.x + half, centre.y + half, centre.z + half));
                    index.insert(id, centre, (byte) (8 + 2 * random.nextInt(4)), "bounded", bounds);
                    live.put(id, centre);
                }

                for (int round = 0; round < 25; round++) {
                    var query = round % 2 == 0 ? randomPoint(random, region)
                                               : near(points.get(random.nextInt(points.size())), random, region / 20);
                    for (var maxDistance : new float[] { region / 30, region / 3, Float.MAX_VALUE }) {
                        for (var k : new int[] { 1, 12, 2000 }) {
                            check(index, live, query, k, maxDistance, failures);
                        }
                    }
                }
            }
        }
        assertEquals(0, failures.wrong, failures.toString());
    }

    /**
     * Anywhere in the domain, the third of the root cube that neither root pyramid covers included, and at cell levels
     * down to the coarsest.
     */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void anEntityIsFoundWhereverItIsInTheDomain(Kind kind) {
        var random = new Random(0xD0AL);
        var index = kind.create();
        Map<Id, Point3f> live = new LinkedHashMap<>();
        for (int i = 0; i < 400; i++) {
            var id = new Id(i);
            var position = randomPoint(random, 2_000_000f);
            index.insert(id, position, (byte) (1 + random.nextInt(12)), "e");
            live.put(id, position);
        }

        var failures = new Failures();
        for (var position : live.values()) {
            check(index, live, position, 1, 0, failures);
            check(index, live, position, 3, 5_000, failures);
        }
        assertEquals(0, failures.wrong, failures.toString());
    }

    // ---- writers and readers at once --------------------------------------------------------------------------------

    private record Observation(int writesBefore, int writesAfter, Point3f query, int k, float maxDistance,
                               List<Id> answer) {
    }

    /**
     * Writers insert, move and remove while readers query. The writes are ordered by a lock of the test, so there is
     * one sequence of states, and every answer has to be that of a scan of one of the states between the last write
     * finished before the query and the last one begun before it returned.
     */
    @ParameterizedTest
    @EnumSource(Kind.class)
    @Timeout(60)
    void everyAnswerUnderConcurrentWritesIsThatOfAStateItSaw(Kind kind) throws Exception {
        final int writers = 3;
        final int readers = 3;
        final int writesEach = 150;
        final float region = 4000;
        var index = kind.create();
        Map<Id, Point3f> model = new LinkedHashMap<>();
        var random = new Random(0xC0C0L);
        for (int i = 0; i < 200; i++) {
            var id = new Id(1_000_000 + i);
            var position = randomPoint(random, region);
            index.insert(id, position, (byte) 12, "seed");
            model.put(id, position);
        }
        var states = new ArrayList<Map<Id, Point3f>>(); // states.get(n): after n writes
        states.add(new LinkedHashMap<>(model));
        var writeOrder = new Object();
        var begun = new AtomicInteger();
        var finished = new AtomicInteger();
        var writing = new AtomicInteger(writers);
        var readersUnderWay = new CountDownLatch(readers);
        var observations = new ConcurrentLinkedQueue<Observation>();
        var thrown = new ConcurrentLinkedQueue<Throwable>();
        var queries = IntStream.range(0, 8).mapToObj(i -> randomPoint(random, region)).toList();

        var threads = new ArrayList<Thread>();
        for (int w = 0; w < writers; w++) {
            var writer = w;
            threads.add(Thread.ofPlatform().start(() -> {
                try {
                    var own = new Random(100 + writer);
                    var mine = new ArrayList<Id>();
                    await(readersUnderWay);
                    for (int i = 0; i < writesEach; i++) {
                        var operation = mine.isEmpty() ? 0 : own.nextInt(3);
                        var target = randomPoint(own, region);
                        synchronized (writeOrder) {
                            begun.incrementAndGet();
                            if (operation == 0) {
                                var id = new Id(writer * 10_000L + i);
                                index.insert(id, target, (byte) 12, "new");
                                model.put(id, target);
                                mine.add(id);
                            } else if (operation == 1) {
                                var id = mine.get(own.nextInt(mine.size()));
                                index.updateEntity(id, target, (byte) 12);
                                model.put(id, target);
                            } else {
                                var id = mine.remove(own.nextInt(mine.size()));
                                index.removeEntity(id);
                                model.remove(id);
                            }
                            states.add(new LinkedHashMap<>(model));
                            finished.incrementAndGet();
                        }
                    }
                } catch (Throwable t) {
                    thrown.add(t);
                } finally {
                    writing.decrementAndGet();
                }
            }));
        }
        for (int r = 0; r < readers; r++) {
            var reader = r;
            threads.add(Thread.ofPlatform().start(() -> {
                try {
                    var own = new Random(200 + reader);
                    for (int i = 0; i < 100 || (writing.get() > 0 && i < 1000); i++) {
                        var query = own.nextBoolean() ? queries.get(own.nextInt(queries.size()))
                                                      : randomPoint(own, region);
                        var k = own.nextBoolean() ? 3 : 20;
                        var maxDistance = own.nextBoolean() ? region / 5 : Float.MAX_VALUE;
                        var before = finished.get();
                        var answer = index.kNearestNeighbors(query, k, maxDistance);
                        var after = begun.get();
                        observations.add(new Observation(before, after, query, k, maxDistance, answer));
                        readersUnderWay.countDown();
                    }
                } catch (Throwable t) {
                    thrown.add(t);
                    readersUnderWay.countDown();
                }
            }));
        }
        for (var thread : threads) {
            thread.join(TimeUnit.SECONDS.toMillis(50));
            assertTrue(!thread.isAlive(), "a thread did not finish");
        }
        assertTrue(thrown.isEmpty(), () -> "thrown: " + thrown);

        var wrong = observations.stream()
                                .filter(o -> IntStream.rangeClosed(o.writesBefore(), o.writesAfter())
                                                      .noneMatch(n -> bruteForce(states.get(n), o.query(), o.k(),
                                                                                 o.maxDistance()).equals(o.answer())))
                                .toList();
        assertEquals(writers * writesEach, states.size() - 1);
        assertTrue(wrong.isEmpty(),
                   () -> wrong.size() + " of " + observations.size() + " answers match no state they saw; first: "
                   + wrong.getFirst());
    }

    // ---- an entity whose position is in none of the cells that hold it -----------------------------------------------

    /**
     * A spanning entity is stored in the cells of its bounds, and k-NN measures to its position. Where the two are
     * apart, a search of the cells around the query point does not reach the entity.
     */
    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "TETREE", "SFC_ARRAY" })
    void anEntityPositionedAwayFromItsCellsIsFound(Kind kind) {
        for (var policy : new EntitySpanningPolicy[] { EntitySpanningPolicy.withSpanning(),
                                                       EntitySpanningPolicy.memoryOptimized() }) {
            var index = kind.create(policy);
            var bounds = new EntityBounds(new Point3f(1000, 1000, 1000), new Point3f(1100, 1100, 1100));
            var outside = new Id(1);
            var position = new Point3f(9000, 9000, 9000);
            index.insert(outside, position, (byte) 15, "outside its bounds", bounds);

            assertEquals(List.of(outside), index.kNearestNeighbors(position, 1, 10), "position outside the bounds");

            var moved = new Point3f(20_000, 20_000, 20_000);
            index.updateEntity(outside, moved, (byte) 15);
            assertEquals(List.of(), index.kNearestNeighbors(position, 1, 10), "after the move");
            assertEquals(List.of(outside), index.kNearestNeighbors(moved, 1, 10), "after the move");

            index.removeEntity(outside);
            assertEquals(List.of(), index.kNearestNeighbors(moved, 1, 10), "after the removal");
        }
    }

    /** Memory-optimized spanning keeps a small entity in the cell of its bounds' centre only. */
    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "TETREE", "SFC_ARRAY" })
    void anEntityPositionedOffTheCentreOfItsBoundsIsFound(Kind kind) {
        var index = kind.create(EntitySpanningPolicy.memoryOptimized());
        var random = new Random(0xB0B5L);
        for (int i = 0; i < 200; i++) {
            var centre = new Point3f(1000 + random.nextFloat() * 4000, 1000 + random.nextFloat() * 4000,
                                     1000 + random.nextFloat() * 4000);
            var half = 30 + random.nextFloat() * 30;
            var position = new Point3f(centre.x + (random.nextFloat() * 2 - 1) * half,
                                       centre.y + (random.nextFloat() * 2 - 1) * half,
                                       centre.z + (random.nextFloat() * 2 - 1) * half);
            var bounds = new EntityBounds(new Point3f(centre.x - half, centre.y - half, centre.z - half),
                                          new Point3f(centre.x + half, centre.y + half, centre.z + half));
            var id = new Id(i);
            index.insert(id, position, (byte) 15, "off centre", bounds);

            assertEquals(List.of(id), index.kNearestNeighbors(position, 1, 0.5f), "entity " + i + " at " + position);
        }
    }

    /** The position handed out must be the caller's own copy: k-NN reads the same cache. */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void changingAReturnedPositionDoesNotMoveTheEntity(Kind kind) {
        var index = kind.create();
        var id = new Id(1);
        var position = new Point3f(1000, 1000, 1000);
        index.insert(id, position, (byte) 15, "entity");

        index.getEntityPosition(id).set(9000, 9000, 9000); // the first read fills the cache
        index.getEntityPosition(id).set(9000, 9000, 9000); // the second reads it

        assertEquals(position, index.getEntityPosition(id));
        assertEquals(List.of(id), index.kNearestNeighbors(position, 1, 10));
    }

    // ---- invalidation: an identical query after a change returns the new answer ------------------------------------

    private static final Point3f QUERY = new Point3f(500, 500, 500);

    private static List<Id> ask(AbstractSpatialIndex<?, Id, String> index) {
        return index.kNearestNeighbors(QUERY, 1, 1000);
    }

    private static AbstractSpatialIndex<?, Id, String> withOneFarEntity(Kind kind) {
        var index = kind.create();
        index.insert(new Id(100), new Point3f(800, 800, 800), (byte) 12, "far");
        assertEquals(List.of(new Id(100)), ask(index));
        return index;
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void insertMoveAndRemoveChangeARepeatedQuery(Kind kind) {
        var index = withOneFarEntity(kind);
        var near = new Id(101);

        index.insert(near, new Point3f(501, 501, 501), (byte) 12, "near");
        assertEquals(List.of(near), ask(index), "after insert");

        index.updateEntity(near, new Point3f(900, 900, 900), (byte) 12);
        assertEquals(List.of(new Id(100)), ask(index), "after moving away");

        index.updateEntity(near, new Point3f(502, 502, 502), (byte) 12);
        assertEquals(List.of(near), ask(index), "after moving back");

        index.removeEntity(near);
        assertEquals(List.of(new Id(100)), ask(index), "after remove");
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void batchInsertChangesARepeatedQuery(Kind kind) {
        var index = withOneFarEntity(kind);

        var inserted = index.insertBatch(List.of(new Point3f(501, 501, 501)), List.of("batch"), (byte) 12);

        assertEquals(inserted, ask(index));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void batchInsertWithBoundsChangesARepeatedQuery(Kind kind) {
        var index = withOneFarEntity(kind);
        var bounds = new EntityBounds(new Point3f(500, 500, 500), new Point3f(502, 502, 502));

        var inserted = index.insertBatchWithSpanning(List.of(bounds), List.of("spanning"), (byte) 12);

        assertEquals(inserted, ask(index));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void clearChangesARepeatedQueryAndForgetsPositions(Kind kind) {
        var index = withOneFarEntity(kind);

        index.clear();

        assertEquals(List.of(), ask(index));
        assertNull(index.getEntityPosition(new Id(100)));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void rebuildingTheTreeChangesARepeatedQuery(Kind kind) {
        var index = withOneFarEntity(kind);

        var result = index.buildTreeStackBased(List.of(new Point3f(501, 501, 501)), List.of("rebuilt"), (byte) 0);

        assertEquals(result.insertedIds, ask(index));
        assertNull(index.getEntityPosition(new Id(100)));
    }

    // ---- latch-driven interleavings with a writer ------------------------------------------------------------------

    private static void awaitParked(Thread thread) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.getState() != Thread.State.WAITING && thread.getState() != Thread.State.TERMINATED) {
            assertTrue(System.nanoTime() < deadline, "thread never parked: " + thread.getState());
            Thread.onSpinWait();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "latch");
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * A writer arrives while a reader is in the middle of its search. The reader's answer is the one for the state
     * before the write, and the same query afterwards gives the one for the state after it.
     */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void aWriteDuringASearchDoesNotLeaveItsAnswerInTheCache(Kind kind) throws Exception {
        var index = kind.create();
        var old = new Id(1);
        var newer = new Id(2);
        index.insert(old, new Point3f(520, 520, 520), (byte) 12, "old");
        var inSearch = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var answer = new AtomicReference<List<Id>>();
        var failure = new AtomicReference<Throwable>();

        var reader = new Thread(() -> answer.set(ask(index)), "knn-reader");
        reader.setUncaughtExceptionHandler((t, e) -> failure.set(e));
        Id.hookOnce(reader, () -> {
            inSearch.countDown();
            await(resume);
        });
        reader.start();
        await(inSearch);

        var writer = new Thread(() -> index.insert(newer, new Point3f(501, 501, 501), (byte) 12, "new"),
                                "knn-writer");
        writer.setUncaughtExceptionHandler((t, e) -> failure.set(e));
        writer.start();
        awaitParked(writer); // blocked behind the reader, or finished if the reader did not exclude it
        resume.countDown();
        reader.join(10_000);
        writer.join(10_000);
        assertFalse(reader.isAlive(), "the reader did not finish");
        assertFalse(writer.isAlive(), "the writer did not finish");

        assertNull(failure.get());
        assertEquals(List.of(old), answer.get());
        assertEquals(List.of(newer), ask(index));
    }

    /** A reader arrives in the middle of a move: it waits, and sees the entity where the move put it. */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void aSearchDuringAWriteSeesTheFinishedWrite(Kind kind) throws Exception {
        var index = withOneFarEntity(kind);
        var mover = new Id(101);
        index.insert(mover, new Point3f(900, 900, 900), (byte) 12, "mover");
        assertEquals(List.of(new Id(100)), ask(index));
        var inWrite = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var answer = new AtomicReference<List<Id>>();
        var failure = new AtomicReference<Throwable>();

        var writer = new Thread(() -> index.updateEntity(mover, new Point3f(501, 501, 501), (byte) 12), "knn-writer");
        writer.setUncaughtExceptionHandler((t, e) -> failure.set(e));
        Id.hookOnce(writer, () -> {
            inWrite.countDown();
            await(resume);
        });
        writer.start();
        await(inWrite);

        var reader = new Thread(() -> answer.set(ask(index)), "knn-reader");
        reader.setUncaughtExceptionHandler((t, e) -> failure.set(e));
        reader.start();
        awaitParked(reader);
        resume.countDown();
        writer.join(10_000);
        reader.join(10_000);
        assertFalse(writer.isAlive(), "the writer did not finish");
        assertFalse(reader.isAlive(), "the reader did not finish");

        assertNull(failure.get());
        assertEquals(List.of(mover), answer.get());
        assertEquals(List.of(mover), ask(index));
    }

    /**
     * A query made by the writing thread from inside a move sees a half-made state. Whatever it returns must not be
     * cached for later queries.
     */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void aQueryFromInsideAWriteBypassesTheCache(Kind kind) {
        var index = withOneFarEntity(kind);
        var mover = new Id(101);
        index.insert(mover, new Point3f(900, 900, 900), (byte) 12, "mover");
        var midWrite = new ArrayList<List<Id>>();
        var hitsInsideWrites = new AtomicInteger();

        for (int hashCall = 1; hashCall <= 6; hashCall++) {
            var remaining = new AtomicInteger(hashCall);
            var target = hashCall % 2 == 1 ? new Point3f(501, 501, 501) : new Point3f(900, 900, 900);
            rearm(remaining, () -> {
                var before = index.getKNNPerformanceMetrics().cacheHits();
                midWrite.add(ask(index));
                midWrite.add(ask(index)); // would hit if the first had been cached
                hitsInsideWrites.addAndGet((int) (index.getKNNPerformanceMetrics().cacheHits() - before));
            });
            index.updateEntity(mover, target, (byte) 12);
            Id.HOOK.set(null);

            var expected = hashCall % 2 == 1 ? mover : new Id(100);
            assertEquals(List.of(expected), ask(index), "query after a move interrupted at hash call " + hashCall);
        }
        assertTrue(!midWrite.isEmpty(), "no query ran inside a write");
        assertEquals(0, hitsInsideWrites.get(), "a query inside a write was answered from the cache");
    }

    private static void rearm(AtomicInteger remaining, Runnable action) {
        Id.hookOnce(Thread.currentThread(), () -> {
            if (remaining.decrementAndGet() == 0) {
                action.run();
            } else {
                rearm(remaining, action);
            }
        });
    }
}
