// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The space a mesh divides, worked out from its triangles alone. Every triangle has two sides. Round each edge the sides
 * that face one another bound one region, so joining them over all edges gives the regions: one outer, the rest
 * enclosed. What is enclosed is solid, however the triangles that enclose it are shared out among solids; a triangle with
 * the same region on both sides bounds nothing and is a sheet.
 * <p>
 * The mesh is taken in order of certainty. Corners at one place are one. A set of triangles that is closed by itself and
 * turned one way is a body by itself, before anything is joined to it or moved. What is still open is matched within the
 * rounding of its own coordinates (corners to corners, and corners to the sides they lie on) and rims of three straight
 * sides are filled; then, for what is still open, once more within the rounding of a mesh turned after its corners were
 * rounded, kept only where that closes something. What is left becomes bodies of the triangles joined by sides, and
 * those that lie in others are told to be hollows or not.
 * <p>
 * Each triangle is a ring of corners: its three, and those cut into its sides. A corner enters a ring as a cut once.
 */
final class Cells {

    /** How far off a side, in tolerances, a corner may lie and cut it. */
    private static final double CUT   = 1.25;
    /**
     * How many last places of its corners a triangle flat beside its length may still stand clear of a line. One whose
     * corners are of like size is never flat beside its length and this far clear: that takes corners that differ in
     * size some million times.
     */
    private static final double FLAT  = 8;
    /**
     * The tolerance of a corner of an open side is no more than this share of the size of the surface about it, however
     * coarsely the side it is on is known. At a quarter, a thin closed slab with a far corner is still shut where it is
     * up to 0.4 of its rim's spacing thick; at an eighth one 0.3 of it thick is not.
     */
    private static final double SHARE = .25;
    /**
     * Or this many last places of the corner's own coordinates, where that is more. Last places are powers of two, so
     * this is six of them.
     */
    private static final double LOCAL = 64;
    private static final int    DEPTH = 40;

    final Budget                           budget;
    /** Whether some region was taken as thin because finding out took too much, not because it was found to be. */
    boolean                                gaveUp;
    /** Whether what is whole once corners are matched is taken out before any side is cut. */
    private final boolean                  wholeFirst;
    final Corners                          corners;
    /** The mesh's vertices and triangles as given. */
    private final double[][]               raw;
    private final int[][]                  given;
    /** Corners that are distinct places of the given mesh: those the matching moves. */
    private final int                      originals;
    private int                            count;
    /** By triangle: its corners, its ring, how often it was given, the given triangle (-1 for one that fills a rim). */
    int[][]                                tri;
    int[][]                                ring;
    int[]                                  mult;
    int[]                                  src;
    private double[][]                     plane = new double[0][];
    /** A triangle whose corners are in line: it has no front, and says only where its longest side is cut. */
    private final BitSet                   flat  = new BitSet();
    private final int[]                    rep;
    private double[][]                     tolerance;
    private final Map<Long, Set<Integer>>  cuts  = new HashMap<>();
    /** Corners ever noted as cutting a side, which is no fewer than are held. */
    private long                           cutsKept;
    final List<Body>                       bodies = new ArrayList<>();
    /** By body: whether it is a hollow, and the bodies whose solid it is a hollow in. Told by {@link Nesting}. */
    boolean[]                              hollow;
    int[][]                                holders;
    /** Scratch by triangle, for the sets being joined. */
    private int[]                          patch = new int[0];
    private byte[]                         lie   = new byte[0];
    private int[]                          local = new int[0];

    /**
     * @param wholeFirst take out what is whole once corners are matched, before any side is cut. Sides cut at once weld
     *                   to one another the solids that only touch, so that none of them is whole and each is cut
     *                   wherever two of them meet; a mesh with corners welded as given has its whole solids taken out
     *                   before matching and never pays that. Where the welding is by the matching only, as in a building
     *                   whose triangles have corners of their own a float step apart, it is more than a budget holds.
     */
    Cells(double[][] vertices, int[][] faces, Budget budget, boolean wholeFirst) {
        this.budget = budget;
        this.wholeFirst = wholeFirst;
        raw = vertices;
        given = faces;
        var placed = new HashMap<Position, Integer>(vertices.length * 2);
        var positions = new ArrayList<double[]>();
        var of = new int[vertices.length];
        Arrays.fill(of, -1);
        var seen = new HashMap<Triple, Integer>(faces.length * 2);
        tri = new int[faces.length + 8][];
        mult = new int[faces.length + 8];
        src = new int[faces.length + 8];
        for (var i = 0; i < faces.length; i++) {
            var c = new int[3];
            for (var k = 0; k < 3; k++) {
                var v = faces[i][k];
                if (of[v] < 0) {
                    var p = vertices[v];
                    var next = positions.size();
                    var found = placed.putIfAbsent(new Position(p[0] + 0.0, p[1] + 0.0, p[2] + 0.0), next);
                    if (found == null) {
                        positions.add(p);
                        found = next;
                    }
                    of[v] = found;
                }
                c[k] = of[v];
            }
            if (c[0] == c[1] || c[1] == c[2] || c[0] == c[2]) {
                continue;
            }
            var found = seen.putIfAbsent(Triple.of(c[0], c[1], c[2]), count);
            if (found != null) {
                mult[found]++;
                continue;
            }
            tri[count] = c;
            mult[count] = 1;
            src[count++] = i;
        }
        corners = new Corners(positions.toArray(double[][]::new));
        originals = positions.size();
        rep = new int[originals];
        for (var i = 0; i < originals; i++) {
            rep[i] = i;
        }
        tolerance = new double[originals][];
        ring = new int[tri.length][];
        solve();
        new Nesting(this).solve();
    }

    private record Position(double x, double y, double z) {
    }

    private record Triple(int a, int b, int c) {
        static Triple of(int a, int b, int c) {
            var low = Math.min(a, Math.min(b, c));
            var high = Math.max(a, Math.max(b, c));
            return new Triple(low, a + b + c - low - high, high);
        }
    }

