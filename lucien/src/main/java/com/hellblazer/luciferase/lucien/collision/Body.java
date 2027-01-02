// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntConsumer;

/**
 * Triangles joined to one another, and the regions they divide space into: which is outside, which have depth, and which
 * are solid. Its triangles are cut where they meet one another unless it is closed by itself or is one surface that ends
 * somewhere.
 * <p>
 * Everything the body's regions are asked of goes to the triangles that bound the region in question, held by region, or
 * to a search over the body's surface, never over every triangle for every region.
 */
final class Body {

    /** What the body is built from; let go of once it is built. */
    private Cells       cells;
    /** The triangles the body was made of, before cutting. */
    final int[]         from;
    /** Its triangles. */
    final int[]         set;
    int                 regions;
    int                 outer;
    /** By place in the set: the region the triangle's front faces, and the one behind it. */
    int[]               front;
    int[]               back;
    private double[]    volume;
    /** By region: the area of the triangles about it. */
    private double[]    faced;
    /** By region: how far off its triangles may be for the rounding of their corners. */
    private double[]    last;
    /** A region with no depth. */
    boolean[]           thin;
    private boolean     hollow;
    boolean[]           solid;
    /** What stands against the outside from within: solid whether this is a solid or a hollow in one. */
    boolean[]           flush;
    final double[]      low  = { Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY };
    final double[]      high = { Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY };

    /** The surface: the triangles that fill each ring, nine doubles each. */
    private final double[][] surface;
    /** By surface triangle: its place in the set. */
    private final int[]      owner;
    /** By place in the set: its first surface triangle; one more at the end. */
    private final int[]      first;
    private Boxes            boxes;
    /** By region: the places in the set that have it on one side and another region on the other. */
    private int[][]          bounding;

    /**
     * How many times as far off as the others about a region a triangle must be before they are told apart by place.
     * Last places are powers of two, so this is six of them.
     */
    private static final double UNEVEN = 64;

    /**
     * How many triangles the lines through a region's faces may be held to before its faces are asked one by one for
     * what is beside them: these at least, and so many for each triangle about it.
     */
    private static final long LINES_LEAST = 1 << 20;
    private static final long LINES_EACH  = 256;

    /** Triangles {@code from}; {@code shut} says that they are closed by themselves and turned one way. */
    Body(Cells cells, int[] from, boolean shut) {
        this.cells = cells;
        this.from = from;
        var sides = new Sides(from, cells.ring);
        var patches = cells.patches(from, sides);
        // one surface that ends somewhere has one region about it
        var sheet = !shut && patches.groups().size() == 1 && ends(sides);
        var cut = from;
        ExactPlaces places = null;
        if (!shut && !sheet) {
            var result = cells.cut(from);
            cut = result.set();
            places = result.places();
            if (!Arrays.equals(cut, from)) {
                sides = new Sides(cut, cells.ring);
                patches = cells.patches(cut, sides);
            }
        }
        set = cut;
        var lies = new byte[set.length];
        for (var x = 0; x < set.length; x++) {
            lies[x] = patches.lie()[set[x]];
        }

        first = new int[set.length + 1];
        var fans = new int[set.length][][];
        for (var x = 0; x < set.length; x++) {
            fans[x] = cells.fan(set[x]);
            first[x + 1] = first[x] + fans[x].length;
        }
        surface = new double[first[set.length]][];
        owner = new int[surface.length];
        var local = cells.localIndex();
        var volumes = new double[set.length];
        var areas = new double[set.length];
        var origin = cells.corners.at(cells.ring[set[0]][0]);
        for (var x = 0; x < set.length; x++) {
            var i = set[x];
            local[i] = x;
            var j = first[x];
            for (var q : fans[x]) {
                var nine = cells.nine(q);
                surface[j] = nine;
                owner[j++] = x;
                volumes[x] += sixth(origin, nine);
            }
            areas[x] = cells.area(i);
            for (var q : cells.ring[i]) {
                var p = cells.corners.at(q);
                for (var k = 0; k < 3; k++) {
                    low[k] = Math.min(low[k], p[k]);
                    high[k] = Math.max(high[k], p[k]);
                }
            }
        }
        var orders = new TreeMap<Integer, int[]>(); // round each side that more than two have: places in sides
        if (!shut && !sheet) {
            for (var e = 0; e < sides.count(); e++) {
                if (sides.many(e) > 2) {
                    orders.put(e, round(sides, e, places));
                }
            }
        }
        join(sides, orders, shut, sheet, lies, volumes, areas);
        bound();
        thinness();
        hollow = noDepth();
        label(sides, orders, areas);
    }

