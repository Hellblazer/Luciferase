// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.collision.MeshContactScenes.Model;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.List;
import java.util.Locale;

import static com.hellblazer.luciferase.lucien.collision.MeshContactScenes.box;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Meshes with no contact between them, and flat ones: what the mesh against mesh contact answers for them. */
@Timeout(60)
class MeshContactNullTest {

    private static MeshShape triangle(Point3f a, Point3f b, Point3f c) {
        return Model.of(List.of(a, b, c), new int[][] { { 0, 1, 2 } }).mesh();
    }

    @Test
    void trianglesThatDoNotCrossReportNoCollision() {
        // the boxes of the two overlap, the triangles do not
        var first = triangle(new Point3f(0, 0, 0), new Point3f(4, 0, 0), new Point3f(0, 4, 0));
        var second = triangle(new Point3f(4, 4, -1), new Point3f(4, 3, 1), new Point3f(3, 4, 1));

        var result = first.collidesWith(second);

        assertFalse(result.collides);
        assertTrue(result.contactManifold.isEmpty());
    }

    /** A known limit: only surfaces that cross or touch are met, so a mesh inside a closed mesh is not. */
    @Test
    void aMeshWhollyInsideAnotherReportsNoCollision() {
        var outer = box(0, 0, 0, 10, 10, 10).mesh();
        var inner = box(4, 4, 4, 6, 6, 6).mesh();

        assertFalse(inner.collidesWith(outer).collides);
        assertFalse(outer.collidesWith(inner).collides);
    }

    // What follows is what this contact does, not what it should: recorded so that a change to it is seen

    /** A contact is reported with a triangle that is a line, of depth 1 named one way round and of none the other. */
    @Test
    void aTriangleWithNoAreaIsReportedToMeet() {
        var line = triangle(new Point3f(1, 1, -1), new Point3f(1, 1, 0), new Point3f(1, 1, 1));
        var face = triangle(new Point3f(0, 0, 0), new Point3f(4, 0, 0), new Point3f(0, 4, 0));

        assertEquals("depth 1.0000 along 0.000 0.000 -1.000", answer(line, face));
        assertEquals("depth 0.0000 along 0.000 -1.000 0.000", answer(face, line));
    }

    /** A contact is reported between two small parallel triangles 0.001 apart. */
    @Test
    void smallParallelTrianglesThatAreApartAreReportedToMeet() {
        var corners = List.of(new Point3f(0, 0, 0), new Point3f(0.01f, 0, 0.005f), new Point3f(0, 0.01f, 0.003f));
        var normal = new Vector3f(-0.5f, -0.3f, 1);
        normal.normalize();
        normal.scale(0.001f);
        var lifted = corners.stream().map(c -> {
            var p = new Point3f(c);
            p.add(normal);
            return p;
        }).toList();
        var first = triangle(corners.get(0), corners.get(1), corners.get(2));
        var second = triangle(lifted.get(0), lifted.get(1), lifted.get(2));

        assertEquals("depth 0.0010 along 0.432 0.259 -0.864", answer(first, second));
    }

    /** A flat mesh that is not convex, an L lying flat, and a rod through the upright of the L. */
    @Test
    void aRodThroughAFlatLIsAnswered() {
        var ell = Model.of(List.of(new Point3f(0, 0, 0), new Point3f(2, 0, 0), new Point3f(2, 0, 0.5f),
                                   new Point3f(0.5f, 0, 0.5f), new Point3f(0.5f, 0, 2), new Point3f(0, 0, 2)),
                           new int[][] { { 0, 1, 2 }, { 0, 2, 3 }, { 0, 3, 4 }, { 0, 4, 5 } });
        var rod = box(0.4f, -1, 1, 0.6f, 1, 1.2f);

        assertEquals("depth 1.0000 along 0.000 1.000 0.000", answer(rod.mesh(), ell.mesh()));
    }

    private static String answer(MeshShape first, MeshShape second) {
        var result = first.collidesWith(second);
        if (!result.collides) {
            return "none";
        }
        var normal = result.normalFromFirst();
        return String.format(Locale.ROOT, "depth %.4f along %.3f %.3f %.3f", result.penetrationDepth, normal.x + 0,
                             normal.y + 0, normal.z + 0);
    }
}