    private void solve() {
        var rest = new IntList();
        for (var i = 0; i < count; i++) {
            if (isFlat(tri[i])) {
                flat.set(i);
                var c = tri[i];
                var k = longest(c);
                keepCut(Sides.key(c[k], c[(k + 1) % 3]), c[(k + 2) % 3]);
            } else {
                rest.add(i);
            }
        }
        var set = whole(rings(rest.toArray()));
        if (set.length > 0) {
            set = filled(close(set, false));
        }
        if (set.length > 0) {
            set = turned(set);
        }
        if (set.length > 0) {
            set = whole(cap(set));
        }
        for (var group : joined(set)) {
            add(new Body(this, group, false));
        }
    }

    /** Note that a corner cuts a side; whether that is news. */
    private boolean keepCut(long side, int corner) {
        var news = cuts.computeIfAbsent(side, x -> new LinkedHashSet<>(2)).add(corner);
        if (news) {
            budget.list(Budget.Listed.CUTS, ++cutsKept);
        }
        return news;
    }

    private int longest(int[] c) {
        double a = Tris.distance2(corners.at(c[0]), corners.at(c[1]));
        double b = Tris.distance2(corners.at(c[1]), corners.at(c[2]));
        var d = Tris.distance2(corners.at(c[2]), corners.at(c[0]));
        return a >= b && a >= d ? 0 : b >= d ? 1 : 2;
    }

    private boolean isFlat(int[] c) {
        var k = longest(c);
        var front = Tris.front(corners.at(c[0]), corners.at(c[1]), corners.at(c[2]));
        if (Tris.length(front) > 1e-13 * Tris.distance2(corners.at(c[k]), corners.at(c[(k + 1) % 3]))) {
            return false;
        }
        // flat beside its length; but a triangle with a corner very far off can be that and still stand well clear of a
        // line beside the corners it has close together, which are known far more closely than it is long
        double[] p = corners.at(c[(k + 2) % 3]), a = corners.at(c[k]), b = corners.at(c[(k + 1) % 3]);
        var side = Tris.minus(b, a);
        var s = Math.max(0, Math.min(1, Tris.dot(Tris.minus(p, a), side) / Tris.dot(side, side)));
        var height = Tris.length(Tris.front(p, a, b)) / Tris.length(side);
        var known = 0.0;
        for (var x = 0; x < 3; x++) {
            known += ulp(p[x]) + (1 - s) * ulp(a[x]) + s * ulp(b[x]);
        }
        return !(height > FLAT * known);
    }

    /** The last place of a coordinate as the mesh has it. */
    static double ulp(double x) {
        return Math.ulp((float) x);
    }

    static int find(int[] up, int a) {
        while (up[a] != a) {
            a = up[a] = up[up[a]];
        }
        return a;
    }

    // ---- rings

    /**
     * The corners from a to b along a side, after a and with b, by where it is cut. The side is always walked from its
     * lower corner, so that the triangles that have it cut it alike whichever way they go round.
     */
    private void side(int a, int b, List<Integer> out) {
        var along = new ArrayList<Integer>();
        along.add(Math.min(a, b));
        chain(Math.min(a, b), Math.max(a, b), along, new HashSet<>(), 0);
        if (a < b) {
            out.addAll(along.subList(1, along.size()));
        } else {
            for (var k = along.size() - 2; k >= 0; k--) {
                out.add(along.get(k));
            }
        }
    }

    /**
     * The corners from a to b along a side, after a and with b. A corner enters the side once: corners a few last places
     * apart can otherwise name one another's sides in turn, and the walk then grows without end.
     */
    private void chain(int a, int b, List<Integer> out, Set<Integer> claimed, int deep) {
        budget.step();
        var on = cuts.get(Sides.key(a, b));
        if (on == null || deep > DEPTH) {
            out.add(b);
            return;
        }
        var p = corners.at(a);
        var q = corners.at(b);
        var side = Tris.minus(q, p);
        var length = Tris.distance2(p, q);
        var along = new TreeMap<Double, Integer>();
        budget.steps(on.size());
        for (var c : on) {
            // a cut is nearer to both ends than they are to each other
            if (c != a && c != b && !claimed.contains(c) && Tris.distance2(p, corners.at(c)) < length
                && Tris.distance2(corners.at(c), q) < length) {
                along.putIfAbsent(Tris.dot(Tris.minus(corners.at(c), p), side), c);
            }
        }
        claimed.addAll(along.values());
        var last = a;
        for (var c : along.values()) {
            chain(last, c, out, claimed, deep + 1);
            last = c;
        }
        chain(last, b, out, claimed, deep + 1);
    }

    private int[] ringOf(int[] c) {
        int a = rep[c[0]], b = rep[c[1]], d = rep[c[2]];
        if (a == b || b == d || a == d) {
            return new int[0];
        }
        if (cuts.isEmpty() || !cuts.containsKey(Sides.key(a, b)) && !cuts.containsKey(Sides.key(b, d))
                              && !cuts.containsKey(Sides.key(d, a))) {
            return new int[] { a, b, d };
        }
        var r = new ArrayList<Integer>();
        side(a, b, r);
        side(b, d, r);
        side(d, a, r);
        withoutSpikes(r);
        return r.stream().mapToInt(Integer::intValue).toArray();
    }

    /** Take out every going to a corner and back. */
    private void withoutSpikes(List<Integer> r) {
        for (var found = true; found && !r.isEmpty(); ) {
            found = false;
            for (var k = 0; k < r.size() && r.size() > 2; k++) {
                budget.step();
                if (r.get(k).intValue() == r.get((k + 2) % r.size()).intValue()) {
                    var u = (k + 1) % r.size();
                    var v = (k + 2) % r.size();
                    r.remove(Math.max(u, v));
                    r.remove(Math.min(u, v));
                    found = true;
                    break;
                }
            }
            if (r.size() <= 2) {
                r.clear();
            }
        }
    }

    /** Give each triangle of the set its ring, and answer those that still have one. */
    private int[] rings(int[] set) {
        var kept = new IntList();
        var beyond = 0L; // corners the rings have past three: each is a triangle more once filled
        for (var i : set) {
            ring[i] = ringOf(tri[i]);
            beyond += Math.max(0, ring[i].length - 3);
            budget.list(Budget.Listed.CORNERS, beyond);
            if (ring[i].length >= 3) {
                kept.add(i);
            }
        }
        return kept.toArray();
    }

