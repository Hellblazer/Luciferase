// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.sentry;

import com.hellblazer.luciferase.geometry.HilbertCurveComparator;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link Vertex#compareTo} is one total order over any mix of plain vertices and {@link HilbertVertex}es.
 */
class VertexOrderingTest {

    private static HilbertVertex hilbert(float x, float y, float z, HilbertCurveComparator curve) {
        var vertex = new HilbertVertex(x, y, z);
        vertex.setHilbertComparator(curve);
        return vertex;
    }

    private static List<Vertex> mixed(long seed) {
        var random = new Random(seed);
        var near = new HilbertCurveComparator(0, 0, 0, 100, 100, 100);
        var wide = new HilbertCurveComparator(0, 0, 0, 1000, 1000, 1000);
        var vertices = new ArrayList<Vertex>();
        for (int i = 0; i < 48; i++) {
            float x = random.nextFloat() * 100, y = random.nextFloat() * 100, z = random.nextFloat() * 100;
            vertices.add(switch (i % 4) {
                case 0 -> new Vertex(x, y, z);
                case 1 -> hilbert(x, y, z, near);
                case 2 -> hilbert(x, y, z, wide);
                default -> new HilbertVertex(x, y, z);
            });
        }
        // one position as several kinds, and a second position in the same integer cell
        vertices.add(new Vertex(10.25f, 20.5f, 30.75f));
        vertices.add(new Vertex(10.25f, 20.5f, 30.75f));
        vertices.add(new Vertex(10.75f, 20.5f, 30.75f));
        vertices.add(new HilbertVertex(10.25f, 20.5f, 30.75f));
        vertices.add(hilbert(10.25f, 20.5f, 30.75f, near));
        return vertices;
    }

    @Test
    void anyMixHasOneTotalOrder() {
        var vertices = mixed(0x5EEDL);
        for (var a : vertices) {
            for (var b : vertices) {
                int ab = Integer.signum(a.compareTo(b));
                assertEquals(-ab, Integer.signum(b.compareTo(a)), () -> "antisymmetry: " + a + " / " + b);
                for (var c : vertices) {
                    int bc = Integer.signum(b.compareTo(c));
                    if (ab <= 0 && bc <= 0) {
                        int ac = Integer.signum(a.compareTo(c));
                        assertTrue(ab == 0 && bc == 0 ? ac == 0 : ac < 0,
                                   () -> "transitivity: " + a + " / " + b + " / " + c);
                    }
                }
            }
        }
        var sorted = new ArrayList<>(vertices);
        Collections.sort(sorted);
        for (int i = 0; i < sorted.size(); i++) {
            for (int j = i + 1; j < sorted.size(); j++) {
                assertTrue(sorted.get(i).compareTo(sorted.get(j)) <= 0, "sorted out of order at " + i + "," + j);
            }
        }
    }

    @Test
    void plainVerticesCompareEqualOnlyWhenEqual() {
        var vertex = new Vertex(10.25f, 20.5f, 30.75f);
        var sameCell = new Vertex(10.75f, 20.5f, 30.75f);
        assertTrue(vertex.compareTo(sameCell) < 0, "two positions in one integer cell are ordered by coordinates");
        assertTrue(sameCell.compareTo(vertex) > 0);
        assertEquals(0, vertex.compareTo(new Vertex(10.25f, 20.5f, 30.75f)));
        assertEquals(0, new Vertex(0f, 1f, 2f).compareTo(new Vertex(-0.0f, 1f, 2f)), "-0 equals 0");

        var random = new Random(7);
        var plain = new ArrayList<Vertex>();
        for (int i = 0; i < 200; i++) {
            // half-integer lattice over 8 integer cells: many cells hold several positions, many positions repeat
            plain.add(new Vertex(random.nextInt(4) / 2f, random.nextInt(4) / 2f, random.nextInt(4) / 2f));
        }
        assertEquals(new HashSet<>(plain).size(), new TreeSet<>(plain).size(),
                     "a sorted set keeps exactly the distinct positions");
    }
}
