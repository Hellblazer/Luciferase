// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.collision.ExactPlaces.Place;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Cuts triangles where they meet one another, so that after it any two have nothing in common but corners and whole
 * sides, or are the same triangle. Only then do the triangles round each side tell what the regions are. The corners are
 * taken as exact, and so is every place worked out from them: two triangles that cross, touch or lie on one another do
 * so for certain, and the same place found in two ways is one corner.
 * <p>
 * Triangles that lie on one another in one plane are cut together, so that what two or more of them cover is one piece
 * that names them all. A triangle of no area is left as it is.
 */
final class Meet {

    /**
     * A piece of a plane: its corners, going round counterclockwise as seen along the plane's axis, and the triangles
     * that cover it, each as one more than its number, negative when it faces the other way.
     */
    record Piece(int[] corners, List<Integer> from) {
    }

    private final Corners     corners;
    private final int[][]     triangles;
    private final Budget      budget;
    private final ExactPlaces places;
    private final BitSet      flat     = new BitSet();
    private final BitSet      replaced = new BitSet();
    /** Places found that are not yet corners, each named -1 less its number here. */
    private final List<Place> pending  = new ArrayList<>();
    private final Map<Place, Integer> pendingNames = new HashMap<>();
    /** By triangle: what must be cut into it, a corner or a place each, or the two ends of a side; each once. */
    private final Map<Integer, Map<Long, int[]>> into = new HashMap<>();
    private final int[]       group;
    private final BitSet      coplanar = new BitSet();

    Meet(Corners corners, int[][] triangles, Budget budget) {
        this.corners = corners;
        this.triangles = triangles;
        this.budget = budget;
        places = new ExactPlaces(corners, triangles);
        group = new int[triangles.length];
        for (var i = 0; i < group.length; i++) {
            group[i] = i;
        }
    }

    ExactPlaces places() {
        return places;
    }

    /** The triangles that the pieces stand for, which are those to be dropped. */
    BitSet replaced() {
        return replaced;
    }

    /** The pieces of the triangles that meet one another; those that meet nothing are not among them. */
    List<Piece> cut() {
        for (var i = 0; i < triangles.length; i++) {
            var t = triangles[i];
            if (places.turn(t[0], t[1], t[2], places.dominantAxis(t[0], t[1], t[2])) == 0) {
                flat.set(i);
            }
        }
        compareAll();
        if (into.isEmpty() && coplanar.isEmpty()) {
            return List.of();
        }
        replaced.or(coplanar);
        into.keySet().forEach(replaced::set);
        replaced.stream().forEach(i -> {
            for (var q : triangles[i]) {
                places.note(q);
            }
        });
        into.values().forEach(cuts -> cuts.values().forEach(cut -> {
            for (var name : cut) {
                if (name >= 0) {
                    places.note(name);
                }
            }
        }));
        var groups = new TreeMap<Integer, List<Integer>>();
        replaced.stream()
                .forEach(i -> groups.computeIfAbsent(Cells.find(group, i), k -> new ArrayList<>()).add(i));
        var pieces = new ArrayList<Piece>();
        for (var members : groups.values()) {
            var plane = new PlaneCut(places, corners, triangles,
                                     members.stream().mapToInt(Integer::intValue).toArray(), budget);
            plane.run(into, this::resolve, pieces);
        }
        return pieces;
    }

    /** Compare every two triangles whose boxes meet. */
    private void compareAll() {
        var low = new double[triangles.length][3];
        var high = new double[triangles.length][3];
        for (var i = 0; i < triangles.length; i++) {
            for (var k = 0; k < 3; k++) {
                double a = corners.at(triangles[i][0])[k], b = corners.at(triangles[i][1])[k];
                var c = corners.at(triangles[i][2])[k];
                low[i][k] = Math.min(a, Math.min(b, c));
                high[i][k] = Math.max(a, Math.max(b, c));
            }
        }
        var boxes = new Boxes(low, high);
        var near = new IntList();
        for (var i = 0; i < triangles.length; i++) {
            near.clear();
            var self = i;
            boxes.meeting(low[i], high[i], j -> {
                if (j > self) {
                    near.add(j);
                }
            });
            budget.steps(near.size() + 1);
            near.sort();
            for (var k = 0; k < near.size(); k++) {
                compare(i, near.get(k));
            }
        }
    }