    /** Triangles that have come to the same three corners are one, given that many times. */
    private int[] merged(int[] set) {
        var seen = new HashMap<Triple, Integer>();
        var kept = new IntList();
        for (var i : set) {
            if (ring[i].length == 3) {
                var found = seen.putIfAbsent(Triple.of(ring[i][0], ring[i][1], ring[i][2]), i);
                if (found != null) {
                    mult[found] += mult[i];
                    continue;
                }
            }
            kept.add(i);
        }
        return kept.toArray();
    }

    // ---- sets of triangles

    /** How each triangle of a set lies in its patch: the sets joined over sides that just two triangles have. */
    record Patches(List<int[]> groups, int[] patch, byte[] lie) {
    }

    private void room() {
        if (patch.length < count) {
            patch = Arrays.copyOf(patch, tri.length);
            lie = Arrays.copyOf(lie, tri.length);
            local = Arrays.copyOf(local, tri.length);
        }
    }

    /** The patches of a set; {@code lie} is how each triangle is turned in its patch, against the patch's first. */
    Patches patches(int[] set, Sides sides) {
        room();
        for (var i : set) {
            patch[i] = -1;
        }
        var groups = new ArrayList<int[]>();
        var queue = new int[set.length];
        for (var f : set) {
            if (patch[f] >= 0) {
                continue;
            }
            int head = 0, tail = 0;
            queue[tail++] = f;
            patch[f] = groups.size();
            lie[f] = 1;
            while (head < tail) {
                var i = queue[head++];
                var r = ring[i];
                budget.steps(r.length);
                for (var k = 0; k < r.length; k++) {
                    var e = sides.find(Sides.key(r[k], r[(k + 1) % r.length]));
                    if (sides.many(e) != 2) {
                        continue;
                    }
                    var x = sides.from(e);
                    var other = sides.ring(x) == i ? x + 1 : x;
                    var j = sides.ring(other);
                    if (patch[j] >= 0) {
                        continue;
                    }
                    patch[j] = groups.size();
                    lie[j] = (byte) (sides.way(x) != sides.way(x + 1) ? lie[i] : -lie[i]);
                    queue[tail++] = j;
                }
            }
            groups.add(Arrays.copyOf(queue, tail));
        }
        return new Patches(groups, patch, lie);
    }

    /** Scratch for a body's own numbering of its triangles. */
    int[] localIndex() {
        room();
        return local;
    }

    /** The set as the groups joined by any side. */
    private List<int[]> joined(int[] set) {
        var sides = new Sides(set, ring);
        room();
        var up = local;
        for (var i : set) {
            up[i] = i;
        }
        for (var e = 0; e < sides.count(); e++) {
            for (var x = sides.from(e) + 1; x < sides.to(e); x++) {
                int a = find(up, sides.ring(x - 1)), b = find(up, sides.ring(x));
                if (a != b) {
                    up[Math.max(a, b)] = Math.min(a, b);
                }
            }
        }
        var groups = new TreeMap<Integer, IntList>();
        for (var i : set) {
            groups.computeIfAbsent(find(up, i), k -> new IntList()).add(i);
        }
        var out = new ArrayList<int[]>();
        groups.values().forEach(g -> out.add(g.toArray()));
        return out;
    }

    /**
     * Take out every set of triangles, joined over sides that just two have, that is closed and turned one way: at each
     * of its sides as many go one way along it as the other. Such a surface has two sides and no more, so nothing need
     * be asked of angles, however it touches itself. Answer what is left.
     */
    private int[] whole(int[] set) {
        while (set.length > 0) {
            var sides = new Sides(set, ring);
            var patches = patches(set, sides);
            var shut = new boolean[patches.groups.size()];
            Arrays.fill(shut, true);
            // by patch, what goes one way along the side in hand less what goes the other; nothing between sides. An
            // array, so that a side costs what is on it and no more, whatever another side held
            var sum = new int[shut.length];
            for (var e = 0; e < sides.count(); e++) {
                budget.steps(sides.many(e));
                for (var x = sides.from(e); x < sides.to(e); x++) {
                    var i = sides.ring(x);
                    sum[patches.patch[i]] += sides.way(x) * patches.lie[i];
                }
                for (var x = sides.from(e); x < sides.to(e); x++) {
                    var p = patches.patch[sides.ring(x)];
                    if (sum[p] != 0) {
                        shut[p] = false;
                        sum[p] = 0;
                    }
                }
            }
            var taken = new IntList();
            var left = new IntList();
            for (var i : set) {
                (shut[patches.patch[i]] ? taken : left).add(i);
            }
            if (taken.size() == 0) {
                return set;
            }
            for (var p = 0; p < shut.length; p++) {
                if (shut[p]) {
                    add(new Body(this, patches.groups.get(p), true));
                }
            }
            set = withCopies(taken.toArray(), left.toArray());
        }
        return set;
    }

    /**
     * A closed set takes one of each of its triangles. What was given more often stays if it goes on into something that
     * is left.
     */
    private int[] withCopies(int[] taken, int[] left) {
        var more = Arrays.stream(taken).filter(i -> mult[i] > 1).toArray();
        if (more.length == 0 || left.length == 0) {
            return left;
        }
        var sides = new HashSet<Long>();
        addSides(left, sides);
        var copies = new IntList();
        for (var group : joined(more)) {
            if (!sharesASide(group, sides)) {
                continue;
            }
            for (var i : group) {
                var copy = append(tri[i], ring[i], mult[i] - 1, src[i]);
                mult[i] = 1;
                copies.add(copy);
            }
        }
        var out = Arrays.copyOf(left, left.length + copies.size());
        for (var i = 0; i < copies.size(); i++) {
            out[left.length + i] = copies.get(i);
        }
        return out;
    }

    private void addSides(int[] set, Set<Long> sides) {
        for (var i : set) {
            var r = ring[i];
            for (var k = 0; k < r.length; k++) {
                sides.add(Sides.key(r[k], r[(k + 1) % r.length]));
            }
        }
    }

    private boolean sharesASide(int[] set, Set<Long> sides) {
        for (var i : set) {
            var r = ring[i];
            for (var k = 0; k < r.length; k++) {
                if (sides.contains(Sides.key(r[k], r[(k + 1) % r.length]))) {
                    return true;
                }
            }
        }
        return false;
    }

