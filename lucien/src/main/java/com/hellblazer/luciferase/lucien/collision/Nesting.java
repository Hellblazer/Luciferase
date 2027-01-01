// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;

/**
 * Which closed surfaces are hollows in others: those that lie wholly in one region of another and go through none of its
 * triangles, where that region is solid.
 */
final class Nesting {

    private final Cells cells;

    Nesting(Cells cells) {
        this.cells = cells;
    }

    /** Tell of each body whether it is a hollow, and in which bodies. */
    void solve() {
        var bodies = cells.bodies;
        var count = bodies.size();
        cells.hollow = new boolean[count];
        cells.holders = new int[count][0];
        if (count < 2) {
            return;
        }
        var in = new int[count][]; // the bodies each lies in
        var where = new int[count][]; // and in which of their regions
        var low = bodies.stream().map(b -> b.low).toArray(double[][]::new);
        var high = bodies.stream().map(b -> b.high).toArray(double[][]::new);
        var boxes = new Boxes(low, high);
        var near = new IntList();
        var holding = 0L; // how many times a body has been found to lie in another
        for (var i = 0; i < count; i++) {
            var h = bodies.get(i);
            var reach = 0.0;
            for (var k = 0; k < 3; k++) {
                reach = Math.max(reach, 4 * Math.max(Cells.ulp(h.low[k]), Cells.ulp(h.high[k])));
            }
            near.clear();
            boxes.meeting(new double[] { h.low[0] - reach, h.low[1] - reach, h.low[2] - reach },
                          new double[] { h.high[0] + reach, h.high[1] + reach, h.high[2] + reach }, near::add);
            near.sort();
            cells.budget.steps(near.size() + 1);
            var holds = new IntList();
            var at = new IntList();
            for (var x = 0; x < near.size(); x++) {
                var j = near.get(x);
                var o = bodies.get(j);
                if (i == j || o.regions < 2 || o.hollow() || !contains(o, h)) {
                    continue;
                }
                var r = lies(h, o);
                if (r != o.outer) {
                    cells.budget.list(Budget.Listed.HOLDERS, ++holding);
                    holds.add(j);
                    at.add(r);
                }
            }
            in[i] = holds.toArray();
            where[i] = at.toArray();
        }
        var order = new Integer[count];
        for (var i = 0; i < count; i++) {
            order[i] = i;
        }
        Arrays.sort(order, Comparator.comparingInt(i -> in[i].length));
        var farther = new int[count]; // by body: one more than the last body it was found to hold not directly
        for (var i : order) {
            for (var n : in[i]) {
                cells.budget.steps(in[n].length + 1);
                for (var m : in[n]) {
                    if (m != n) {
                        farther[m] = i + 1;
                    }
                }
            }
            var direct = new IntList();
            for (var x = 0; x < in[i].length; x++) {
                var m = in[i][x];
                if (farther[m] != i + 1 && cells.solid(m, where[i][x])) {
                    direct.add(m);
                }
            }
            cells.hollow[i] = direct.size() > 0;
            cells.holders[i] = direct.toArray();
        }
    }

    private static boolean contains(Body o, Body h) {
        for (var k = 0; k < 3; k++) {
            if (h.low[k] < o.low[k] - 4 * Cells.ulp(o.low[k]) || h.high[k] > o.high[k] + 4 * Cells.ulp(o.high[k])) {
                return false;
            }
        }
        return true;
    }

    /** The one region of o that h lies in, or the outer one if h goes through a triangle of o or it cannot be told. */
    private int lies(Body h, Body o) {
        var big = 0.0;
        for (var k = 0; k < 3; k++) {
            big = Math.max(big, Math.max(Math.abs(h.low[k]), Math.abs(h.high[k])));
        }
        var reach = 8 * Cells.ulp(big);
        // the triangles of h that have triangles of o near; which those are is asked again where it is needed, since all
        // of them at once can come to the triangles of h times those of o
        var touched = new BitSet();
        var near = new IntList();
        for (var i = 0; i < h.surfaces(); i++) {
            near(o, h.surface(i), reach, near);
            cells.budget.steps(near.size() + 1);
            cells.budget.list(Budget.Listed.TOUCHES, near.size());
            if (near.size() > 0) {
                touched.set(i);
            }
        }
        var found = -1;
        var free = touched.nextClearBit(0);
        if (free < h.surfaces()) {
            found = o.region(centre(h.surface(free)), cells.budget);
            if (touched.isEmpty() || found == o.outer) {
                return found;
            }
        }
        // sides of o's triangles going through a triangle of h
        for (var i = touched.nextSetBit(0); i >= 0; i = touched.nextSetBit(i + 1)) {
            near(o, h.surface(i), reach, near);
            for (var x = 0; x < near.size(); x++) {
                var j = near.get(x);
                if (!o.parts(j)) {
                    continue;
                }
                cells.budget.step();
                for (var e = 0; e < 3; e++) {
                    if (pierces(Tris.corner(o.surface(j), e), Tris.corner(o.surface(j), (e + 1) % 3),
                                h.surface(i))) {
                        return o.outer;
                    }
                }
            }
        }
        // each side of h, between the places where it meets o
        for (var i = touched.nextSetBit(0); i >= 0; i = touched.nextSetBit(i + 1)) {
            var t = h.surface(i);
            near(o, t, reach, near);
            for (var e = 0; e < 3; e++) {
                double[] p = Tris.corner(t, e), q = Tris.corner(t, (e + 1) % 3);
                var cuts = new TreeSet<>(List.of(0.0, 1.0));
                for (var x = 0; x < near.size(); x++) {
                    cells.budget.step();
                    meets(p, q, o.surface(near.get(x)), cuts);
                }
                Double previous = null;
                for (var s : cuts) {
                    if (previous != null) {
                        var m = (previous + s) / 2;
                        var r = ask(o, new double[] { p[0] + m * (q[0] - p[0]), p[1] + m * (q[1] - p[1]),
                                                      p[2] + m * (q[2] - p[2]) });
                        if (r >= 0) {
                            if (found < 0) {
                                found = r;
                            }
                            if (r != found || r == o.outer) {
                                return o.outer;
                            }
                        }
                    }
                    previous = s;
                }
            }
            var r = ask(o, centre(t));
            if (r >= 0) {
                if (found < 0) {
                    found = r;
                }
                if (r != found || r == o.outer) {
                    return o.outer;
                }
            }
        }
        return found < 0 ? o.outer : found;
    }

