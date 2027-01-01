// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.collision.ExactPlaces.Place;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.IntUnaryOperator;

/**
 * The triangles of one plane, and what the others cut into them, as one triangulation of that plane whose sides run
 * along every side and cut of them all. Each triangle of it that some of the given triangles cover is a piece.
 * <p>
 * The triangulation is in a corner numbering of its own. Of its triangle t, {@code vertex[3t + k]} is a corner,
 * {@code across[3t + k]} the triangle over the side opposite that corner (-1 for none) and {@code line[3t + k]} the
 * line that side is on (-1 for a side that is no part of any triangle or cut given).
 */
final class PlaneCut {

    private final ExactPlaces places;
    private final Corners     corners;
    private final int[][]     triangles;
    private final int[]       group;
    private final Budget      budget;
    private final int         axis;
    private final Random      luck = new Random(1);

    private int[] vertex = new int[48];
    private int[] across = new int[48];
    private int[] line   = new int[48];
    private int   size;
    private int   last;

    private final IntList               name  = new IntList();
    private final IntList               home  = new IntList();
    private final Map<Integer, Integer> local = new HashMap<>();
    /** The lines, each by the two corners it goes through. */
    private final List<int[]>           lines = new ArrayList<>();

    PlaneCut(ExactPlaces places, Corners corners, int[][] triangles, int[] group, Budget budget) {
        this.places = places;
        this.corners = corners;
        this.triangles = triangles;
        this.group = group;
        this.budget = budget;
        var first = triangles[group[0]];
        axis = places.dominantAxis(first[0], first[1], first[2]);
    }

    /** Cut, and add the pieces to {@code pieces}. */
    void run(Map<Integer, Map<Long, int[]>> into, IntUnaryOperator resolve, List<Meet.Piece> pieces) {
        var lone = group.length == 1;
        if (lone) {
            var q = counterclockwise(group[0]);
            lines.add(new int[] { q[1], q[2] });
            lines.add(new int[] { q[2], q[0] });
            lines.add(new int[] { q[0], q[1] });
            set(size++, local(q[0]), local(q[1]), local(q[2]), -1, -1, -1, 0, 1, 2);
        } else {
            enclose();
            triangulate();
        }
        var done = new HashSet<Long>();
        for (var i : group) {
            for (var cut : into.getOrDefault(i, Map.of()).values()) {
                var x = resolve.applyAsInt(cut[0]);
                insert(local(x));
                if (cut.length == 1) {
                    continue;
                }
                var y = resolve.applyAsInt(cut[1]);
                if (x == y || !done.add(Sides.key(x, y))) {
                    continue;
                }
                insert(local(y));
                lines.add(new int[] { x, y });
                segment(local(x), local(y), lines.size() - 1);
            }
        }
        var covering = new ArrayList<List<Integer>>(Collections.nCopies(size, null));
        for (var i : group) {
            var q = counterclockwise(i);
            var signed = triangles[i][1] == q[1] ? i + 1 : -i - 1;
            if (lone) {
                for (var t = 0; t < size; t++) {
                    covering.set(t, List.of(signed));
                }
                break;
            }
            flood(local(q[0]), local(q[1]), local(q[2]), signed, covering);
        }
        for (var t = 0; t < size; t++) {
            if (covering.get(t) != null) {
                pieces.add(new Meet.Piece(new int[] { name.get(vertex[3 * t]), name.get(vertex[3 * t + 1]),
                                                      name.get(vertex[3 * t + 2]) }, covering.get(t)));
            }
        }
    }

    private int[] counterclockwise(int i) {
        var q = triangles[i].clone();
        if (places.turn(q[0], q[1], q[2], axis) < 0) {
            var t = q[1];
            q[1] = q[2];
            q[2] = t;
        }
        return q;
    }

    private int local(int corner) {
        var found = local.get(corner);
        if (found != null) {
            return found;
        }
        var x = name.size();
        name.add(corner);
        home.add(-1);
        local.put(corner, x);
        return x;
    }

    private int turn(int a, int b, int c) {
        budget.step();
        return places.turn(name.get(a), name.get(b), name.get(c), axis);
    }