    private int append(int[] corners, int[] around, int times, int from) {
        if (count == tri.length) {
            var more = count + count / 4 + 8;
            tri = Arrays.copyOf(tri, more);
            ring = Arrays.copyOf(ring, more);
            mult = Arrays.copyOf(mult, more);
            src = Arrays.copyOf(src, more);
        }
        tri[count] = corners;
        ring[count] = around;
        mult[count] = times;
        src[count] = from;
        return count++;
    }

    /** A piece of the given triangle {@code from}, facing as {@code front}. */
    int piece(int[] around, int times, int from, double[] front) {
        var i = append(around, around, times, from);
        if (plane.length < tri.length) {
            plane = Arrays.copyOf(plane, tri.length);
        }
        plane[i] = front;
        return i;
    }

    private void add(Body body) {
        if (body.hollow() && Arrays.stream(body.from).anyMatch(i -> src[i] < 0)) {
            // what filled a rim filled nothing
            for (var group : joined(Arrays.stream(body.from).filter(i -> src[i] >= 0).toArray())) {
                bodies.add(new Body(this, group, false));
            }
            return;
        }
        bodies.add(body);
    }

    // ---- cutting where triangles meet

    /** A set with what was cut in place of what it was cut from, and the places it was cut at. */
    record Cut(int[] set, ExactPlaces places) {
    }

    /** Cut the triangles of a set where they meet one another. */
    Cut cut(int[] from) {
        var filled = new ArrayList<int[]>();
        var owner = new IntList();
        for (var i : from) {
            for (var q : fill(i)) {
                filled.add(q);
                owner.add(i);
            }
        }
        var triangles = filled.toArray(int[][]::new);
        var meet = new Meet(corners, triangles, budget);
        var pieces = meet.cut();
        var replaced = meet.replaced();
        // by triangle of the set: what stands in its place
        var had = new HashMap<Integer, IntList>();
        for (var piece : pieces) {
            var lead = 0;
            var times = 0;
            for (var x : piece.from()) {
                var i = owner.get(Math.abs(x) - 1);
                times += mult[i];
                if (lead == 0 || src[owner.get(Math.abs(lead) - 1)] < 0 && src[i] >= 0) {
                    lead = x;
                }
            }
            var around = piece.corners().clone();
            if (lead < 0) {
                var swap = around[1];
                around[1] = around[2];
                around[2] = swap;
            }
            var k = Math.abs(lead) - 1;
            var made = piece(around, times, src[owner.get(k)], frontOf(triangles[k]));
            for (var x : piece.from()) {
                addOnce(had.computeIfAbsent(owner.get(Math.abs(x) - 1), y -> new IntList()), made);
            }
        }
        // what was filled out of a ring that was cut, and met nothing, stays as it was filled
        var touched = new BitSet();
        replaced.stream().forEach(k -> touched.set(owner.get(k)));
        for (var k = 0; k < triangles.length; k++) {
            var i = owner.get(k);
            if (!replaced.get(k) && (touched.get(i) || ring[i].length > 3)) {
                had.computeIfAbsent(i, y -> new IntList()).add(piece(triangles[k], mult[i], src[i], null));
            }
        }
        var out = new LinkedHashSet<Integer>();
        for (var i : from) {
            var stands = had.get(i);
            if (stands == null) {
                out.add(i);
            } else {
                for (var k = 0; k < stands.size(); k++) {
                    out.add(stands.get(k));
                }
            }
        }
        return new Cut(out.stream().mapToInt(Integer::intValue).toArray(), meet.places());
    }

    /** Each piece is made after those before it, so one that is noted twice is the last one noted. */
    private static void addOnce(IntList list, int made) {
        if (list.size() == 0 || list.get(list.size() - 1) != made) {
            list.add(made);
        }
    }

    private double[] frontOf(int[] c) {
        return Tris.unit(Tris.front(corners.at(c[0]), corners.at(c[1]), corners.at(c[2])));
    }

    // ---- closing what is open

    /** Match what is open, and take out what that closes. */
    private int[] close(int[] set, boolean turned) {
        if (wholeFirst) {
            set = matched(set, turned, false);
        }
        return set.length == 0 ? set : matched(set, turned, true);
    }

    /** Match the corners of a set, cut its sides if {@code cutting}, and take out what is then whole. */
    private int[] matched(int[] set, boolean turned, boolean cutting) {
        match(set, turned, cutting);
        return whole(merged(renamed(set)));
    }

    /** Give each triangle of a set the corners as they are now, and its ring. */
    private int[] renamed(int[] set) {
        for (var i : set) {
            tri[i] = new int[] { rep[tri[i][0]], rep[tri[i][1]], rep[tri[i][2]] };
        }
        return rings(set);
    }

    private boolean open(int[] set) {
        var sides = new Sides(set, ring);
        for (var e = 0; e < sides.count(); e++) {
            if (sides.many(e) == 1) {
                return true;
            }
        }
        return false;
    }

    /** Take out what is closed once rims are filled; answer the rest as it was. */
    private int[] filled(int[] set) {
        var left = new IntList();
        for (var group : joined(whole(cap(set)))) {
            if (open(group)) {
                for (var i : group) {
                    if (src[i] >= 0) {
                        left.add(i);
                    } else {
                        ring[i] = null;
                    }
                }
            } else {
                add(new Body(this, group, false));
            }
        }
        return left.toArray();
    }

