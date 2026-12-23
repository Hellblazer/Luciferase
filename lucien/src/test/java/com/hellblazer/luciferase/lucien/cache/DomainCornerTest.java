package com.hellblazer.luciferase.lucien.cache;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.VolumeBounds;
import com.hellblazer.luciferase.lucien.cache.KnnCacheCorrectnessTest.Id;
import com.hellblazer.luciferase.lucien.cache.KnnCacheCorrectnessTest.IdGenerator;
import com.hellblazer.luciferase.lucien.cache.KnnCacheCorrectnessTest.Kind;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Point3f;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The far corner of the coordinate domain has the largest Morton code there is, and a query region around it reaches
 * past the domain. The Prism index is not here: its domain is a triangle that does not contain the corner.
 *
 * @author hal.hildebrand
 */
// a separate thread: the failure this guards against is a loop that does not end
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class DomainCornerTest {

    private static final float MAX = Constants.MAX_COORD;

    @BeforeAll
    static void failOnABrokenRangeInsteadOfScanning() {
        KnnSearcher.propagateRangeFailures = true;
    }

    @AfterAll
    static void scanOnABrokenRange() {
        KnnSearcher.propagateRangeFailures = false;
    }

    private static AbstractSpatialIndex<?, Id, String> withCornerEntity(Kind kind) {
        var index = kind.create();
        index.insert(new Id(1), new Point3f(MAX, MAX, MAX), (byte) 21, "corner");
        index.insert(new Id(2), new Point3f(1000, 1000, 1000), (byte) 21, "far off");
        return index;
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = { "OCTREE", "TETREE", "SFC_ARRAY", "PYRAMID" })
    void kNearestAtTheFarCorner(Kind kind) {
        var index = withCornerEntity(kind);
        var corner = new Point3f(MAX, MAX, MAX);

        for (var maxDistance : new float[] { 0, 1, 1000, MAX - 1 }) {
            assertEquals(List.of(new Id(1)), index.kNearestNeighbors(corner, 5, maxDistance), "within " + maxDistance);
        }
        assertEquals(List.of(new Id(1)), index.kNearestNeighbors(corner, 1, Float.MAX_VALUE));
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = { "OCTREE", "TETREE", "SFC_ARRAY", "PYRAMID" })
    void rangeQueriesAtAndPastTheFarCorner(Kind kind) {
        var index = withCornerEntity(kind);

        assertEquals(List.of(new Id(1)), index.entitiesInRegion(new Spatial.Cube(MAX - 151, MAX - 151, MAX - 151, 151)),
                     "ending at the corner");
        assertEquals(List.of(new Id(1)), index.entitiesInRegion(new Spatial.Cube(MAX - 151, MAX - 151, MAX - 151, 300)),
                     "reaching past the corner");
        assertEquals(2, index.entitiesInRegion(new Spatial.Cube(0, 0, 0, 3_000_000)).size(), "the whole domain");
        assertTrue(index.bounding(new Spatial.Cube(MAX - 151, MAX - 151, MAX - 151, 300)).findAny().isPresent(),
                   "the nodes of the region");
    }

    /** A query region may begin below the domain as well: its corner has no code until it is brought back. */
    @ParameterizedTest
    @EnumSource(value = Kind.class, names = { "OCTREE", "SFC_ARRAY", "PYRAMID" })
    void nodesOfARegionReachingBelowTheDomain(Kind kind) {
        var index = withCornerEntity(kind);
        var region = new Spatial.Cube(-10, -10, -10, 2000);

        assertTrue(index.bounding(region).findAny().isPresent());
        assertEquals(List.of(new Id(2)), index.entitiesInRegion(region));
    }

    /** The Tetree does not take such a region. */
    @Test
    void theTetreeRejectsARegionReachingBelowTheDomain() {
        var index = withCornerEntity(Kind.TETREE);
        var region = new Spatial.Cube(-10, -10, -10, 2000);

        assertThrows(IllegalArgumentException.class, () -> index.entitiesInRegion(region));
        assertThrows(IllegalArgumentException.class, () -> index.bounding(region));
        assertThrows(IllegalArgumentException.class, () -> index.boundedBy(region));
    }

    /**
     * The Octree's own search for the nodes in a box works in cell codes, which below the finest level are not the
     * codes the stored keys carry. No query of the index calls it at present.
     */
    @Test
    void theOctreeNodeSearchFindsCellsBelowTheFinestLevel() {
        class Probe extends Octree<Id, String> {
            Probe() {
                super(new IdGenerator(), 10, (byte) 12);
            }

            Set<MortonKey> nodesIn(VolumeBounds bounds) {
                return findNodesIntersectingBounds(bounds);
            }
        }
        var index = new Probe();
        index.insert(new Id(1), new Point3f(100_000, 100_000, 100_000), (byte) 12, "one");
        index.insert(new Id(2), new Point3f(900_000, 900_000, 900_000), (byte) 12, "far off");

        var nodes = index.nodesIn(new VolumeBounds(99_000, 99_000, 99_000, 101_000, 101_000, 101_000));

        assertEquals(1, nodes.size(), "the node of the entity in the box");
    }

    /** A region past the domain on one axis is covered by the cells the level has, and no others. */
    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2 })
    void cellsOfARegionPastTheDomainStayWithinTheLevel(int axis) {
        var index = new Octree<Id, String>(new IdGenerator());
        var level = (byte) 5;
        var max = new float[] { 100, 100, 100 };
        max[axis] = 3_000_000;

        var intervals = index.cellsQ(new VolumeBounds(0, 0, 0, max[0], max[1], max[2]), level);

        var cells = intervals.stream()
                             .mapToLong(i -> i.end().getMortonCode() - i.start().getMortonCode() + 1)
                             .sum();
        assertEquals(1 << level, cells, "a row of cells along the axis");
        assertTrue(intervals.stream().allMatch(i -> i.end().getMortonCode() < 1L << (3 * level)), "cells of the level");
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = { "OCTREE", "TETREE", "SFC_ARRAY", "PYRAMID" })
    void boundedEntitiesCollideAtTheFarCorner(Kind kind) {
        var index = kind.create();
        var bounds = new EntityBounds(new Point3f(MAX - 20, MAX - 20, MAX - 20), new Point3f(MAX, MAX, MAX));
        index.insert(new Id(1), new Point3f(MAX - 10, MAX - 10, MAX - 10), (byte) 21, "one", bounds);
        index.insert(new Id(2), new Point3f(MAX - 5, MAX - 5, MAX - 5), (byte) 21, "two", bounds);

        assertFalse(index.findCollisions(new Id(1)).isEmpty(), "of one entity");
        assertFalse(index.findAllCollisions().isEmpty(), "all");
    }

    /**
     * The SFC range query turns a region into intervals of cell codes. At the far corner the walk over them used to
     * start again without end, and below the finest level the codes were not the ones the stored keys carry.
     */
    @ParameterizedTest
    @ValueSource(bytes = { 5, 10, 15, 21 })
    void theSfcRangeQueryAtEveryLevel(byte level) {
        var index = new SFCArrayIndex<Id, String>(new IdGenerator());
        var corner = new Point3f(MAX, MAX, MAX);
        var middle = new Point3f(1_000_000, 700_000, 300_000);
        index.insert(new Id(1), corner, level, "corner");
        index.insert(new Id(2), middle, level, "middle");

        assertEquals(List.of(new Id(1)),
                     index.entitiesInRegionSFC(new VolumeBounds(MAX - 3, MAX - 3, MAX - 3, MAX, MAX, MAX), level),
                     "at the corner");
        assertEquals(List.of(new Id(2)), index.entitiesInRegionSFC(
        new VolumeBounds(999_999, 699_999, 299_999, 1_000_001, 700_001, 300_001), level), "in the middle");
    }
}