    private boolean ahead(int a, int b, int x) {
        return places.ahead(name.get(a), name.get(b), name.get(x), axis);
    }

    /** Start with one triangle far about everything in the group. */
    private void enclose() {
        int u = (axis + 1) % 3, w = (axis + 2) % 3;
        var most = Double.MIN_NORMAL;
        for (var i : group) {
            for (var q : triangles[i]) {
                most = Math.max(most, Math.max(Math.abs(corners.at(q)[u]), Math.abs(corners.at(q)[w])));
            }
        }
        var far = Math.scalb(1.0, 5 + Math.getExponent(most));
        var out = new int[3];
        var at = new double[][] { { -far, -far }, { far, -far }, { 0, far } };
        for (var k = 0; k < 3; k++) {
            var p = new double[3];
            p[u] = at[k][0];
            p[w] = at[k][1];
            out[k] = local(places.apart(p));
        }
        set(size++, out[0], out[1], out[2], -1, -1, -1, -1, -1, -1);
    }

    /** Put in the corners of the group's triangles, in no order of theirs, and then their sides. */
    private void triangulate() {
        var all = new LinkedHashSet<Integer>();
        for (var i : group) {
            for (var q : triangles[i]) {
                all.add(q);
            }
        }
        var mixed = new ArrayList<>(all);
        Collections.shuffle(mixed, luck);
        for (var q : mixed) {
            insert(local(q));
        }
        for (var i : group) {
            var q = counterclockwise(i);
            for (var k = 0; k < 3; k++) {
                lines.add(new int[] { q[k], q[(k + 1) % 3] });
                segment(local(q[k]), local(q[(k + 1) % 3]), lines.size() - 1);
            }
        }
    }

    /** Say of every piece within the triangle a, b, d that it is covered by {@code signed}. */
    private void flood(int a, int b, int d, int signed, List<List<Integer>> covering) {
        var start = -1;
        var around = about(a);
        for (var i = 0; i < around.size(); i++) {
            var x = around.get(i);
            var y = vertex[x - x % 3 + (x % 3 + 1) % 3];
            if (turn(a, b, y) == 0 && ahead(a, b, y)) {
                start = x / 3;
            }
        }
        var queue = new ArrayDeque<Integer>();
        var seen = new HashSet<Integer>();
        queue.add(start);
        seen.add(start);
        Integer covered = signed; // one object in every list
        while (!queue.isEmpty()) {
            var t = queue.poll();
            var list = covering.get(t);
            if (list == null) {
                list = new ArrayList<>(2);
                covering.set(t, list);
            }
            budget.covering();
            list.add(covered);
            for (var k = 0; k < 3; k++) {
                int x = vertex[3 * t + (k + 1) % 3], y = vertex[3 * t + (k + 2) % 3], next = across[3 * t + k];
                if (next < 0 || seen.contains(next)) {
                    continue;
                }
                if (line[3 * t + k] >= 0 && (turn(a, b, x) == 0 && turn(a, b, y) == 0
                                             || turn(b, d, x) == 0 && turn(b, d, y) == 0
                                             || turn(d, a, x) == 0 && turn(d, a, y) == 0)) {
                    continue;
                }
                seen.add(next);
                queue.add(next);
            }
        }
    }

    private void set(int t, int a, int b, int c, int na, int nb, int nc, int la, int lb, int lc) {
        if (3 * t + 3 > vertex.length) {
            vertex = Arrays.copyOf(vertex, 2 * vertex.length);
            across = Arrays.copyOf(across, vertex.length);
            line = Arrays.copyOf(line, vertex.length);
        }
        var i = 3 * t;
        vertex[i] = a;
        vertex[i + 1] = b;
        vertex[i + 2] = c;
        across[i] = na;
        across[i + 1] = nb;
        across[i + 2] = nc;
        line[i] = la;
        line[i + 1] = lb;
        line[i + 2] = lc;
        home.set(a, t);
        home.set(b, t);
        home.set(c, t);
    }

    /** A new triangle of the triangulation, counted as a piece: what grows without bound is cut off here. */
    private int grow() {
        budget.piece();
        return size++;
    }

