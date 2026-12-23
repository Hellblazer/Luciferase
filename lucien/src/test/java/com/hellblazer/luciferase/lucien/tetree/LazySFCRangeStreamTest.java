// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.VolumeBounds;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link LazySFCRangeStream} and {@link LazyRangeIterator} against every tetrahedron of a level, taken by descent from
 * the six roots.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class LazySFCRangeStreamTest {

    private static final Tet ROOT = new Tet(0, 0, 0, (byte) 0, (byte) 0);

    private static List<Tet> allAt(int level) {
        var tets = new ArrayList<Tet>();
        for (var type = 0; type < 6; type++) {
            tets.add(Tet.rootTetrahedron((byte) type));
        }
        for (var l = 0; l < level; l++) {
            var next = new ArrayList<Tet>();
            for (var tet : tets) {
                for (var child = 0; child < 8; child++) {
                    next.add(tet.child(child));
                }
            }
            tets = next;
        }
        return tets;
    }

    private static VolumeBounds box(Random random) {
        float top = Constants.lengthAtLevel((byte) 0);
        var low = new float[3];
        var high = new float[3];
        for (var axis = 0; axis < 3; axis++) {
            low[axis] = random.nextFloat() * top;
            high[axis] = Math.min(top, low[axis] + random.nextFloat() * top / 2);
        }
        return new VolumeBounds(low[0], low[1], low[2], high[0], high[1], high[2]);
    }

    @Test
    void aStreamedRangeHoldsTheTetrahedraOfTheEagerResult() {
        var random = new Random(31);
        var tets = allAt(3);
        var expectedInAll = 0;
        for (var i = 0; i < 100; i++) {
            var box = box(random);
            Set<TetreeKey<?>> expected = tets.stream()
                                             .filter(t -> RangeHandleTest.meets(t.coordinates(), box))
                                             .map(Tet::tmIndex)
                                             .collect(Collectors.toSet());
            expectedInAll += expected.size();
            var handle = new RangeHandle(ROOT, box, true, (byte) 3);

            var streamed = LazySFCRangeStream.stream(handle).toList();

            assertEquals(expected.size(), streamed.size(), "keys for " + box);
            assertEquals(expected, new HashSet<Object>(streamed), "keys for " + box);
            var parts = LazySFCRangeStream.streamMultiple(Arrays.stream(handle.split(4))).toList();
            assertEquals(expected.size(), parts.size(), "keys of the parts of " + box);
            assertEquals(expected, new HashSet<Object>(parts), "keys of the parts of " + box);
        }
        assertTrue(expectedInAll > 1000, "tetrahedra expected: " + expectedInAll);
    }

    /** The whole domain at level 12 is 4 * 10^11 tetrahedra: only a lazy stream gives the first of them. */
    @Test
    void theStreamDoesNotBuildTheRange() {
        float top = Constants.lengthAtLevel((byte) 0);
        var everything = new RangeHandle(ROOT, new VolumeBounds(0, 0, 0, top, top, top), true, (byte) 12);
        var pulled = new AtomicInteger();

        var first = LazySFCRangeStream.streamMultiple(Stream.of(everything, everything))
                                      .peek(key -> pulled.incrementAndGet())
                                      .limit(3)
                                      .toList();

        assertEquals(3, first.size());
        assertEquals(3, pulled.get());
    }

    /** The keys from one key to another of a level are those the key order puts between them. */
    @Test
    void theIteratorYieldsTheKeysBetweenItsEndsInKeyOrder() {
        for (var level = 1; level <= 3; level++) {
            var sorted = allAt(level).stream().sorted((a, b) -> compare(a.tmIndex(), b.tmIndex())).toList();
            var random = new Random(level);
            for (var i = 0; i < 40; i++) {
                var from = i == 0 ? 0 : random.nextInt(sorted.size());
                var to = i == 0 ? sorted.size() - 1 : Math.min(sorted.size() - 1, from + random.nextInt(60));
                var iterator = new LazyRangeIterator(sorted.get(from), sorted.get(to));
                var found = new ArrayList<TetreeKey<?>>();
                iterator.forEachRemaining(found::add);
                var between = sorted.subList(from, to + 1).stream().map(Tet::tmIndex).toList();
                var range = "level " + level + " keys " + from + " to " + to;
                assertEquals(between, found, range);
                assertEquals(between.size(), new LazyRangeIterator(sorted.get(from), sorted.get(to)).estimateSize(),
                             range);
                var split = new LazySFCRangeStream.ParallelTetreeRangeSpliterator(sorted.get(from), sorted.get(to));
                assertEquals(between, StreamSupport.stream(split, true).toList(), range);
            }
        }
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static int compare(TetreeKey a, TetreeKey b) {
        return a.compareTo(b);
    }
}