    /**
     * What is still open may have been turned after its corners were rounded, so that each axis has the rounding of the
     * greatest. That is allowed for only where it closes something that encloses depth; the rest stays as it was.
     */
    private int[] turned(int[] set) {
        var tri0 = tri.clone();
        var ring0 = ring.clone();
        var mult0 = mult.clone();
        var rep0 = rep.clone();
        var tolerance0 = tolerance;
        var cuts0 = new HashMap<Long, Set<Integer>>();
        cuts.forEach((k, v) -> cuts0.put(k, new LinkedHashSet<>(v)));
        int count0 = count, bodies0 = bodies.size();
        filled(close(set, true));
        var used = new BitSet();
        var on = new BitSet();
        var cut = new BitSet(); // what those that stay were cut into
        for (var each = bodies.listIterator(bodies0); each.hasNext(); ) {
            var body = each.next();
            // no input tried reads differently without this: it is what is promised above, and what it drops goes on
            if (open(body.from) || body.hollow()) {
                each.remove();
                continue;
            }
            for (var i : body.from) {
                used.set(i);
                for (var c : ring[i]) {
                    on.set(c);
                }
            }
            for (var i : body.set) {
                cut.set(i);
            }
        }
        // a triangle that came to nothing, or to the same as another, is had by what was closed if all its corners are
        var had = new HashSet<Triple>();
        used.stream().forEach(i -> {
            if (ring[i].length == 3) {
                had.add(Triple.of(ring[i][0], ring[i][1], ring[i][2]));
            }
        });
        var left = Arrays.stream(set).filter(i -> {
            if (used.get(i)) {
                return false;
            }
            var t = tri[i];
            if (!on.get(t[0]) || !on.get(t[1]) || !on.get(t[2])) {
                return true;
            }
            return ring[i].length >= 3 && !had.contains(Triple.of(t[0], t[1], t[2]));
        }).toArray();
        System.arraycopy(rep0, 0, rep, 0, originals);
        tolerance = tolerance0;
        cuts.clear();
        cuts.putAll(cuts0);
        for (var i = 0; i < count; i++) {
            if (!used.get(i) && !cut.get(i)) {
                if (i < count0) {
                    tri[i] = tri0[i];
                    ring[i] = ring0[i];
                    mult[i] = mult0[i];
                } else {
                    ring[i] = null;
                }
            }
        }
        return left;
    }

    // ---- open sides: corners and sides there are matched within the rounding of their own coordinates

    private void match(int[] set, boolean turned, boolean cutting) {
        tolerance = new double[originals][];
        var rim = new BitSet();
        var here = new BitSet();
        for (var i : set) {
            for (var c : ring[i]) {
                here.set(c);
            }
        }
        rimTolerances(set, turned, rim);
        if (rim.isEmpty()) {
            return;
        }
        var most = new double[3];
        for (var c = here.nextSetBit(0); c >= 0; c = here.nextSetBit(c + 1)) {
            var p = corners.at(c);
            if (tolerance[c] == null) {
                tolerance[c] = new double[] { 2 * ulp(p[0]), 2 * ulp(p[1]), 2 * ulp(p[2]) };
            }
            for (var k = 0; k < 3; k++) {
                most[k] = Math.max(most[k], tolerance[c][k]);
            }
        }
        var order = here.stream()
                        .boxed()
                        .sorted(Comparator.comparingDouble((Integer c) -> corners.at(c)[0])
                                          .thenComparingInt(Integer::intValue))
                        .mapToInt(Integer::intValue)
                        .toArray();
        // Each corner is put in the index with its own tolerance about it, and searched for with its own: a corner far
        // off, whose tolerance is wide, does not widen the search about the others
        var low = new double[order.length][3];
        var high = new double[order.length][3];
        var rank = new int[originals];
        for (var i = 0; i < order.length; i++) {
            var p = corners.at(order[i]);
            var t = tolerance[order[i]];
            for (var k = 0; k < 3; k++) {
                low[i][k] = p[k] - 2 * t[k];
                high[i][k] = p[k] + 2 * t[k];
            }
            rank[order[i]] = i;
        }
        var index = new Boxes(low, high);
        cluster(set, order, rim, most);
        renameCuts();
        if (cutting) {
            cutSides(set, order, rim, index, rank);
        }
    }

    /** Carry what is known to be cut over to the corners as they are now. */
    private void renameCuts() {
        for (var c = 0; c < originals; c++) {
            rep[c] = rep[rep[c]];
        }
        var known = new HashMap<>(cuts);
        cuts.clear();
        known.forEach((key, on) -> {
            int a = rep[Sides.low(key)], b = rep[Sides.high(key)];
            if (a == b) {
                return;
            }
            for (var c : on) {
                var had = cuts.computeIfAbsent(Sides.key(a, b), x -> new LinkedHashSet<>(2));
                if (rep[c] != a && rep[c] != b) {
                    had.add(rep[c]);
                }
            }
        });
    }

    /**
     * Give each corner of a side that one triangle has its tolerance, by axis: the rounding of that side, but no more
     * than {@link #SHARE} of the size of the surface about the corner, or {@link #LOCAL} last places of its coordinates.
     * A side that runs to a corner far off is known by that corner's rounding, which is nothing to go by next to the near
     * one: corners an opening apart would be taken for one and the opening welded shut. The size about a corner is the
     * least, over its triangles, of the middle one of the three sides, so that a side shut up to nothing, as at a pole,
     * does not count.
     */
    private void rimTolerances(int[] set, boolean turned, BitSet rim) {
        var sides = new Sides(set, ring);
        var about = new double[originals]; // squared
        Arrays.fill(about, Double.MAX_VALUE); // a corner of no triangle here is not capped
        for (var i : set) {
            var l = new double[3];
            for (var x = 0; x < 3; x++) {
                l[x] = Tris.distance2(corners.at(tri[i][x]), corners.at(tri[i][(x + 1) % 3]));
            }
            var middle = Math.max(Math.min(l[0], l[1]), Math.min(Math.max(l[0], l[1]), l[2]));
            for (var c : tri[i]) {
                about[c] = Math.min(about[c], middle);
            }
        }
        for (var e = 0; e < sides.count(); e++) {
            if (sides.many(e) != 1) {
                continue;
            }
            int a = Sides.low(sides.keyOf(e)), b = Sides.high(sides.keyOf(e));
            var t = tri[sides.ring(sides.from(e))];
            var g = longest(t);
            var wide = ulp(Math.sqrt(Tris.distance2(corners.at(t[g]), corners.at(t[(g + 1) % 3]))));
            if (turned) {
                for (var c : new int[] { a, b }) {
                    for (var x : corners.at(c)) {
                        wide = Math.max(wide, ulp(x));
                    }
                }
            }
            for (var c : new int[] { a, b }) {
                rim.set(c);
                if (tolerance[c] == null) {
                    tolerance[c] = new double[3];
                }
                var p = corners.at(c);
                var here = Math.max(Math.abs(p[0]), Math.max(Math.abs(p[1]), Math.abs(p[2])));
                var most = Math.max(SHARE * Math.sqrt(about[c]), LOCAL * ulp(here));
                for (var k = 0; k < 3; k++) {
                    var side = Math.max(wide, Math.max(ulp(corners.at(a)[k]), ulp(corners.at(b)[k])));
                    tolerance[c][k] = Math.max(tolerance[c][k], 2 * Math.min(most, side));
                }
            }
        }
    }