    /** In triangle o, what was {@code was} is now {@code is}. */
    private void renamed(int o, int was, int is) {
        if (o >= 0) {
            for (var k = 0; k < 3; k++) {
                if (across[3 * o + k] == was) {
                    across[3 * o + k] = is;
                    return;
                }
            }
        }
    }

    private void insert(int p) {
        if (home.get(p) >= 0) {
            return;
        }
        var t = last < size ? last : 0;
        walk:
        while (true) {
            var from = luck.nextInt(3);
            for (var z = 0; z < 3; z++) {
                var k = (from + z) % 3;
                if (turn(vertex[3 * t + (k + 1) % 3], vertex[3 * t + (k + 2) % 3], p) < 0) {
                    t = across[3 * t + k];
                    if (t < 0) {
                        throw new IllegalStateException("a place is off its plane");
                    }
                    continue walk;
                }
            }
            break;
        }
        last = t;
        for (var k = 0; k < 3; k++) {
            if (turn(vertex[3 * t + (k + 1) % 3], vertex[3 * t + (k + 2) % 3], p) == 0) {
                split(t, k, p);
                return;
            }
        }
        int a = vertex[3 * t], b = vertex[3 * t + 1], c = vertex[3 * t + 2];
        int na = across[3 * t], nb = across[3 * t + 1], nc = across[3 * t + 2];
        int la = line[3 * t], lb = line[3 * t + 1], lc = line[3 * t + 2];
        int x = grow(), y = grow();
        set(t, a, b, p, x, y, nc, -1, -1, lc);
        set(x, b, c, p, y, t, na, -1, -1, la);
        set(y, c, a, p, t, x, nb, -1, -1, lb);
        renamed(na, t, x);
        renamed(nb, t, y);
    }

    /** A corner on the side of t opposite its corner k. */
    private void split(int t, int k, int p) {
        int o = vertex[3 * t + k], a = vertex[3 * t + (k + 1) % 3], b = vertex[3 * t + (k + 2) % 3];
        var na = across[3 * t + (k + 1) % 3]; // over b to o
        var nb = across[3 * t + (k + 2) % 3]; // over o to a
        var la = line[3 * t + (k + 1) % 3];
        var lb = line[3 * t + (k + 2) % 3];
        var on = line[3 * t + k];
        var r = across[3 * t + k];
        var x = grow();
        var y = r >= 0 ? grow() : -1;
        set(t, o, a, p, y, x, nb, on, -1, lb);
        set(x, o, p, b, r, na, t, on, la, -1);
        renamed(na, t, x);
        if (r < 0) {
            return;
        }
        var m = 0;
        while (across[3 * r + m] != t || vertex[3 * r + (m + 1) % 3] != b) {
            m++;
        }
        var q = vertex[3 * r + m];
        int ma = across[3 * r + (m + 1) % 3], mb = across[3 * r + (m + 2) % 3];
        int ka = line[3 * r + (m + 1) % 3], kb = line[3 * r + (m + 2) % 3];
        set(r, q, b, p, x, y, mb, on, -1, kb);
        set(y, q, p, a, t, ma, r, on, ka, -1);
        renamed(ma, r, y);
    }

    private int indexOf(int t, int a) {
        return vertex[3 * t] == a ? 0 : vertex[3 * t + 1] == a ? 1 : 2;
    }

    /** The places of a corner in the triangles that have it, each as three times the triangle and which corner. */
    private IntList about(int a) {
        var out = new IntList();
        var first = home.get(a);
        var t = first;
        do {
            var k = indexOf(t, a);
            out.add(3 * t + k);
            if (out.size() > size) {
                throw new IllegalStateException("the triangles about a corner go round for ever");
            }
            t = across[3 * t + (k + 1) % 3];
        } while (t >= 0 && t != first);
        if (t < 0) {
            t = first;
            while (true) {
                var k = indexOf(t, a);
                t = across[3 * t + (k + 2) % 3];
                if (t < 0) {
                    break;
                }
                out.add(3 * t + indexOf(t, a));
            }
        }
        budget.steps(out.size());
        return out;
    }

