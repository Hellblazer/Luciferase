/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.lucien.occlusion;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Three properties of {@link HierarchicalZBuffer} that each need a scene of their own, checked against geometry
 * computed in double precision from the same float matrices (Luciferase-8znoq.71): the rounding slack that grows with
 * the coordinates, the guard on corners at the eye plane, and the choice of the face turned to the eye.
 *
 * @author hal.hildebrand
 */
class HierarchicalZBufferSoundnessTest {

    private static final double FOV_DEGREES = 60.0;

    // ---- matrices (row-major, GL clip) ---------------------------------------------------------------------------

    private static float[] perspective(float near, float far) {
        float f = (float) (1.0 / Math.tan(Math.toRadians(FOV_DEGREES) / 2.0));
        float[] m = new float[16];
        m[0] = f;
        m[5] = f;
        m[10] = (far + near) / (near - far);
        m[11] = 2f * far * near / (near - far);
        m[14] = -1f;
        return m;
    }

    private static float[] identity() {
        float[] m = new float[16];
        m[0] = m[5] = m[10] = m[15] = 1f;
        return m;
    }

    /** Rotation about the viewing axis. */
    private static float[] roll(double theta) {
        var m = identity();
        m[0] = (float) Math.cos(theta);
        m[1] = (float) -Math.sin(theta);
        m[4] = (float) Math.sin(theta);
        m[5] = (float) Math.cos(theta);
        return m;
    }

    /** Rotation about the vertical axis: eye.x = c x + s z, eye.z = -s x + c z. */
    private static float[] yaw(double a) {
        var m = identity();
        m[0] = (float) Math.cos(a);
        m[2] = (float) Math.sin(a);
        m[8] = (float) -Math.sin(a);
        m[10] = (float) Math.cos(a);
        return m;
    }

    /** The exact product of the two float matrices, in double. */
    private static double[] viewProjection(float[] proj, float[] view) {
        var vp = new double[16];
        for (int r = 0; r < 4; r++) {
            for (int c = 0; c < 4; c++) {
                double sum = 0;
                for (int k = 0; k < 4; k++) {
                    sum += (double) proj[r * 4 + k] * (double) view[k * 4 + c];
                }
                vp[r * 4 + c] = sum;
            }
        }
        return vp;
    }

    /** Screen x, y (pixels) and clip w of a world point, in double. */
    private static double[] project(double[] vp, int width, int height, double x, double y, double z) {
        double w = vp[12] * x + vp[13] * y + vp[14] * z + vp[15];
        double px = ((vp[0] * x + vp[1] * y + vp[2] * z + vp[3]) / w + 1.0) * 0.5 * width;
        double py = ((vp[4] * x + vp[5] * y + vp[6] * z + vp[7]) / w + 1.0) * 0.5 * height;
        return new double[] { px, py, w };
    }

    private static double[][] corners(EntityBounds b) {
        var out = new double[8][];
        for (int i = 0; i < 8; i++) {
            out[i] = new double[] { (i & 1) == 0 ? b.getMinX() : b.getMaxX(), (i & 2) == 0 ? b.getMinY() : b.getMaxY(),
                                    (i & 4) == 0 ? b.getMinZ() : b.getMaxZ() };
        }
        return out;
    }

    /** Andrew's monotone chain, counter-clockwise. */
    private static List<double[]> hull(List<double[]> points) {
        var pts = new ArrayList<>(points);
        pts.sort(Comparator.<double[]>comparingDouble(p -> p[0]).thenComparingDouble(p -> p[1]));
        var h = new ArrayList<double[]>();
        for (int pass = 0; pass < 2; pass++) {
            int start = h.size();
            for (var p : pts) {
                while (h.size() >= start + 2 && cross(h.get(h.size() - 2), h.get(h.size() - 1), p) <= 0) {
                    h.remove(h.size() - 1);
                }
                h.add(p);
            }
            h.remove(h.size() - 1);
            java.util.Collections.reverse(pts);
        }
        return h;
    }