    private record Near(double distance, int a, int b) {
    }

    /** Whether r is within {@code most} of p, by axis. */
    private static boolean within(double[] r, double[] p, double[] most) {
        for (var k = 0; k < 3; k++) {
            if (Math.abs(r[k] - p[k]) > most[k]) {
                return false;
            }
        }
        return true;
    }

    /** Whether the box from {@code low} to {@code high} meets or touches the one from {@code from} to {@code to}. */
    private static boolean overlap(double[] low, double[] high, double[] from, double[] to) {
        for (var k = 0; k < 3; k++) {
            if (low[k] > to[k] || high[k] < from[k]) {
                return false;
            }
        }
        return true;
    }

    /** Make one corner of corners that are alike, nearest first. */
    private void cluster(int[] set, int[] order, BitSet rim, double[] most) {
        // Two corners are alike only where one is on the rim, and on each axis within the wider of their tolerances. So a
        // rim corner is put in a tree with its tolerance about it, and searched for with what that exceeds the narrowest
        // tolerance of the rim by, which is nothing where all are alike; the others are points, and are searched for as
        // points. Every pair is then found from one of its two at the least
        var narrowest = new double[] { Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE };
        for (var c : order) {
            for (var k = 0; k < 3 && rim.get(c); k++) {
                narrowest[k] = Math.min(narrowest[k], tolerance[c][k]);
            }
        }
        var low = new double[order.length][];
        var high = new double[order.length][];
        var from = new double[order.length][];
        var to = new double[order.length][];
        for (var i = 0; i < order.length; i++) {
            var p = corners.at(order[i]);
            if (!rim.get(order[i])) {
                low[i] = high[i] = from[i] = to[i] = p;
                continue;
            }
            var t = tolerance[order[i]];
            low[i] = new double[3];
            high[i] = new double[3];
            from[i] = new double[3];
            to[i] = new double[3];
            for (var k = 0; k < 3; k++) {
                var wider = Math.nextUp(t[k] - narrowest[k]);
                low[i][k] = Math.nextDown(p[k] - t[k]);
                high[i][k] = Math.nextUp(p[k] + t[k]);
                from[i][k] = Math.nextDown(p[k] - wider);
                to[i][k] = Math.nextUp(p[k] + wider);
            }
        }
        var index = new Boxes(low, high);
        var near = new ArrayList<Near>();
        for (var i = 0; i < order.length; i++) {
            var p = corners.at(order[i]);
            var self = i;
            index.meeting(from[i], to[i], j -> {
                // charged for a corner within the widest tolerance of any, which is all that could be charged for
                if (within(corners.at(order[j]), p, most)) {
                    budget.step();
                }
                // one found from both is listed by the first of the two
                if (j == self || j < self && overlap(low[self], high[self], from[j], to[j])) {
                    return;
                }
                int a = order[Math.min(self, j)], b = order[Math.max(self, j)];
                if (alike(a, b, rim)) {
                    budget.list(Budget.Listed.PAIRS, near.size() + 1L);
                    near.add(new Near(Tris.distance2(corners.at(a), corners.at(b)), a, b));
                }
            });
        }
        if (near.isEmpty()) {
            return;
        }
        // no cluster takes in two corners that are not on an open side, or two of one triangle farther apart than that
        var mates = new HashMap<Integer, Set<Integer>>();
        for (var i : set) {
            for (var x : tri[i]) {
                for (var y : tri[i]) {
                    if (x != y) {
                        mates.computeIfAbsent(x, z -> new HashSet<>()).add(y);
                    }
                }
            }
        }
        near.sort(Comparator.comparingDouble(Near::distance).thenComparingInt(Near::a).thenComparingInt(Near::b));
        var held = new HashMap<Integer, List<Integer>>();
        for (var pair : near) {
            int a = rep[pair.a], b = rep[pair.b];
            if (a == b) {
                continue;
            }
            var first = held.getOrDefault(a, List.of(a));
            var second = held.getOrDefault(b, List.of(b));
            budget.steps((long) first.size() * second.size());
            var fine = first.stream().filter(c -> !rim.get(c)).count()
                       + second.stream().filter(c -> !rim.get(c)).count() <= 1;
            for (var x : first) {
                for (var y : second) {
                    fine = fine && (alike(x, y, rim) || !mates.getOrDefault(x, Set.of()).contains(y));
                }
            }
            if (!fine) {
                continue;
            }
            var all = new ArrayList<>(first);
            all.addAll(second);
            var head = all.stream().filter(c -> !rim.get(c)).findFirst().orElseGet(() -> all.stream()
                                                                                          .min(Integer::compare)
                                                                                          .orElseThrow());
            held.remove(a);
            held.remove(b);
            held.put(head, all);
            for (var c : all) {
                rep[c] = head;
            }
        }
    }

    /**
     * Cut the sides that corners lie on. A corner on the rim may cut any side; any corner may cut a side that one
     * triangle has.
     */
    private void cutSides(int[] set, int[] order, BitSet rim, Boxes index, int[] rank) {
        var ofRim = new BitSet();
        rim.stream().forEach(c -> ofRim.set(rep[c]));
        var sides = new Sides(rings(set), ring);
        var open = new HashSet<Long>();
        var all = new TreeSet<Long>();
        for (var e = 0; e < sides.count(); e++) {
            all.add(sides.keyOf(e));
            if (sides.many(e) == 1) {
                open.add(sides.keyOf(e));
            }
        }
        for (var key : all) {
            cutSide(key, open.contains(key), order, ofRim, index, rank);
        }
        cutBetweenCuts(all);
    }