    private void mark(int e, int on) {
        line[e] = on;
        var o = across[e];
        if (o < 0) {
            return;
        }
        var t = e / 3;
        int a = vertex[3 * t + (e % 3 + 1) % 3], b = vertex[3 * t + (e % 3 + 2) % 3];
        for (var k = 0; k < 3; k++) {
            if (vertex[3 * o + (k + 1) % 3] == b && vertex[3 * o + (k + 2) % 3] == a) {
                line[3 * o + k] = on;
            }
        }
    }

    /** The place in the triangulation of the side from y to z. */
    private int side(int y, int z) {
        var around = about(y);
        for (var i = 0; i < around.size(); i++) {
            var x = around.get(i);
            int t = x / 3, k = x % 3;
            if (vertex[3 * t + (k + 1) % 3] == z) {
                return 3 * t + (k + 2) % 3;
            }
            if (vertex[3 * t + (k + 2) % 3] == z) {
                return 3 * t + (k + 1) % 3;
            }
        }
        throw new IllegalStateException("there is no such side");
    }

    /** Make the way from a to b go along sides, and say they are on the line {@code on}. */
    private void segment(int a, int b, int on) {
        go:
        while (a != b) {
            budget.step();
            var through = -1;
            var around = about(a);
            for (var i = 0; i < around.size(); i++) {
                var x = around.get(i);
                int t = x / 3, k = x % 3, y = vertex[3 * t + (k + 1) % 3], z = vertex[3 * t + (k + 2) % 3];
                int turnY = turn(a, b, y), turnZ = turn(a, b, z);
                if (turnY == 0 && ahead(a, b, y)) {
                    mark(3 * t + (k + 2) % 3, on);
                    a = y;
                    continue go;
                }
                if (turnZ == 0 && ahead(a, b, z)) {
                    mark(3 * t + (k + 1) % 3, on);
                    a = z;
                    continue go;
                }
                if (turnY < 0 && turnZ > 0) {
                    through = x;
                }
            }
            if (through < 0) {
                throw new IllegalStateException("a side has no way on");
            }
            a = across(a, b, through, on);
        }
    }

    /**
     * Go from a through the triangle at {@code through} towards b until a corner on the way or a line across it, cut what
     * was gone through anew along the way, and answer how far that got.
     */
    private int across(int a, int b, int through, int on) {
        var passed = new ArrayList<Integer>();
        var right = new ArrayList<Integer>();
        var left = new ArrayList<Integer>();
        int t = through / 3, k = through % 3, end;
        right.add(vertex[3 * t + (k + 1) % 3]);
        left.add(vertex[3 * t + (k + 2) % 3]);
        while (true) {
            budget.step();
            passed.add(t);
            int y = vertex[3 * t + (k + 1) % 3], z = vertex[3 * t + (k + 2) % 3];
            if (line[3 * t + k] >= 0) {
                var p = local(crossing(lines.get(line[3 * t + k]), lines.get(on)));
                if (home.get(p) >= 0) {
                    throw new IllegalStateException("two lines cross at a corner that is there already");
                }
                split(t, k, p);
                segment(a, p, on);
                return p;
            }
            var o = across[3 * t + k];
            var m = 0;
            while (vertex[3 * o + m] == y || vertex[3 * o + m] == z) {
                m++;
            }
            var q = vertex[3 * o + m];
            var way = turn(a, b, q);
            if (way == 0) {
                end = q;
                passed.add(o);
                break;
            }
            (way < 0 ? right : left).add(q);
            // on through the side that has a corner on either hand
            t = o;
            var keep = way < 0 ? y : z;
            k = indexOf(o, keep);
        }
        retriangulate(a, end, left, right, passed);
        mark(side(a, end), on);
        return end;
    }

    private record Outer(int next, int line) {
    }