    private static boolean ends(Sides sides) {
        for (var e = 0; e < sides.count(); e++) {
            if (sides.many(e) == 1) {
                return true;
            }
        }
        return false;
    }

    /** The volume between the origin and a triangle, positive when it faces away. */
    private static double sixth(double[] o, double[] t) {
        double ax = t[0] - o[0], ay = t[1] - o[1], az = t[2] - o[2];
        double bx = t[3] - o[0], by = t[4] - o[1], bz = t[5] - o[2];
        double cx = t[6] - o[0], cy = t[7] - o[1], cz = t[8] - o[2];
        return (ax * (by * cz - bz * cy) + ay * (bz * cx - bx * cz) + az * (bx * cy - by * cx)) / 6;
    }

    /** Whether no region but the outer one has depth. */
    boolean hollow() {
        return hollow;
    }

    /** Found once the thin regions are known: it is asked of each body that a smaller one lies near. */
    private boolean noDepth() {
        for (var r = 0; r < regions; r++) {
            if (r != outer && !thin[r]) {
                return false;
            }
        }
        return true;
    }

    // ---- the triangles round a side, in turn

    /** The places of side e, going round it. Too near to tell so by angles, they are told exactly. */
    private int[] round(Sides sides, int e, ExactPlaces places) {
        var k = sides.many(e);
        int a = Sides.low(sides.keyOf(e)), b = Sides.high(sides.keyOf(e));
        double[] p = cells.corners.at(a), q = cells.corners.at(b);
        var u = Tris.minus(q, p);
        var length = Tris.length(u);
        Tris.unit(u);
        var b1 = Tris.unit(Math.abs(u[0]) < .6 ? new double[] { 0, u[2], -u[1] } : new double[] { -u[2], 0, u[0] });
        var b2 = Tris.cross(u, b1);
        var big = 0.0;
        for (var x = 0; x < 3; x++) {
            big = Math.max(big, Math.max(Math.abs(p[x]), Math.abs(q[x])));
        }
        var order = new Integer[k];
        var angle = new double[k];
        for (var x = 0; x < k; x++) {
            order[x] = x;
            var n = cells.normal(sides.ring(sides.from(e) + x));
            var t = Tris.cross(n, u);
            var way = sides.way(sides.from(e) + x);
            angle[x] = Math.atan2(way * Tris.dot(t, b2), way * Tris.dot(t, b1));
        }
        cells.budget.steps(k);
        Arrays.sort(order, Comparator.comparingDouble(x -> angle[x]));
        var least = Double.POSITIVE_INFINITY;
        for (var x = 0; x < k; x++) {
            var gap = angle[order[x]] - angle[order[(x + k - 1) % k]];
            if (x == 0) {
                gap += 2 * Math.PI;
            }
            least = Math.min(least, gap);
        }
        if (!(least > 1e-8 + 0x1p-45 * big / length)) {
            var far = new int[k];
            for (var x = 0; x < k; x++) {
                for (var z : cells.ring[sides.ring(sides.from(e) + x)]) {
                    if (z != a && z != b) {
                        far[x] = z;
                    }
                }
            }
            // 0: with the first; 1: before the half turn; 2: opposite; 3: after it
            var half = new int[k];
            for (var x = 1; x < k; x++) {
                var z = places.side(a, b, far[0], far[x]);
                half[x] = z > 0 ? 1 : z < 0 ? 3 : places.sameSide(a, b, far[0], far[x]) ? 0 : 2;
            }
            Arrays.sort(order, (x, y) -> {
                if (half[x] != half[y]) {
                    return Integer.compare(half[x], half[y]);
                }
                if (x.equals(y)) {
                    return 0;
                }
                return half[x] % 2 == 0 ? Integer.compare(x, y) : -places.side(a, b, far[x], far[y]);
            });
        }
        var out = new int[k];
        for (var x = 0; x < k; x++) {
            out[x] = sides.from(e) + order[x];
        }
        return out;
    }