    private static double cross(double[] o, double[] a, double[] b) {
        return (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0]);
    }

    // ---- the rounding slack --------------------------------------------------------------------------------------

    /**
     * A box close to the eye projects to coordinates of 1e5 pixels and more, where a float is a hundredth of a pixel
     * wide, so a slanted edge of its face is known to a few thousandths of a pixel at best. A box sticking out of that
     * edge by less is not hidden by it, and the buffer must not say so. The search steers into the case that matters:
     * the camera is rolled to about 45 degrees, so the edge is a diagonal between corners whose two coordinates are
     * both large; the occludee is a point-sized box a hair inside the corner of one pixel (so the pixel is the only one
     * it touches, and the edge only has to pass a few thousandths of a pixel beyond it to claim the pixel); and the
     * slab's edge is moved, by bisection on the slab's corner, to pass a seeded few thousandths of a pixel inside the
     * occludee. A constant slack of a thousandth of a pixel lets the rounding of the corners decide this about once in a
     * thousand; the slack of eight ulps of the largest coordinate never. The tries are seeded, so every run
     * makes the same ones.
     */
    @Test
    void aBoxSticksOutOfTheDiagonalEdgeOfAHugeFaceByAFewThousandthsOfAPixelAndIsNotHidden() {
        final int size = 128;
        final var random = new Random(20_261_222L);
        final var proj = perspective(0.01f, 100f);
        int tried = 0, protruding = 0, violations = 0;
        double worstProtrusion = 0;
        for (int trial = 0; trial < 20_000; trial++) {
            float theta = (float) (Math.PI / 4 + (random.nextDouble() - 0.5) * 0.6);
            var view = roll(theta);
            var vp = viewProjection(proj, view);
            // The occludee: a point-sized box at (i + a, j + b), a and b a hair above the slack of a thousandth, so the
            // pixel (i, j) is the only one its rectangle touches and the pixel's corner (i, j) is the nearest to the
            // slab's edge, which lies on the small-x, small-y side.
            int i = 50 + random.nextInt(28), j = 50 + random.nextInt(28);
            double ex = i + 0.0016 + random.nextDouble() * 0.001, ey = j + 0.0016 + random.nextDouble() * 0.001;
            var box = boxAtScreen(view, size, ex, ey, 5.0, 2e-5f);
            // The slab's edge: bisect xmin so that the box sticks out of the hull by `want` pixels.
            double want = 1e-4 + random.nextDouble() * 0.004;
            double lo = -0.02, hi = 0.02;
            for (int it = 0; it < 60; it++) {
                double mid = 0.5 * (lo + hi);
                double p = protrusion(vp, size, new EntityBounds(new Point3f((float) mid, -20f, -0.06f),
                                                                 new Point3f(20f, 20f, -0.02f)), box);
                if (p > want) {
                    hi = mid; // sticks out too far: move the edge out
                } else {
                    lo = mid;
                }
            }
            float xmin = (float) (0.5 * (lo + hi));
            var occluder = new EntityBounds(new Point3f(xmin, -20f, -0.06f), new Point3f(20f, 20f, -0.02f));
            double protrusion = protrusion(vp, size, occluder, box);
            tried++;
            if (!(protrusion > 1e-6 && protrusion < 0.1)) {
                continue;
            }
            protruding++;
            var buffer = new HierarchicalZBuffer(size, size, 3);
            buffer.updateCamera(view, proj, 0.01f, 100f);
            buffer.renderOccluder(occluder);
            if (buffer.isOccluded(box)) {
                violations++;
                worstProtrusion = Math.max(worstProtrusion, protrusion);
            }
        }
        System.out.println("slack search: tried " + tried + ", protruding " + protruding + ", violations " + violations);
        assertTrue(protruding > 10_000, "the search made enough tries that stick out of the edge: " + protruding + " of "
                                       + tried);
        assertTrue(violations == 0, violations + " of " + protruding + " boxes that stick out of the edge of a huge face"
                                    + " were called hidden, by up to " + worstProtrusion + " px");
    }

    /** How far the box's projection sticks out of the hull of the occluder's projection, in pixels (double). */
    private static double protrusion(double[] vp, int size, EntityBounds occluder, EntityBounds box) {
        var projected = new ArrayList<double[]>();
        for (var c : corners(occluder)) {
            projected.add(project(vp, size, size, c[0], c[1], c[2]));
        }
        var h = hull(projected);
        double worst = -Double.MAX_VALUE;
        for (var c : corners(box)) {
            var q = project(vp, size, size, c[0], c[1], c[2]);
            double inside = Double.MAX_VALUE; // min over edges of the distance inside the edge
            for (int i = 0; i < h.size(); i++) {
                var a = h.get(i);
                var b = h.get((i + 1) % h.size());
                double len = Math.hypot(b[0] - a[0], b[1] - a[1]);
                inside = Math.min(inside, cross(a, b, q) / len); // counter-clockwise: positive is inside
            }
            worst = Math.max(worst, -inside);
        }
        return worst;
    }

    /**
     * A box of half size {@code half}, world axis-aligned, whose centre projects to ({@code px}, {@code py}) at clip w
     * {@code w} (the camera is a rotation only).
     */
    private static EntityBounds boxAtScreen(float[] view, int size, double px, double py, double w, float half) {
        double f = 1.0 / Math.tan(Math.toRadians(FOV_DEGREES) / 2.0);
        double ex = (2.0 * px / size - 1.0) * w / f;
        double ey = (2.0 * py / size - 1.0) * w / f;
        double ez = -w;
        // eye = R world, so world = R^T eye.
        double x = view[0] * ex + view[4] * ey + view[8] * ez;
        double y = view[1] * ex + view[5] * ey + view[9] * ez;
        double z = view[2] * ex + view[6] * ey + view[10] * ez;
        return new EntityBounds(new Point3f((float) (x - half), (float) (y - half), (float) (z - half)),
                                new Point3f((float) (x + half), (float) (y + half), (float) (z + half)));
    }

    // ---- the guard on corners at the eye plane -------------------------------------------------------------------

    /**
     * A box that passes through the eye plane has corners behind the eye, where the projection of a point is not its
     * screen position: the corners at {@code w < 0} land mirrored near the middle of the screen, inside the wall that
     * stands in front of the far corners, and read as deeper than the wall. Such a box reaches in front of the wall
     * and is visible. Without the guard on {@code w} the buffer calls it hidden.
     */
    @Test
    void aBoxThroughTheEyePlaneIsNotHiddenByAWallBeyondTheEye() {
        var buffer = new HierarchicalZBuffer(256, 256, 4);
        var view = identity();
        var proj = perspective(1f, 100f);
        buffer.updateCamera(view, proj, 1f, 100f);
        buffer.renderOccluder(new EntityBounds(new Point3f(-100f, -100f, -11f), new Point3f(100f, 100f, -10f)));
        assertTrue(buffer.isOccluded(new EntityBounds(new Point3f(-1f, -1f, -30f), new Point3f(1f, 1f, -20f))),
                   "a box beyond the wall is hidden by it");
        assertFalse(buffer.isOccluded(new EntityBounds(new Point3f(-1f, -1f, -30f), new Point3f(1f, 1f, 1f))),
                    "a box from behind the eye to beyond the wall is not hidden");
        assertFalse(buffer.isOccluded(new EntityBounds(new Point3f(-1f, -1f, -30f), new Point3f(1f, 1f, 0f))),
                    "nor one that reaches the eye plane exactly");
    }

    // ---- the face turned to the eye ------------------------------------------------------------------------------

    /**
     * The box is to the right of the eye and the camera is turned ten degrees to the left of the line to it, so the
     * face of the box at the small x is the one the eye sees, while the face at the large x is the shallower one in
     * view depth. Rendering the face turned to the eye covers the pixels behind it; picking the shallower face
     * instead covers a quad that is off to the side, and the entity behind the visible face is not found hidden. The
     * entity is placed from the face's quad in double precision, at the middle of it and deeper than its deepest
     * corner, so it is hidden by the face whatever the code does.
     */
    @Test
    void anEntityBehindTheFaceTurnedToTheEyeIsHiddenByIt() {
        final int size = 256;
        var buffer = new HierarchicalZBuffer(size, size, 4);
        var view = yaw(Math.asin(-0.17));
        var proj = perspective(1f, 100f);
        buffer.updateCamera(view, proj, 1f, 100f);
        var vp = viewProjection(proj, view);
        var occluder = new EntityBounds(new Point3f(4f, -3f, -24f), new Point3f(14f, 3f, -16f));
        buffer.renderOccluder(occluder);

        // The quad of the face at x = 4 and its deepest corner, in double.
        double[][] quad = new double[4][];
        double deepest = 0;
        float[][] yz = { { -3f, -24f }, { 3f, -24f }, { 3f, -16f }, { -3f, -16f } };
        for (int k = 0; k < 4; k++) {
            var p = project(vp, size, size, 4.0, yz[k][0], yz[k][1]);
            quad[k] = p;
            deepest = Math.max(deepest, p[2]);
            assertTrue(p[2] > 0 && p[0] > 0 && p[0] < size && p[1] > 0 && p[1] < size,
                       "the face is on screen: " + p[0] + "," + p[1] + " w " + p[2]);
        }
        double cx = 0, cy = 0;
        for (var p : quad) {
            cx += p[0] / 4;
            cy += p[1] / 4;
        }
        for (int k = 0; k < 4; k++) {
            var p = quad[k];
            var q = quad[(k + 1) % 4];
            double len = Math.hypot(q[0] - p[0], q[1] - p[1]);
            assertTrue(Math.abs(cross(p, q, new double[] { cx, cy })) / len > 2.0,
                       "the middle of the face is more than 2 px from its edge " + k);
        }
        var entity = boxAtScreen(view, size, cx, cy, deepest + 2.0, 0.02f);
        assertTrue(buffer.isOccluded(entity), "the entity behind the visible face is hidden by it");
    }
}