    /** Note what triangles i and j must be cut by, or that they lie on one another. */
    private void compare(int i, int j) {
        if (flat.get(i) || flat.get(j)) {
            return;
        }
        int[] a = triangles[i], b = triangles[j];
        var shared = 0;
        for (var x : a) {
            for (var y : b) {
                if (x == y) {
                    shared++;
                }
            }
        }
        var sidesOfB = sidesOfPlane(a, b);
        var zeros = count(sidesOfB, 0);
        if (zeros == 3) {
            comparePlanar(i, j);
            return;
        }
        if (shared >= 2 || shared > 0 && zeros == shared && oneSided(sidesOfB)) {
            return;
        }
        if (sidesOfB[0] == sidesOfB[1] && sidesOfB[1] == sidesOfB[2]) {
            return;
        }
        var sidesOfA = sidesOfPlane(b, a);
        if (count(sidesOfA, 0) == shared && oneSided(sidesOfA)) {
            return;
        }
        var found = new LinkedHashSet<Integer>();
        through(a, b, sidesOfB, found);
        through(b, a, sidesOfA, found);
        if (found.isEmpty()) {
            return;
        }
        var cut = tidied(found, a, b);
        note(i, a, cut);
        note(j, b, cut);
    }

    private void comparePlanar(int i, int j) {
        int[] a = triangles[i], b = triangles[j];
        if (overlap(a, b)) {
            coplanar.set(i);
            coplanar.set(j);
            int x = Cells.find(group, i), y = Cells.find(group, j);
            if (x != y) {
                group[Math.max(x, y)] = Math.min(x, y);
            }
            return;
        }
        for (var q : b) {
            if (!has(a, q) && within(a, q)) {
                keep(i, new int[] { q });
            }
        }
        for (var q : a) {
            if (!has(b, q) && within(b, q)) {
                keep(j, new int[] { q });
            }
        }
    }

    /** For each corner of b, which side of a's plane it is on; 0 for a corner they share. */
    private int[] sidesOfPlane(int[] a, int[] b) {
        var sides = new int[3];
        for (var k = 0; k < 3; k++) {
            sides[k] = has(a, b[k]) ? 0 : places.side(a[0], a[1], a[2], b[k]);
        }
        return sides;
    }

    private static int count(int[] values, int value) {
        var n = 0;
        for (var x : values) {
            if (x == value) {
                n++;
            }
        }
        return n;
    }

    private static boolean oneSided(int[] sides) {
        return sides[0] >= 0 && sides[1] >= 0 && sides[2] >= 0 || sides[0] <= 0 && sides[1] <= 0 && sides[2] <= 0;
    }

    private static boolean has(int[] triangle, int corner) {
        return triangle[0] == corner || triangle[1] == corner || triangle[2] == corner;
    }

    /** The places where the sides of b go through a or end on it. */
    private void through(int[] a, int[] b, int[] sidesOfB, LinkedHashSet<Integer> found) {
        for (var k = 0; k < 3; k++) {
            int p = b[k], q = b[(k + 1) % 3];
            if (sidesOfB[k] == 0) {
                if (has(a, p) || within(a, p)) {
                    found.add(p);
                }
                continue;
            }
            if (sidesOfB[k] * sidesOfB[(k + 1) % 3] >= 0) {
                continue;
            }
            int x = places.side(p, q, a[0], a[1]), y = places.side(p, q, a[1], a[2]), z = places.side(p, q, a[2], a[0]);
            if (Math.min(x, Math.min(y, z)) < 0 && Math.max(x, Math.max(y, z)) > 0) {
                continue;
            }
            found.add(name(crossing(a, p, q)));
        }
    }