    // ---- regions

    /** Join the sides of triangles that face one another, and take the joined for regions. */
    private void join(Sides sides, Map<Integer, int[]> orders, boolean shut, boolean sheet, byte[] lies,
                      double[] volumes, double[] areas) {
        var local = cells.localIndex();
        var up = new int[2 * set.length]; // of the triangle at place x: 2x is its front, 2x + 1 its back
        for (var i = 0; i < up.length; i++) {
            up[i] = i;
        }
        if (sheet) {
            for (var x = 1; x < up.length; x++) {
                union(up, 0, x);
            }
        } else if (shut) {
            for (var x = 0; x < set.length; x++) {
                var t = lies[x] == lies[0] ? 0 : 1;
                union(up, t, 2 * x);
                union(up, 1 - t, 2 * x + 1);
            }
        } else {
            for (var e = 0; e < sides.count(); e++) {
                var x = sides.from(e);
                var many = sides.many(e);
                if (many == 1) {
                    var i = local[sides.ring(x)];
                    union(up, 2 * i, 2 * i + 1);
                } else if (many == 2) {
                    int i = 2 * local[sides.ring(x)], j = 2 * local[sides.ring(x + 1)];
                    var t = sides.way(x) == sides.way(x + 1) ? 1 : 0;
                    union(up, i, j + t);
                    union(up, i + 1, j + 1 - t);
                }
            }
        }
        for (var order : orders.values()) {
            for (var x = 0; x < order.length; x++) {
                int a = order[x], b = order[(x + 1) % order.length];
                union(up, 2 * local[sides.ring(a)] + (sides.way(a) > 0 ? 0 : 1),
                      2 * local[sides.ring(b)] + (sides.way(b) > 0 ? 1 : 0));
            }
        }
        var name = new int[up.length];
        Arrays.fill(name, -1);
        regions = 0;
        for (var i = 0; i < up.length; i++) {
            var r = Cells.find(up, i);
            if (name[r] < 0) {
                name[r] = regions++;
            }
        }
        front = new int[set.length];
        back = new int[set.length];
        volume = new double[regions];
        faced = new double[regions];
        last = new double[regions];
        var extent = Math.max(high[0] - low[0], Math.max(high[1] - low[1], high[2] - low[2]));
        for (var x = 0; x < set.length; x++) {
            var i = set[x];
            var f = front[x] = name[Cells.find(up, 2 * x)];
            var b = back[x] = name[Cells.find(up, 2 * x + 1)];
            volume[f] -= volumes[x];
            volume[b] += volumes[x];
            faced[f] += areas[x];
            faced[b] += areas[x];
            var n = cells.normal(i);
            var w = 0.0;
            for (var q : cells.tri[i]) {
                var z = 0.0;
                var p = cells.corners.at(q);
                for (var k = 0; k < 3; k++) {
                    z += Math.abs(n[k]) * Cells.ulp(p[k]);
                }
                w = Math.max(w, z);
            }
            w += 1e-12 * extent;
            last[f] = Math.max(last[f], w);
            last[b] = Math.max(last[b], w);
        }
        outer = 0;
        for (var r = 1; r < regions; r++) {
            if (volume[r] < volume[outer]) {
                outer = r;
            }
        }
        if (regions > 1) {
            var all = 0.0;
            var most = 0.0;
            for (var r = 0; r < regions; r++) {
                all += faced[r] / 2;
                most = Math.max(most, last[r]);
            }
            if (volume[outer] >= -most * all) {
                outer = beyond(areas);
            }
        }
    }