    /** What the way goes through is cut anew, on the left of it and on the right. */
    private void retriangulate(int a, int end, List<Integer> left, List<Integer> right, List<Integer> passed) {
        var rim = new HashMap<Long, Outer>();
        var gone = new HashSet<>(passed);
        for (var x : passed) {
            for (var k = 0; k < 3; k++) {
                var key = directed(vertex[3 * x + (k + 1) % 3], vertex[3 * x + (k + 2) % 3]);
                if (!gone.contains(across[3 * x + k])) {
                    rim.put(key, new Outer(across[3 * x + k], line[3 * x + k]));
                } else if (line[3 * x + k] >= 0) {
                    rim.put(key, new Outer(-2, line[3 * x + k]));
                }
            }
        }
        var made = new ArrayList<int[]>();
        fill(a, end, left, made);
        Collections.reverse(right);
        fill(end, a, right, made);
        if (made.size() != passed.size()) {
            throw new IllegalStateException("cutting anew made a different number of triangles");
        }
        var inner = new HashMap<Long, Integer>();
        for (var x = 0; x < made.size(); x++) {
            for (var k = 0; k < 3; k++) {
                inner.put(directed(made.get(x)[(k + 1) % 3], made.get(x)[(k + 2) % 3]), passed.get(x));
            }
        }
        for (var x = 0; x < made.size(); x++) {
            var m = made.get(x);
            var next = new int[3];
            var on = new int[3];
            for (var k = 0; k < 3; k++) {
                int y = m[(k + 1) % 3], z = m[(k + 2) % 3];
                var within = inner.get(directed(z, y));
                var outer = rim.get(directed(y, z));
                on[k] = outer == null ? -1 : outer.line;
                next[k] = within != null ? within : outer.next;
                if (within == null) {
                    renamedSide(outer.next, z, y, passed.get(x));
                }
            }
            set(passed.get(x), m[0], m[1], m[2], next[0], next[1], next[2], on[0], on[1], on[2]);
        }
    }

    private static long directed(int from, int to) {
        return (long) from << 32 | to;
    }

    private void renamedSide(int o, int a, int b, int is) {
        if (o >= 0) {
            for (var k = 0; k < 3; k++) {
                if (vertex[3 * o + (k + 1) % 3] == a && vertex[3 * o + (k + 2) % 3] == b) {
                    across[3 * o + k] = is;
                }
            }
        }
    }

    private record Span(int a, int b, List<Integer> up) {
    }

    /**
     * Triangles on the left of the way from a to b, up to the corners given in turn: first the one that has the corner
     * nearest to it, then those on either side of that one.
     */
    private void fill(int a, int b, List<Integer> up, List<int[]> made) {
        var stack = new ArrayDeque<Span>();
        stack.push(new Span(a, b, up));
        while (!stack.isEmpty()) {
            var span = stack.pop();
            if (span.up.isEmpty()) {
                continue;
            }
            var c = 0;
            for (var x = 1; x < span.up.size(); x++) {
                budget.step();
                if (nearer(span.a, span.b, span.up.get(x), span.up.get(c))) {
                    c = x;
                }
            }
            var apex = span.up.get(c);
            made.add(new int[] { span.a, span.b, apex });
            stack.push(new Span(apex, span.b, span.up.subList(c + 1, span.up.size())));
            stack.push(new Span(span.a, apex, span.up.subList(0, c)));
        }
    }

    private boolean nearer(int a, int b, int x, int y) {
        if (x == y) {
            return false;
        }
        int p = name.get(a), q = name.get(b), r = name.get(x), s = name.get(y);
        return places.area(p, q, r, axis).multiply(places.place(s).w())
                     .compareTo(places.area(p, q, s, axis).multiply(places.place(r).w())) < 0;
    }

    /** The corner where the line of p is crossed by the line of q. */
    private int crossing(int[] p, int[] q) {
        budget.step();
        var d = places.area(p[0], p[1], q[0], axis);
        var e = places.area(p[0], p[1], q[1], axis);
        Place a = places.place(q[0]), b = places.place(q[1]);
        return places.corner(Place.reduced(minus(b.x(), d, a.x(), e), minus(b.y(), d, a.y(), e),
                                           minus(b.z(), d, a.z(), e), minus(b.w(), d, a.w(), e)));
    }

    private static BigInteger minus(BigInteger x, BigInteger d, BigInteger y, BigInteger e) {
        return x.multiply(d).subtract(y.multiply(e));
    }
}
