package com.hellblazer.sentry;

import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3d;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What holds of a tetrahedralization of tracked points inside the grid's four corners, whatever order the points came
 * in.
 */
final class TetrahedralizationInvariants {

    private TetrahedralizationInvariants() {
    }

    /**
     * The mesh is a tetrahedralization of the bounding tetrahedron whose vertices are the grid's {@code points} tracked
     * vertices and the four corners.
     */
    static void assertWellFormed(Grid grid, int points) {
        var tracked = new ArrayList<Vertex>();
        grid.forEach(tracked::add);
        assertEquals(points, grid.size(), "grid size");
        assertEquals(points, tracked.size(), "vertices held");

        var tets = grid.tetrahedrons();
        var index = new IdentityHashMap<Vertex, Integer>();
        var edges = new HashSet<Long>();
        int hullFaces = 0;
        double volume = 0;
        for (var tet : tets) {
            assertFalse(tet.isDeleted(), "a deleted tetrahedron is in the mesh");
            var v = tet.getVertices();
            var ids = new int[4];
            for (int i = 0; i < 4; i++) {
                ids[i] = index.computeIfAbsent(v[i], k -> index.size());
                for (int j = 0; j < i; j++) {
                    assertTrue(ids[i] != ids[j], () -> "a vertex appears twice in " + tet);
                    edges.add((long) Math.min(ids[i], ids[j]) << 32 | Math.max(ids[i], ids[j]));
                }
            }
            assertTrue(Tetrahedron.orientation(v[3], v[0], v[1], v[2]) >= 0, () -> "inverted: " + tet);
            volume += volume(v);
            for (var face : Grid.VERTICES) {
                var neighbor = tet.getNeighbor(face);
                if (neighbor == null) {
                    hullFaces++;
                    continue;
                }
                assertTrue(tets.contains(neighbor), () -> "a neighbor outside the mesh of " + tet);
                boolean back = false;
                for (var other : Grid.VERTICES) {
                    back |= neighbor.getNeighbor(other) == tet;
                }
                assertTrue(back, () -> "a neighbor does not point back to " + tet);
            }
        }
        assertEquals(4, hullFaces, "the only unshared faces are those of the bounding tetrahedron");

        Set<Vertex> corners = Collections.newSetFromMap(new IdentityHashMap<>());
        var meshedPoints = new HashSet<Point3f>();
        index.keySet().forEach(v -> meshedPoints.add(new Point3f(v)));
        for (var corner : grid.extent()) {
            assertTrue(meshedPoints.contains(new Point3f(corner)), "corner missing: " + corner);
            corners.add(corner);
        }
        assertEquals(points + 4, index.size(), "mesh vertices are the tracked ones and the corners");
        for (var vertex : tracked) {
            var adjacent = vertex.getAdjacent();
            assertNotNull(adjacent, () -> "no adjacent tetrahedron for " + vertex);
            assertTrue(tets.contains(adjacent), () -> "stale adjacent tetrahedron for " + vertex);
            assertTrue(adjacent.includes(vertex), () -> "adjacent tetrahedron without " + vertex);
        }

        // Euler's relation for a tetrahedralized ball with four boundary faces: T = E - V - 1
        assertEquals(edges.size() - index.size() - 1, tets.size(), "Euler relation");
        var bounding = volume(grid.extent());
        assertEquals(bounding, volume, bounding * 1e-9, "the tetrahedra fill the bounding tetrahedron");
    }

    /** No tracked vertex is strictly inside the circumsphere of any tetrahedron. */
    static void assertDelaunay(Grid grid) {
        for (var tet : grid.tetrahedrons()) {
            assertTrue(tet.isDelaunay(grid), () -> "a vertex is inside the circumsphere of " + tet);
        }
    }

    private static double volume(Vertex[] v) {
        var origin = new Point3d(v[0].x, v[0].y, v[0].z);
        var a = edge(origin, v[1]);
        var b = edge(origin, v[2]);
        var c = edge(origin, v[3]);
        var cross = new Vector3d();
        cross.cross(b, c);
        return Math.abs(a.dot(cross)) / 6;
    }

    private static Vector3d edge(Point3d origin, Vertex to) {
        return new Vector3d(to.x - origin.x, to.y - origin.y, to.z - origin.z);
    }
}