    private static void union(int[] up, int a, int b) {
        a = Cells.find(up, a);
        b = Cells.find(up, b);
        if (a != b) {
            up[Math.max(a, b)] = Math.min(a, b);
        }
    }

    /**
     * Where there is too little volume to tell the outside by: what is past the last of the triangles on the line through
     * the largest one, along its front.
     */
    private int beyond(double[] areas) {
        var largest = 0;
        for (var y = 1; y < set.length; y++) {
            if (areas[y] > areas[largest]) {
                largest = y;
            }
        }
        var p = sampleOf(set[largest]);
        var n = cells.normal(set[largest]);
        var most = Double.NEGATIVE_INFINITY;
        var found = front[largest];
        cells.budget.steps(surface.length);
        for (var j = 0; j < surface.length; j++) {
            var crossing = Tris.crossing(surface[j], p, n);
            if (crossing != null && crossing.depth() > most) {
                most = crossing.depth();
                found = crossing.sign() > 0 ? front[owner[j]] : back[owner[j]];
            }
        }
        return found;
    }

    private double[] sampleOf(int i) {
        var c = cells.tri[i];
        return Tris.sample(cells.corners.at(c[0]), cells.corners.at(c[1]), cells.corners.at(c[2]));
    }

    /** Hold, for each region, the triangles that bound it. */
    private void bound() {
        var many = new int[regions];
        for (var x = 0; x < set.length; x++) {
            if (front[x] != back[x]) {
                many[front[x]]++;
                many[back[x]]++;
            }
        }
        bounding = new int[regions][];
        for (var r = 0; r < regions; r++) {
            bounding[r] = new int[many[r]];
        }
        Arrays.fill(many, 0);
        for (var x = 0; x < set.length; x++) {
            if (front[x] != back[x]) {
                bounding[front[x]][many[front[x]]++] = x;
                bounding[back[x]][many[back[x]]++] = x;
            }
        }
    }

    // ---- which regions hold something

    private void thinness() {
        thin = new boolean[regions];
        for (var r = 0; r < regions; r++) {
            if (r == outer) {
                continue;
            }
            var w = 1.5 * last[r];
            if (Math.abs(volume[r]) * 2 <= w * faced[r]) {
                thin[r] = !holds(r);
            }
        }
    }