    private void cutSide(long key, boolean free, int[] order, BitSet ofRim, Boxes index, int[] rank) {
        int a = Sides.low(key), b = Sides.high(key);
        double[] p = corners.at(a), q = corners.at(b);
        var side = Tris.minus(q, p);
        var length = Tris.dot(side, side);
        var from = new double[3];
        var to = new double[3];
        for (var k = 0; k < 3; k++) {
            var ends = 4 * Math.max(ulp(p[k]), ulp(q[k]));
            from[k] = Math.min(p[k], q[k]) - ends;
            to[k] = Math.max(p[k], q[k]) + ends;
        }
        var found = new IntList();
        budget.step();
        index.meeting(from, to, j -> {
            // every corner given is charged: one is given only where two of its tolerances and four last places of the
            // side's ends bring it to the side's box, so there is no corner far off among them
            budget.step();
            var c = order[j];
            if (rep[c] == c && c != a && c != b && (ofRim.get(c) || free)) {
                found.add(j);
            }
        });
        found.sort();
        for (var i = 0; i < found.size(); i++) {
            var c = order[found.get(i)];
            var r = corners.at(c);
            var z = Tris.dot(Tris.minus(r, p), side) / length;
            if (z <= 0 || z >= 1) {
                continue;
            }
            var on = true;
            for (var k = 0; k < 3 && on; k++) {
                on = Math.abs(r[k] - p[k] - z * (q[k] - p[k]))
                     <= CUT * Math.max(tolerance[c][k], 2 * ((1 - z) * ulp(p[k]) + z * ulp(q[k])));
            }
            if (on) {
                keepCut(key, c);
            }
        }
    }

    /** A side between two corners of a cut side is cut where that is. */
    private void cutBetweenCuts(TreeSet<Long> all) {
        var beside = new HashMap<Integer, IntList>(); // by corner: those it has a side with
        for (var key : all) {
            beside.computeIfAbsent(Sides.low(key), x -> new IntList()).add(Sides.high(key));
            beside.computeIfAbsent(Sides.high(key), x -> new IntList()).add(Sides.low(key));
        }
        for (var again = true; again; ) {
            again = false;
            for (var key : new ArrayList<>(cuts.keySet())) {
                var along = new ArrayList<Integer>(List.of(Sides.low(key)));
                chain(Sides.low(key), Sides.high(key), along, new HashSet<>(), 0);
                var place = new HashMap<Integer, Integer>();
                for (var x = 0; x < along.size(); x++) {
                    place.put(along.get(x), x);
                }
                for (var x = 0; x < along.size(); x++) {
                    var near = beside.get(along.get(x));
                    if (near == null) {
                        continue;
                    }
                    budget.steps(near.size());
                    for (var z = 0; z < near.size(); z++) {
                        var y = place.get(near.get(z));
                        if (y == null || y < x + 2) {
                            continue;
                        }
                        var k = Sides.key(along.get(x), along.get(y));
                        if (k == key) {
                            continue;
                        }
                        cuts.computeIfAbsent(k, w -> new LinkedHashSet<>(2));
                        budget.steps(y - x);
                        for (var c : along.subList(x + 1, y)) {
                            if (!c.equals(along.get(x)) && !c.equals(along.get(y)) && keepCut(k, c)) {
                                again = true;
                            }
                        }
                    }
                }
            }
        }
    }

    private boolean alike(int a, int b, BitSet rim) {
        boolean x = rim.get(a), y = rim.get(b);
        if (!x && !y) {
            return false;
        }
        for (var k = 0; k < 3; k++) {
            var within = x && y ? Math.max(tolerance[a][k], tolerance[b][k]) : x ? tolerance[a][k] : tolerance[b][k];
            if (Math.abs(corners.at(a)[k] - corners.at(b)[k]) > within) {
                return false;
            }
        }
        return true;
    }

    /** A rim of three straight sides is closed by the triangle that fills it. */
    private int[] cap(int[] set) {
        var sides = new Sides(set, ring);
        var next = new TreeMap<Integer, Set<Integer>>();
        for (var e = 0; e < sides.count(); e++) {
            if (givenOddly(sides, e)) {
                int a = Sides.low(sides.keyOf(e)), b = Sides.high(sides.keyOf(e));
                next.computeIfAbsent(a, x -> new TreeSet<>()).add(b);
                next.computeIfAbsent(b, x -> new TreeSet<>()).add(a);
            }
        }
        var seen = new HashSet<Integer>();
        var triangles = new ArrayList<int[]>();
        var loops = new ArrayList<int[]>();
        Set<Triple> has = null;
        for (var start : next.keySet()) {
            if (seen.contains(start) || next.get(start).size() != 2) {
                continue;
            }
            var loop = loopFrom(start, next, seen);
            if (loop == null) {
                continue;
            }
            var keen = new ArrayList<Integer>();
            var k = loop.size();
            for (var i = 0; i < k; i++) {
                var w = tolerance[loop.get(i)] != null ? tolerance[loop.get(i)] : new double[3];
                if (!straight(corners.at(loop.get((i + k - 1) % k)), corners.at(loop.get(i)),
                              corners.at(loop.get((i + 1) % k)), w)) {
                    keen.add(loop.get(i));
                }
            }
            if (keen.size() != 3) {
                continue;
            }
            if (has == null) {
                has = new HashSet<>();
                for (var i : set) {
                    has.add(Triple.of(rep[tri[i][0]], rep[tri[i][1]], rep[tri[i][2]]));
                }
            }
            if (has.contains(Triple.of(keen.get(0), keen.get(1), keen.get(2)))) {
                continue;
            }
            triangles.add(new int[] { keen.get(0), keen.get(1), keen.get(2) });
            loops.add(loop.stream().mapToInt(Integer::intValue).toArray());
        }
        if (triangles.isEmpty()) {
            return set;
        }
        var out = Arrays.copyOf(set, set.length + triangles.size());
        for (var i = 0; i < triangles.size(); i++) {
            out[set.length + i] = append(triangles.get(i), loops.get(i), 1, -1);
        }
        return out;
    }

