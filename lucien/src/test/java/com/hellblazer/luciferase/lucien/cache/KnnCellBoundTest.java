package com.hellblazer.luciferase.lucien.cache;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.cache.KnnCacheCorrectnessTest.Id;
import com.hellblazer.luciferase.lucien.cache.KnnCacheCorrectnessTest.Kind;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.prism.PrismKey;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The nearest-cells search stops at the first cell farther than the k-th candidate. These cases sit on that edge: the
 * cell's distance must never exceed the computed distance of anything in it, not even by a rounding, and a cell at
 * exactly the k-th distance must still be searched.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class KnnCellBoundTest {

    @BeforeAll
    static void failOnABrokenRangeInsteadOfScanning() {
        KnnSearcher.propagateRangeFailures = true;
    }

    @AfterAll
    static void scanOnABrokenRange() {
        KnnSearcher.propagateRangeFailures = false;
    }

    static List<Id> bruteForce(Map<Id, Point3f> entities, Point3f query, int k, float maxDistance) {
        record Hit(Id id, float distance) {
        }
        var hits = new ArrayList<Hit>();
        entities.forEach((id, p) -> {
            var distance = query.distance(p);
            if (distance <= maxDistance) {
                hits.add(new Hit(id, distance));
            }
        });
        hits.sort(Comparator.comparingDouble((Hit h) -> h.distance()).thenComparing(h -> h.id()));
        return hits.stream().limit(k).map(Hit::id).toList();
    }

    /**
     * Distances near 3.6e6 are rounded to a quarter: many entities tie, and a cell bound may not be finer than that.
     * The entities sit a thousandth short of the far corner of their level-21 cells.
     */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void distancesThatRoundToATieAreBrokenById(Kind kind) {
        var wrong = new ArrayList<String>();
        for (int seed = 0; seed < 60; seed++) {
            var random = new Random(seed);
            var index = kind.create();
            var entities = new LinkedHashMap<Id, Point3f>();
            for (int i = 0; i < 40; i++) {
                var id = new Id(i);
                var p = new Point3f(random.nextInt(16) + 0.999f, random.nextInt(16) + 0.999f,
                                    random.nextInt(16) + 0.999f);
                index.insert(id, p, (byte) 21, "e");
                entities.put(id, p);
            }
            for (int q = 0; q < 20; q++) {
                var query = new Point3f(2096636 + random.nextInt(64), 2096256 + random.nextInt(64),
                                        2096993 + random.nextInt(64));
                var expected = bruteForce(entities, query, 10, Float.MAX_VALUE);
                var actual = index.kNearestNeighbors(query, 10, Float.MAX_VALUE);
                if (!expected.equals(actual)) {
                    wrong.add("seed " + seed + " " + query + " expected " + expected + " got " + actual);
                }
            }
        }
        assertEquals(0, wrong.size(), () -> wrong.size() + " wrong of 1200, first " + wrong.getFirst());
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = { "OCTREE", "TETREE", "SFC_ARRAY" })
    void aCellAtExactlyTheKthDistanceIsSearched(Kind kind) {
        var index = kind.create();
        var query = new Point3f(1024, 1024, 1024);
        // the lower id is in the neighbouring cell of the level, which begins exactly as far away as the other entity is
        index.insert(new Id(1), new Point3f(2048, 1024, 1024), (byte) 10, "next cell");
        index.insert(new Id(2), new Point3f(0, 1024, 1024), (byte) 10, "this cell");

        assertEquals(List.of(new Id(1)), index.kNearestNeighbors(query, 1, Float.MAX_VALUE));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void atOnePointTheLowerIdWinsAtWhateverLevel(Kind kind) {
        var point = new Point3f(4096, 4096, 4096);
        for (var levels : new int[][] { { 6, 18 }, { 18, 6 } }) {
            var index = kind.create();
            index.insert(new Id(1), point, (byte) levels[0], "lower");
            index.insert(new Id(2), point, (byte) levels[1], "higher");

            assertEquals(List.of(new Id(1)), index.kNearestNeighbors(point, 1, Float.MAX_VALUE),
                         "levels " + levels[0] + ", " + levels[1]);
        }
    }

    /** A small integer grid and mixed levels: ties at the k-th distance across cells of every size. */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void tiesAcrossCellsOfAnIntegerGrid(Kind kind) {
        var wrong = new ArrayList<String>();
        for (int seed = 0; seed < 6; seed++) {
            var random = new Random(seed);
            var index = kind.create();
            var entities = new LinkedHashMap<Id, Point3f>();
            for (int i = 0; i < 80; i++) {
                var id = new Id(random.nextInt(1 << 20) * 100L + i);
                var p = new Point3f(1000 + 8 * random.nextInt(6), 1000 + 8 * random.nextInt(6),
                                    1000 + 8 * random.nextInt(6));
                index.insert(id, p, (byte) (12 + random.nextInt(8)), "e");
                entities.put(id, p);
            }
            for (int q = 0; q < 60; q++) {
                var query = new Point3f(996 + 4 * random.nextInt(14), 996 + 4 * random.nextInt(14),
                                        996 + 4 * random.nextInt(14));
                var k = 1 + random.nextInt(5);
                var expected = bruteForce(entities, query, k, Float.MAX_VALUE);
                var actual = index.kNearestNeighbors(query, k, Float.MAX_VALUE);
                if (!expected.equals(actual)) {
                    wrong.add("seed " + seed + " " + query + " k=" + k + " expected " + expected + " got " + actual);
                }
            }
        }
        assertEquals(0, wrong.size(), () -> wrong.size() + " wrong of 360, first " + wrong.getFirst());
    }

    /** A prism holds positions that its float arithmetic puts just outside the bounds computed for it. */
    @Test
    void aPositionJustOutsideItsPrismIsStillBounded() {
        var prism = new ExposedPrism();
        var escaped = new Point3f(477050.78f, 477050.8f, 514404.28f);
        var level = (byte) 12;
        var box = (Spatial.aabb) prism.bounds(prism.key(escaped, level));
        var below = new float[] { box.originX() - escaped.x, box.originY() - escaped.y, box.originZ() - escaped.z };
        var above = new float[] { escaped.x - box.extentX(), escaped.y - box.extentY(), escaped.z - box.extentZ() };
        var axis = -1;
        float side = 0;
        for (int i = 0; i < 3; i++) {
            if (below[i] > 0) {
                axis = i;
                side = -1; // the query goes further below: the box is farther from it than the entity is
            } else if (above[i] > 0) {
                axis = i;
                side = 1;
            }
        }
        assertTrue(axis >= 0, "the position is inside its prism's bounds, so this shows nothing: " + box);

        var query = new Point3f(escaped);
        add(query, axis, side * 1024);
        var tied = new Point3f(query);
        add(tied, (axis + 1) % 3, 1024);
        assertEquals(query.distance(escaped), query.distance(tied), "a tie by construction");
        prism.insert(new Id(1), escaped, level, "outside its bounds");
        prism.insert(new Id(2), tied, (byte) 21, "tied");

        assertEquals(List.of(new Id(1)), prism.kNearestNeighbors(query, 1, Float.MAX_VALUE));
    }

    private static void add(Point3f point, int axis, float delta) {
        if (axis == 0) {
            point.x += delta;
        } else if (axis == 1) {
            point.y += delta;
        } else {
            point.z += delta;
        }
    }

    private static final class ExposedPrism extends Prism<Id, String> {
        ExposedPrism() {
            super(new KnnCacheCorrectnessTest.IdGenerator(), 1_000_000f, 21);
        }

        PrismKey key(Point3f position, byte level) {
            return calculateSpatialIndex(position, level);
        }

        Spatial bounds(PrismKey key) {
            return getNodeBounds(key);
        }
    }

    /** A position outside the domain is filed under one key whose box it is not in: that cell has no bound. */
    @Test
    void anEntityNoRootPyramidOwnsIsFound() {
        AbstractSpatialIndex<?, Id, String> pyramid = Kind.PYRAMID.create();
        var point = new Point3f(3000000, 100, 100);
        pyramid.insert(new Id(1), point, (byte) 12, "unowned");

        assertEquals(List.of(new Id(1)), pyramid.kNearestNeighbors(point, 1, 1));
        assertEquals(List.of(new Id(1)), pyramid.kNearestNeighbors(point, 1, Float.MAX_VALUE));
    }
}