    /**
     * Whether somewhere on a line from a face of the region there is more of it than the rounding. The region is allowed
     * the rounding of its worst triangle. Where some triangle about it has a corner far off beside its others, each
     * stretch of line is allowed instead the rounding where it starts and where it ends, and lines are cast from beside
     * each face's best known corner as well.
     * <p>
     * Where no line has, every face is cast against every other. So the finer allowance is not kept for a second pass:
     * a worst triangle far off can allow more than the region is deep anywhere, and the first pass would then go through
     * all of it and find nothing.
     * <p>
     * A large region that is thin all over costs that in full, which is the number of its triangles squared. Past an
     * allowance in proportion to them, each face is asked instead only whether another is within the rounding beside it,
     * which takes those near by; and where that too passes the allowance, as it can where long triangles lie across one
     * another, the region is taken as thin. It is that region that is given up on, never the build, and
     * {@link Cells#gaveUp} then says that it was not decided.
     */
    private boolean holds(int r) {
        var byPlace = uneven(r);
        var pieces = 0L;
        for (var x : bounding[r]) {
            pieces += first[x + 1] - first[x];
        }
        var most = LINES_LEAST + LINES_EACH * pieces;
        var spent = 0L;
        for (var x : bounding[r]) {
            var n = cells.normal(set[x]);
            if (Tris.length(n) == 0) {
                continue;
            }
            if (spent > most) {
                return beside(r, byPlace, most);
            }
            // from beside its best known corner first: a face that runs far off may be sampled where nothing is known
            // well, though the region has depth next to where it starts
            if (byPlace) {
                spent += pieces;
                if (deeper(r, besideOf(set[x]), n, true)) {
                    return true;
                }
            }
            spent += pieces;
            if (deeper(r, sampleOf(set[x]), n, byPlace)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether some face of region r has no other within the rounding of it, across it: then the region has depth there.
     * False when finding that out takes more than {@code most} triangles.
     */
    private boolean beside(int r, boolean byPlace, long most) {
        var spent = 0L;
        var near = new IntList();
        for (var x : bounding[r]) {
            var n = cells.normal(set[x]);
            if (Tris.length(n) == 0) {
                continue;
            }
            var p = sampleOf(set[x]);
            var own = last[r];
            for (var j = first[x]; j < first[x + 1]; j++) {
                var crossing = byPlace ? Tris.crossing(surface[j], p, n) : null;
                if (crossing != null) {
                    own = roundingAt(j, p, n, crossing.depth());
                    break;
                }
            }
            var reach = 3 * Math.max(own, last[r]);
            var from = new double[3];
            var to = new double[3];
            for (var k = 0; k < 3; k++) {
                from[k] = p[k] - reach * Math.abs(n[k]) - reach;
                to[k] = p[k] + reach * Math.abs(n[k]) + reach;
            }
            near.clear();
            boxes().meeting(from, to, near::add);
            cells.budget.steps(near.size() + 1);
            if ((spent += near.size() + 1) > most) {
                cells.gaveUp = true; // taken as thin without being found so
                return false;
            }
            var alone = true;
            for (var z = 0; z < near.size() && alone; z++) {
                var j = near.get(z);
                var y = owner[j];
                if (y == x || front[y] == back[y] || front[y] != r && back[y] != r) {
                    continue;
                }
                var crossing = Tris.crossing(surface[j], p, n);
                if (crossing != null) {
                    var other = byPlace ? roundingAt(j, p, n, crossing.depth()) : last[r];
                    alone = Math.abs(crossing.depth()) > 1.5 * Math.max(own, other);
                }
            }
            if (alone) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a triangle about the region has a corner far off beside its nearest corner and its shortest side: a
     * corner known far less well than what is next to the others. It is asked of each triangle by itself, not of how it
     * compares with the rest, so that it does not matter how many of the triangles about the region run to that corner.
     * A mesh that is far from the origin all over, or has fine triangles beside coarse ones, has no such triangle.
     */
    private boolean uneven(int r) {
        for (var x : bounding[r]) {
            var c = cells.tri[set[x]];
            var far = 0.0;
            var near = Double.MAX_VALUE;
            var side = Double.MAX_VALUE;
            for (var k = 0; k < 3; k++) {
                var p = cells.corners.at(c[k]);
                var out = Math.max(Math.abs(p[0]), Math.max(Math.abs(p[1]), Math.abs(p[2])));
                far = Math.max(far, out);
                near = Math.min(near, out);
                side = Math.min(side, Tris.distance2(p, cells.corners.at(c[(k + 1) % 3])));
            }
            if (Cells.ulp(far) > UNEVEN * Cells.ulp(Math.max(near, Math.sqrt(side)))) {
                return true;
            }
        }
        return false;
    }

    /** Whether the line from p along n has more of region r on it than the rounding, somewhere. */
    private boolean deeper(int r, double[] p, double[] n, boolean byPlace) {
        var hits = new ArrayList<double[]>();
        for (var y : bounding[r]) {
            cells.budget.steps(first[y + 1] - first[y]);
            for (var j = first[y]; j < first[y + 1]; j++) {
                var crossing = Tris.crossing(surface[j], p, n);
                if (crossing == null) {
                    continue;
                }
                var into = (front[y] == r ? crossing.sign() : 0) - (back[y] == r ? crossing.sign() : 0);
                if (into != 0) {
                    var w = byPlace ? roundingAt(j, p, n, crossing.depth()) : last[r];
                    hits.add(new double[] { crossing.depth(), into, w });
                }
            }
        }
        hits.sort(Comparator.comparingDouble(h -> h[0]));
        var sum = 0.0;
        for (var h = 0; h + 1 < hits.size(); h++) {
            sum += hits.get(h)[1];
            var w = 1.5 * Math.max(hits.get(h)[2], hits.get(h + 1)[2]);
            if (sum != 0 && hits.get(h + 1)[0] - hits.get(h)[0] > w) {
                return true;
            }
        }
        return false;
    }

    /**
     * A place in triangle {@code i} near its corner nearest the origin, which is the one known best: no farther from it,
     * along each of the sides there, than a share of the shortest side.
     */
    private double[] besideOf(int i) {
        var c = cells.tri[i];
        var at = 0;
        var least = Double.MAX_VALUE;
        var side = Double.MAX_VALUE;
        for (var k = 0; k < 3; k++) {
            var p = cells.corners.at(c[k]);
            var out = Math.max(Math.abs(p[0]), Math.max(Math.abs(p[1]), Math.abs(p[2])));
            if (out < least) {
                least = out;
                at = k;
            }
            side = Math.min(side, Tris.distance2(p, cells.corners.at(c[(k + 1) % 3])));
        }
        double[] a = cells.corners.at(c[at]), b = cells.corners.at(c[(at + 1) % 3]);
        var d = cells.corners.at(c[(at + 2) % 3]);
        return Tris.at(a, b, d, .2137 * Math.sqrt(side / Tris.distance2(a, b)),
                       .3391 * Math.sqrt(side / Tris.distance2(a, d)));
    }

    /**
     * How far off surface triangle {@code j} may be, across itself, where the line from p along d crosses it: the
     * rounding of its corners, each by how near the crossing is to it. A corner far off is known far less well than the
     * others, and says little about a place next to them.
     */
    private double roundingAt(int j, double[] p, double[] d, double depth) {
        var t = surface[j];
        double[] at = { p[0] + depth * d[0], p[1] + depth * d[1], p[2] + depth * d[2] };
        var a = Tris.nearest(at, t);
        int b = (a + 3) % 9, c = (a + 6) % 9;
        double[] u = { t[b] - t[a], t[b + 1] - t[a + 1], t[b + 2] - t[a + 2] };
        double[] v = { t[c] - t[a], t[c + 1] - t[a + 1], t[c + 2] - t[a + 2] };
        double[] q = { at[0] - t[a], at[1] - t[a + 1], at[2] - t[a + 2] };
        var n = Tris.normal(t);
        var nn = Tris.dot(n, n);
        var ofB = Math.max(0, Math.min(1, Tris.dot(Tris.cross(q, v), n) / nn));
        var ofC = Math.max(0, Math.min(1, Tris.dot(Tris.cross(u, q), n) / nn));
        var ofA = Math.max(0, 1 - ofB - ofC);
        var length = Math.sqrt(nn);
        var w = 1e-12 * Math.max(Math.abs(q[0]), Math.max(Math.abs(q[1]), Math.abs(q[2])));
        for (var k = 0; k < 3; k++) {
            w += Math.abs(n[k]) / length * (ofA * Cells.ulp(t[a + k]) + ofB * Cells.ulp(t[b + k])
                                            + ofC * Cells.ulp(t[c + k]));
        }
        return w;
    }

    // ---- which are solid

    private void label(Sides sides, Map<Integer, int[]> orders, double[] areas) {
        flush = new boolean[regions];
        solid = new boolean[regions];
        for (var r = 0; r < regions; r++) {
            solid[r] = r != outer && !thin[r];
        }
        if (regions <= 2) {
            return;
        }
        new Covering(cells, this, sides, orders, areas).label();
    }

    /**
     * Whether the outside is no more than the rounding away beyond some triangle about this region: faces meant to be in
     * one plane need not be.
     */
    boolean against(int r) {
        var w = 2 * last[r];
        for (var x : bounding[r]) {
            cells.budget.step();
            var i = set[x];
            var q = cells.ring[i];
            if (q.length != 3) {
                continue;
            }
            double[] a = cells.corners.at(q[0]), b = cells.corners.at(q[1]), c = cells.corners.at(q[2]);
            var longest = Math.max(Tris.distance2(a, b), Math.max(Tris.distance2(b, c), Tris.distance2(c, a)));
            if (2 * cells.area(i) < 8 * w * Math.sqrt(longest)) {
                continue;
            }
            var p = Tris.sample(a, b, c);
            var n = cells.normal(i);
            var way = back[x] == r ? 1 : -1;
            var from = new double[3];
            var to = new double[3];
            for (var k = 0; k < 3; k++) {
                var end = p[k] + way * w * n[k];
                from[k] = Math.min(p[k], end) - w;
                to[k] = Math.max(p[k], end) + w;
            }
            var near = new IntList();
            boxes().meeting(from, to, near::add);
            near.sort();
            cells.budget.steps(near.size());
            var far = 0.0;
            var beyond = -1;
            for (var z = 0; z < near.size(); z++) {
                var j = near.get(z);
                var crossing = Tris.crossing(surface[j], p, n);
                if (crossing == null) {
                    continue;
                }
                var d = way * crossing.depth();
                if (d <= far || d > w) {
                    continue;
                }
                far = d;
                beyond = crossing.sign() * way > 0 ? front[owner[j]] : back[owner[j]];
            }
            if (beyond == outer) {
                return true;
            }
        }
        return false;
    }

    // ---- what is asked of the surface

    private Boxes boxes() {
        if (boxes == null) {
            var from = new double[surface.length][3];
            var to = new double[surface.length][3];
            for (var j = 0; j < surface.length; j++) {
                Tris.box(surface[j], from[j], to[j]);
            }
            boxes = new Boxes(from, to);
        }
        return boxes;
    }

    /** Make ready to be asked from many threads, and let go of what only the build needs. */
    void ready() {
        boxes();
        cells = null;
    }

    int surfaces() {
        return surface.length;
    }

    double[] surface(int j) {
        return surface[j];
    }

    /** Whether the surface triangle parts two regions. */
    boolean parts(int j) {
        return front[owner[j]] != back[owner[j]];
    }

    /** Give the surface triangles whose boxes meet this box. */
    void meeting(double[] from, double[] to, IntConsumer each) {
        boxes().meeting(from, to, each);
    }

    /**
     * Whether the surface comes within {@code reach} of p. The first triangle that does ends the search, and
     * {@code budget} is charged for each one measured.
     */
    boolean within(double[] p, double reach, Budget budget) {
        var q = new double[3];
        var from = new double[] { p[0] - reach, p[1] - reach, p[2] - reach };
        var to = new double[] { p[0] + reach, p[1] + reach, p[2] + reach };
        return boxes().any(from, to, j -> {
            budget.step();
            Tris.closest(p, surface[j], q);
            return Math.sqrt(Tris.distance2(p, q)) <= reach;
        });
    }

    /** The region a point off the surface is in. */
    int region(double[] p) {
        return region(p, null);
    }

    /** The region a point off the surface is in; while building, {@code budget} is charged for what was looked at. */
    int region(double[] p, Budget budget) {
        for (var k = 0; k < 3; k++) {
            if (p[k] <= low[k] || p[k] >= high[k]) {
                return outer;
            }
        }
        var sum = new TreeMap<Integer, Integer>();
        boxes().meeting(p, new double[] { high[0], p[1], p[2] }, j -> {
            if (budget != null) {
                budget.step();
            }
            var x = owner[j];
            if (front[x] == back[x]) {
                return;
            }
            var sign = Tris.crossingAlongX(surface[j], p);
            if (sign != 0) {
                sum.merge(front[x], sign, Integer::sum);
                sum.merge(back[x], -sign, Integer::sum);
            }
        });
        var best = outer;
        for (var e : sum.entrySet()) {
            if (e.getKey() != outer && e.getValue() != 0 && (best == outer || !thin[e.getKey()])) {
                best = e.getKey();
            }
        }
        return best;
    }
}