    /** Where the side from p to q crosses the plane of a. */
    private Place crossing(int[] a, int p, int q) {
        Place from = places.place(p), to = places.place(q);
        var f = places.volume(a[0], a[1], a[2], from);
        var g = places.volume(a[0], a[1], a[2], to);
        return Place.reduced(to.x().multiply(f).subtract(from.x().multiply(g)),
                             to.y().multiply(f).subtract(from.y().multiply(g)),
                             to.z().multiply(f).subtract(from.z().multiply(g)),
                             to.w().multiply(f).subtract(from.w().multiply(g)));
    }

    private int name(Place p) {
        return pendingNames.computeIfAbsent(p, k -> {
            pending.add(k);
            return -pending.size();
        });
    }

    private Place placeOf(int name) {
        return name >= 0 ? places.place(name) : pending.get(-name - 1);
    }

    private int resolve(int name) {
        return name >= 0 ? name : places.corner(pending.get(-name - 1));
    }

    /** The one or two places of a cut, a place that is a corner of either triangle named by that corner. */
    private int[] tidied(LinkedHashSet<Integer> found, int[] a, int[] b) {
        var cut = found.stream().mapToInt(Integer::intValue).toArray();
        var mixed = false;
        for (var name : cut) {
            mixed |= name < 0;
        }
        if (!mixed || cut.length == 1) {
            return cut;
        }
        var distinct = new LinkedHashSet<Place>();
        for (var name : cut) {
            distinct.add(placeOf(name));
        }
        if (distinct.size() > 2) {
            throw new IllegalStateException("two triangles that cross have three places in common on one line");
        }
        var out = new int[distinct.size()];
        var n = 0;
        for (var place : distinct) {
            var name = Integer.MIN_VALUE;
            for (var triangle : new int[][] { a, b }) {
                for (var q : triangle) {
                    if (places.place(q).equals(place)) {
                        name = q;
                    }
                }
            }
            out[n++] = name == Integer.MIN_VALUE ? name(place) : name;
        }
        return out;
    }

    private void note(int i, int[] triangle, int[] cut) {
        var all = true;
        for (var name : cut) {
            all &= name >= 0 && has(triangle, name);
        }
        if (!all) {
            keep(i, cut);
        }
    }

    /**
     * What is to be cut counts as pieces as it is found: it is kept until its plane is cut, and takes up room. Found
     * again, it is neither kept nor counted.
     */
    private void keep(int i, int[] cut) {
        int a = cut[0], b = cut[cut.length - 1];
        var key = (long) Math.min(a, b) << 32 | Math.max(a, b) & 0xffffffffL;
        if (into.computeIfAbsent(i, k -> new LinkedHashMap<>()).putIfAbsent(key, cut) == null) {
            budget.piece();
        }
    }

    /** Whether a corner in the plane of a triangle is in it or on its rim. */
    private boolean within(int[] a, int q) {
        var axis = places.dominantAxis(a[0], a[1], a[2]);
        int x = places.turn(a[0], a[1], q, axis), y = places.turn(a[1], a[2], q, axis);
        var z = places.turn(a[2], a[0], q, axis);
        return x >= 0 && y >= 0 && z >= 0 || x <= 0 && y <= 0 && z <= 0;
    }

    /** Whether two triangles in one plane lie on one another, not only along their rims. */
    private boolean overlap(int[] a, int[] b) {
        var axis = places.dominantAxis(a[0], a[1], a[2]);
        for (var w = 0; w < 2; w++) {
            var p = w == 0 ? a : b;
            var q = w == 0 ? b : a;
            var way = places.turn(p[0], p[1], p[2], axis);
            if (way == 0) {
                return false;
            }
            for (var e = 0; e < 3; e++) {
                var outside = true;
                for (var x : q) {
                    outside &= way * places.turn(p[e], p[(e + 1) % 3], x, axis) <= 0;
                }
                if (outside) {
                    return false;
                }
            }
        }
        return true;
    }
}