    /** Put in {@code near}, in order, the triangles of o whose boxes come within reach of the box of t. */
    private static void near(Body o, double[] t, double reach, IntList near) {
        var from = new double[3];
        var to = new double[3];
        Tris.box(t, from, to);
        for (var k = 0; k < 3; k++) {
            from[k] -= reach;
            to[k] += reach;
        }
        near.clear();
        o.meeting(from, to, near::add);
        near.sort();
    }

    private static double[] centre(double[] t) {
        return new double[] { (t[0] + t[3] + t[6]) / 3, (t[1] + t[4] + t[7]) / 3, (t[2] + t[5] + t[8]) / 3 };
    }

    /** The region of a place, or -1 if it is on o within its last places. */
    private int ask(Body o, double[] p) {
        cells.budget.step();
        var w = 4 * Cells.ulp(Math.max(Math.abs(p[0]), Math.max(Math.abs(p[1]), Math.abs(p[2]))));
        return o.within(p, w, cells.budget) ? -1 : o.region(p, cells.budget);
    }

    /** How surely the plane of a triangle with front n is known, and a point against it. */
    private static double give(double[] n, double[] t, double[] p) {
        var w = 0.0;
        for (var k = 0; k < 3; k++) {
            w += Math.abs(n[k]) * (Math.max(Cells.ulp(t[k]), Math.max(Cells.ulp(t[3 + k]), Cells.ulp(t[6 + k])))
                                   + Cells.ulp(p[k]));
        }
        return 2 * w;
    }

    /** The unit front of a triangle, or null. */
    private static double[] front(double[] t) {
        var n = Tris.front(Tris.corner(t, 0), Tris.corner(t, 1), Tris.corner(t, 2));
        return Tris.length(n) == 0 ? null : Tris.unit(n);
    }

    private static double height(double[] n, double[] t, double[] p) {
        return n[0] * (p[0] - t[0]) + n[1] * (p[1] - t[1]) + n[2] * (p[2] - t[2]);
    }

    /** How far inside the triangle's sides a place in its plane is. */
    private static double inside(double[] n, double[] t, double[] p) {
        var least = Double.POSITIVE_INFINITY;
        for (var e = 0; e < 3; e++) {
            var a = Tris.corner(t, e);
            var side = Tris.minus(Tris.corner(t, (e + 1) % 3), a);
            least = Math.min(least, Tris.dot(n, Tris.cross(side, Tris.minus(p, a))) / Tris.length(side));
        }
        return least;
    }

    /** Whether the side from p to q goes through the triangle, clear of the rounding. */
    private static boolean pierces(double[] p, double[] q, double[] t) {
        var n = front(t);
        if (n == null) {
            return false;
        }
        double hp = height(n, t, p), hq = height(n, t, q), wp = give(n, t, p), wq = give(n, t, q);
        if (!(hp > wp && hq < -wq || hp < -wp && hq > wq)) {
            return false;
        }
        var m = hp / (hp - hq);
        double[] at = { p[0] + m * (q[0] - p[0]), p[1] + m * (q[1] - p[1]), p[2] + m * (q[2] - p[2]) };
        return inside(n, t, at) > 4 * Cells.ulp(Math.max(Math.abs(at[0]), Math.max(Math.abs(at[1]), Math.abs(at[2]))));
    }

    /**
     * Where a side meets a triangle, as parts of its length: the place it goes through or lands, or both ends of what
     * lies in it.
     */
    private static void meets(double[] p, double[] q, double[] t, TreeSet<Double> cuts) {
        var n = front(t);
        if (n == null) {
            return;
        }
        double hp = height(n, t, p), hq = height(n, t, q), wp = give(n, t, p), wq = give(n, t, q);
        if (Math.abs(hp) > wp || Math.abs(hq) > wq) {
            if (hp > wp && hq > wq || hp < -wp && hq < -wq || hp == hq) {
                return;
            }
            var m = hp / (hp - hq);
            if (m > 0 && m < 1) {
                cuts.add(m);
            }
            return;
        }
        for (var e = 0; e < 3; e++) {
            var a = Tris.corner(t, e);
            var across = Tris.cross(n, Tris.minus(Tris.corner(t, (e + 1) % 3), a));
            double u = Tris.dot(across, Tris.minus(p, a)), v = Tris.dot(across, Tris.minus(q, a));
            if (u != v) {
                var m = u / (u - v);
                if (m > 0 && m < 1) {
                    cuts.add(m);
                }
            }
        }
    }
}