    /** The corners of the loop through start, or null where the way branches or ends. */
    private List<Integer> loopFrom(int start, Map<Integer, Set<Integer>> next, Set<Integer> seen) {
        var loop = new ArrayList<Integer>();
        int previous = -1, current = start;
        while (true) {
            budget.step();
            loop.add(current);
            seen.add(current);
            var two = next.get(current);
            if (two.size() != 2) {
                return null;
            }
            var each = two.iterator();
            int x = each.next();
            if (x == previous) {
                x = each.next();
            }
            if (x == start && loop.size() > 2) {
                return loop;
            }
            if (loop.size() > 2 && seen.contains(x)) {
                return null;
            }
            previous = current;
            current = x;
        }
    }

    /** Closed surfaces have every side an even number of times, however they touch. */
    private boolean givenOddly(Sides sides, int e) {
        var total = 0;
        for (var x = sides.from(e); x < sides.to(e); x++) {
            total += mult[sides.ring(x)];
        }
        return (total & 1) != 0;
    }

    private static boolean straight(double[] a, double[] p, double[] b, double[] within) {
        var length = Tris.distance2(a, b);
        if (length == 0) {
            return false;
        }
        var s = Tris.dot(Tris.minus(p, a), Tris.minus(b, a)) / length;
        if (s <= 0 || s >= 1) {
            return false;
        }
        for (var k = 0; k < 3; k++) {
            if (Math.abs(p[k] - a[k] - s * (b[k] - a[k])) > CUT * within[k]) {
                return false;
            }
        }
        return true;
    }

    // ---- what bodies ask of triangles

    /** Whether a region of a body is solid, once hollows are told. */
    boolean solid(int body, int region) {
        var b = bodies.get(body);
        return b.flush[region] || b.solid[region] ^ hollow[body];
    }

    /** The front of a triangle as given: of no length for one with no area. */
    double[] normal(int i) {
        if (i < plane.length && plane[i] != null) {
            return plane[i].clone();
        }
        var c = tri[i];
        var x = Tris.front(corners.at(c[0]), corners.at(c[1]), corners.at(c[2]));
        if (Tris.length(x) == 0 && src[i] >= 0) {
            var g = given[src[i]];
            x = Tris.front(raw[g[0]], raw[g[1]], raw[g[2]]);
        }
        return Tris.unit(x);
    }

    double area(int i) {
        var c = tri[i];
        return Tris.length(Tris.front(corners.at(c[0]), corners.at(c[1]), corners.at(c[2]))) / 2;
    }

    /**
     * Triangles that fill the ring, cut from the corner of the triangle that has fewest cuts beside it, so that nothing
     * is left open.
     */
    int[][] fan(int i) {
        var r = ring[i];
        if (r.length == 3) {
            return new int[][] { r };
        }
        var best = 0;
        var least = Integer.MAX_VALUE;
        var c = tri[i];
        for (var k = 0; k < r.length; k++) {
            if (!isCorner(c, r[k])) {
                continue;
            }
            var beside = 0;
            for (var d = 1; d < r.length && !isCorner(c, r[(k + d) % r.length]); d++) {
                beside++;
            }
            for (var d = 1; d < r.length && !isCorner(c, r[(k - d + r.length) % r.length]); d++) {
                beside++;
            }
            budget.steps(r.length);
            if (beside < least) {
                least = beside;
                best = k;
            }
        }
        var out = new int[r.length - 2][];
        for (var k = 0; k < out.length; k++) {
            out[k] = new int[] { r[best], r[(best + k + 1) % r.length], r[(best + k + 2) % r.length] };
        }
        return out;
    }

    private boolean isCorner(int[] c, int q) {
        return q == rep[c[0]] || q == rep[c[1]] || q == rep[c[2]];
    }

    /** Triangles that fill the ring, none of them flat if that can be: corners are clipped, the tallest first. */
    int[][] fill(int i) {
        var r = ring[i];
        if (r.length == 3) {
            return new int[][] { r };
        }
        var left = new ArrayList<Integer>();
        for (var q : r) {
            left.add(q);
        }
        var out = new ArrayList<int[]>();
        while (left.size() > 3) {
            var at = clip(left);
            var k = left.size();
            out.add(new int[] { left.get((at + k - 1) % k), left.get(at), left.get((at + 1) % k) });
            left.remove(at);
        }
        out.add(new int[] { left.get(0), left.get(1), left.get(2) });
        return out.toArray(int[][]::new);
    }

    /** The corner to clip: the tallest whose clipping leaves some triangle of a fair height among the rest. */
    private int clip(List<Integer> left) {
        var k = left.size();
        var tall = new double[k];
        var by = new Integer[k];
        for (var x = 0; x < k; x++) {
            by[x] = x;
            tall[x] = height(left.get((x + k - 1) % k), left.get(x), left.get((x + 1) % k));
        }
        Arrays.sort(by, (x, y) -> {
            var z = Double.compare(tall[y], tall[x]);
            return z != 0 ? z : Integer.compare(x, y);
        });
        var at = -1;
        for (int x : by) {
            var most = 0.0;
            budget.steps(k);
            for (var y = 1; y < k; y++) {
                int a = (x + y) % k, b = (x + y + 1) % k, d = (x + y + 2) % k;
                if (b == x) {
                    b = (b + 1) % k;
                }
                if (d == x || d == b) {
                    d = (d + 1) % k;
                }
                if (d == x) {
                    d = (d + 1) % k;
                }
                most = Math.max(most, height(left.get(a), left.get(b), left.get(d)));
            }
            var fair = most > 1e-3 * tall[by[0]];
            if (fair || most > 0 && at < 0) {
                at = x;
                if (fair) {
                    break;
                }
            }
        }
        return at < 0 ? by[0] : at;
    }

    /** The least height a triangle of these corners has. */
    private double height(int a, int b, int d) {
        double[] p = corners.at(a), q = corners.at(b), r = corners.at(d);
        var longest = Math.max(Tris.distance2(p, q), Math.max(Tris.distance2(q, r), Tris.distance2(r, p)));
        return Tris.length(Tris.front(p, q, r)) / Math.sqrt(Math.max(Double.MIN_NORMAL, longest));
    }

    /** The corners of a triangle, nine doubles. */
    double[] nine(int[] c) {
        var out = new double[9];
        for (var k = 0; k < 3; k++) {
            System.arraycopy(corners.at(c[k]), 0, out, 3 * k, 3);
        }
        return out;
    }
}
