// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Which regions of a body are solid. A region covered an odd number of times, counted by how often the triangles about it
 * are given, is solid. One covered an even number of times is covered twice, and solid, or is a gap that solids leave.
 * <p>
 * For certain covered twice: one that lies against the outside over doubled triangles (if a single solid has it, it
 * stands flush in that: solid there, and solid too where that is a hollow, as a crate against the wall of a room is), and
 * one with three triangles between it and what is covered once, since one solid can lie behind only one of them. Of the
 * rest the triangles tell nothing for certain, and three things are weighed by their length, each region by itself, the
 * clearest first. Where two surfaces cross at one of its sides with the outside opposite, it is covered twice. Where they
 * cross with something covered twice opposite, and what is on either hand is covered once, it is a gap: so is a room
 * whose walls run past one another. Where two solids abut on it, it is a gap. With nothing on either side it is a gap,
 * unless the face it has in common with something covered twice, or as little known as it is, goes on, at one of its
 * sides, between two that are covered once: then two solids are laid end to end in a third.
 */
final class Covering {

    /** How much more must speak for covered twice than for a gap. */
    private static final double WEIGHT = 1.5;

    private final Cells              cells;
    private final Body               body;
    private final Sides              sides;
    private final Map<Integer, int[]> orders;
    private final double[]           areas;
    private final int                regions;
    private final int                outer;
    private boolean[]                odd;

    Covering(Cells cells, Body body, Sides sides, Map<Integer, int[]> orders, double[] areas) {
        this.cells = cells;
        this.body = body;
        this.sides = sides;
        this.orders = orders;
        this.areas = areas;
        regions = body.regions;
        outer = body.outer;
    }

    private record Edge(int to, int odd) {
    }

    /** Across one side: the region opposite, the two on either hand, and how long the side is. */
    private record Turn(int over, int a, int b, double length) {
    }

    /** What the weighing says of a region: how surely, and how many times it is covered, 0 or 2. */
    private record Told(int region, double sure, int is) {
    }

    void label() {
        // by two regions with a triangle between them: the area of those given an even and an odd number of times
        var pairs = new TreeMap<Long, double[]>();
        for (var x = 0; x < body.set.length; x++) {
            int f = body.front[x], b = body.back[x];
            if (f != b) {
                pairs.computeIfAbsent(Sides.key(f, b), k -> new double[2])[cells.mult[body.set[x]] & 1] += areas[x];
            }
        }
        // how often each region is covered, odd or even, told by how often the triangles about it are given; where that
        // does not agree, one given once against the outside goes first, then the larger area
        var up = new int[regions];
        odd = new boolean[regions];
        for (var r = 0; r < regions; r++) {
            up[r] = r;
        }
        var sorted = new ArrayList<>(pairs.entrySet());
        sorted.sort((x, y) -> {
            var z = Boolean.compare(single(y.getKey(), y.getValue()), single(x.getKey(), x.getValue()));
            if (z != 0) {
                return z;
            }
            z = Double.compare(Math.abs(y.getValue()[0] - y.getValue()[1]),
                               Math.abs(x.getValue()[0] - x.getValue()[1]));
            return z != 0 ? z : Long.compare(x.getKey(), y.getKey());
        });
        var next = new HashMap<Integer, List<Edge>>();
        for (var pair : sorted) {
            int a = Sides.low(pair.getKey()), b = Sides.high(pair.getKey());
            int u = Cells.find(up, a), v = Cells.find(up, b);
            if (u == v) {
                continue;
            }
            up[u] = v;
            var d = pair.getValue()[1] > pair.getValue()[0] ? 1 : 0;
            next.computeIfAbsent(a, k -> new ArrayList<>()).add(new Edge(b, d));
            next.computeIfAbsent(b, k -> new ArrayList<>()).add(new Edge(a, d));
        }
        var seen = new boolean[regions];
        var queue = new ArrayDeque<Integer>(List.of(outer));
        seen[outer] = true;
        while (!queue.isEmpty()) {
            var a = queue.poll();
            for (var edge : next.getOrDefault(a, List.of())) {
                if (!seen[edge.to]) {
                    seen[edge.to] = true;
                    odd[edge.to] = odd[a] ^ edge.odd == 1;
                    queue.add(edge.to);
                }
            }
        }
        var even = new ArrayList<Integer>();
        for (var r = 0; r < regions; r++) {
            if (r != outer && !body.thin[r] && seen[r] && !odd[r]) {
                even.add(r);
            }
        }
        if (!even.isEmpty()) {
            covered(even);
        }
        flat(pairs.keySet());
    }

    /** A region with no depth goes with the solid it lies on. */
    private void flat(Set<Long> pairs) {
        var solid = body.solid;
        for (var on = true; on; ) {
            on = false;
            cells.budget.steps(pairs.size());
            for (var pair : pairs) {
                int a = Sides.low(pair), b = Sides.high(pair);
                if (a == outer || b == outer || solid[a] == solid[b]) {
                    continue;
                }
                var t = solid[a] ? b : a;
                if (body.thin[t]) {
                    solid[t] = true;
                    body.flush[t] = body.flush[a + b - t];
                    on = true;
                }
            }
        }
    }

    /** Against the outside and given once: what is behind it is covered once. More copies can be a mistake, fewer not. */
    private boolean single(long key, double[] area) {
        return (Sides.low(key) == outer || Sides.high(key) == outer) && area[1] > area[0];
    }

    /** By region and region beside it: how many triangles are between them. */
    private Map<Integer, Map<Integer, Integer>> beside() {
        var layers = new TreeMap<Long, double[]>();
        for (var x = 0; x < body.set.length; x++) {
            int f = body.front[x], b = body.back[x];
            if (f != b) {
                var a = layers.computeIfAbsent(Sides.key(f, b), k -> new double[2]);
                a[0] += areas[x];
                a[1] += areas[x] * cells.mult[body.set[x]];
            }
        }
        var out = new HashMap<Integer, Map<Integer, Integer>>();
        layers.forEach((key, a) -> {
            int r = Sides.low(key), o = Sides.high(key), times = (int) Math.round(a[1] / a[0]);
            out.computeIfAbsent(r, k -> new TreeMap<>()).put(o, times);
            out.computeIfAbsent(o, k -> new TreeMap<>()).put(r, times);
        });
        return out;
    }

    /** By region of {@code even}: the next regions with depth, and how many triangles are on the way. */
    private Map<Integer, Map<Integer, Integer>> through(List<Integer> even,
                                                        Map<Integer, Map<Integer, Integer>> beside) {
        var out = new HashMap<Integer, Map<Integer, Integer>>();
        var reaches = 0L;
        for (var r : even) {
            var found = new TreeMap<Integer, Integer>();
            var deep = new HashMap<Integer, Integer>();
            deep.put(r, 0);
            var queue = new ArrayDeque<Integer>(List.of(r));
            while (!queue.isEmpty()) {
                var o = queue.poll();
                var near = beside.getOrDefault(o, Map.of());
                cells.budget.steps(near.size() + 1);
                near.forEach((z, times) -> {
                    if (deep.containsKey(z)) {
                        return;
                    }
                    deep.put(z, deep.get(o) + times);
                    if (body.thin[z]) {
                        queue.add(z);
                    } else {
                        found.put(z, deep.get(z));
                    }
                });
            }
            reaches += found.size();
            cells.budget.list(Budget.Listed.REACHES, reaches);
            out.put(r, found);
        }
        return out;
    }

    /** The region the triangle at this place of a side faces, going the way it does along the side. */
    private int facing(int place, int[] local) {
        var x = local[sides.ring(place)];
        return sides.way(place) > 0 ? body.front[x] : body.back[x];
    }

    private void covered(List<Integer> even) {
        var beside = beside();
        var through = through(even, beside);
        var many = new HashMap<Integer, Integer>();
        many.put(outer, 0);
        var out = new HashSet<Integer>(); // those that lie against the outside
        for (var r : even) {
            var next = through.get(r);
            if (next.containsKey(outer) || body.against(r)) {
                many.put(r, 2);
                out.add(r);
            } else {
                for (var o : next.entrySet()) {
                    if (odd[o.getKey()] && o.getValue() >= 3) {
                        many.put(r, 2);
                    }
                }
            }
        }

        // what goes on round the sides of each of the rest: across which other, how long
        var turns = new HashMap<Integer, List<Turn>>();
        var kept = new HashMap<Integer, Double>();
        var goesOn = new HashMap<Integer, Set<Integer>>();
        round(many, turns, kept, goesOn);

        // one triangle from the outside is covered once
        var once = new BitSet();
        beside.getOrDefault(outer, Map.of()).forEach((r, times) -> {
            if (times == 1 && odd[r]) {
                once.set(r);
            }
        });
        var near = new HashMap<Integer, Set<Integer>>();
        var now = new HashMap<Integer, Told>();
        var queue = new PriorityQueue<Told>(Comparator.comparingDouble((Told t) -> -t.sure)
                                                      .thenComparingInt(Told::region));
        for (var r : even) {
            if (many.containsKey(r)) {
                continue;
            }
            for (var turn : turns.getOrDefault(r, List.of())) {
                near.computeIfAbsent(turn.over, k -> new TreeSet<>()).add(r);
            }
            for (var o : through.get(r).keySet()) {
                near.computeIfAbsent(o, k -> new TreeSet<>()).add(r);
            }
            var told = weigh(r, many, turns, kept, goesOn, once);
            now.put(r, told);
            queue.add(told);
        }
        while (!queue.isEmpty()) {
            var told = queue.poll();
            if (now.get(told.region) != told) {
                continue;
            }
            var settled = new ArrayList<Integer>();
            now.remove(told.region);
            many.put(told.region, told.is);
            settled.add(told.region);
            if (told.is == 0) {
                for (var o : through.get(told.region).keySet()) {
                    if (now.remove(o) != null) {
                        many.put(o, 2);
                        settled.add(o);
                    }
                }
            }
            for (var s : settled) {
                for (var r : near.getOrDefault(s, Set.of())) {
                    if (now.containsKey(r)) {
                        var again = weigh(r, many, turns, kept, goesOn, once);
                        if (!again.equals(now.get(r))) {
                            now.put(r, again);
                            queue.add(again);
                        }
                    }
                }
            }
        }
        flush(even, through, many, out);
    }

    /** Gather, for each even region not yet decided, what goes on round its sides. */
    private void round(Map<Integer, Integer> many, Map<Integer, List<Turn>> turns, Map<Integer, Double> kept,
                       Map<Integer, Set<Integer>> goesOn) {
        var local = cells.localIndex();
        var thin = body.thin;
        orders.forEach((e, order) -> {
            var k = order.length;
            cells.budget.steps(k);
            var wedge = new int[k]; // wedge[z] is the region from the triangle at z to the next
            var any = false;
            for (var z = 0; z < k; z++) {
                var r = wedge[z] = facing(order[z], local);
                any |= r != outer && !odd[r] && !thin[r] && !many.containsKey(r);
            }
            if (!any) {
                return;
            }
            double[] a = cells.corners.at(Sides.low(sides.keyOf(e)));
            var length = Math.sqrt(Tris.distance2(a, cells.corners.at(Sides.high(sides.keyOf(e)))));
            // the regions with depth, and the triangles after each
            var deep = new ArrayList<Integer>();
            var walls = new ArrayList<Integer>();
            var lead = 0;
            for (var z = 0; z < k; z++) {
                var times = cells.mult[sides.ring(order[(z + 1) % k])];
                if (!thin[wedge[z]]) {
                    deep.add(wedge[z]);
                    walls.add(times);
                } else if (deep.isEmpty()) {
                    lead += times;
                } else {
                    walls.set(walls.size() - 1, walls.get(walls.size() - 1) + times);
                }
            }
            if (deep.isEmpty()) {
                return;
            }
            walls.set(walls.size() - 1, walls.get(walls.size() - 1) + lead);
            var n = deep.size();
            for (var z = 0; z < n; z++) {
                var r = deep.get(z);
                if (r == outer || odd[r] || many.containsKey(r)) {
                    continue;
                }
                int before = deep.get((z + n - 1) % n), after = deep.get((z + 1) % n);
                if (n == 4 && odd[deep.get((z + 2) % 4)] && odd[before] != odd[after]
                    && walls.get(z) % 2 == walls.get((z + 2) % 4) % 2
                    && walls.get((z + 1) % 4) % 2 == walls.get((z + 3) % 4) % 2
                    && walls.get(odd[before] ? z : (z + 3) % 4) % 2 == 0) {
                    goesOn.computeIfAbsent(r, y -> new TreeSet<>()).add(odd[before] ? after : before);
                }
                if (!odd[before] || !odd[after]) {
                    continue;
                }
                if (n == 4 && !odd[deep.get((z + 2) % 4)]) {
                    turns.computeIfAbsent(r, y -> new ArrayList<>())
                         .add(new Turn(deep.get((z + 2) % 4), before, after, length));
                } else if (n > 2 && (walls.get((z + 1) % n) % 2 == 0 || walls.get((z + n - 2) % n) % 2 == 0)) {
                    kept.merge(r, length, Double::sum);
                }
            }
        });
    }

    private Told weigh(int r, Map<Integer, Integer> many, Map<Integer, List<Turn>> turns, Map<Integer, Double> kept,
                       Map<Integer, Set<Integer>> goesOn, BitSet once) {
        var gap = kept.getOrDefault(r, 0.0);
        var over = 0.0;
        var apart = new HashMap<Integer, Set<Integer>>(); // regions on either hand where the outside is opposite
        var here = turns.getOrDefault(r, List.of());
        var along = goesOn.getOrDefault(r, Set.of());
        cells.budget.steps(here.size() + along.size() + 1);
        for (var turn : here) {
            if (turn.over == outer) {
                if (turn.a != turn.b) {
                    over += turn.length;
                }
                apart.computeIfAbsent(turn.a, k -> new HashSet<>()).add(turn.b);
                apart.computeIfAbsent(turn.b, k -> new HashSet<>()).add(turn.a);
            } else if (turn.a != turn.b && many.getOrDefault(turn.over, 0) == 2 && once.get(turn.a)
                       && once.get(turn.b)) {
                gap += turn.length;
            }
        }
        var lies = false;
        for (var o : along) {
            lies |= !odd[o] && many.getOrDefault(o, 2) == 2;
        }
        var none = over == 0 && gap == 0;
        var sure = none ? lies ? 0.0 : -1.0 : Math.abs(over - WEIGHT * gap);
        var is = (over > WEIGHT * gap || none && lies) && twoSided(apart) ? 2 : 0;
        return new Told(r, sure, is);
    }

    /** Whether the regions can be put in two lots with no two of one lot set apart. */
    private static boolean twoSided(Map<Integer, Set<Integer>> apart) {
        var side = new HashMap<Integer, Boolean>();
        for (var f : apart.keySet()) {
            if (side.putIfAbsent(f, true) != null) {
                continue;
            }
            var queue = new ArrayDeque<Integer>(List.of(f));
            while (!queue.isEmpty()) {
                var a = queue.poll();
                for (var b : apart.get(a)) {
                    var had = side.putIfAbsent(b, !side.get(a));
                    if (had == null) {
                        queue.add(b);
                    } else if (had.equals(side.get(a))) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /** Joined over doubled triangles, what stands against the outside in one solid is flush in it. */
    private void flush(List<Integer> even, Map<Integer, Map<Integer, Integer>> through, Map<Integer, Integer> many,
                       Set<Integer> out) {
        var up = new int[regions];
        for (var r = 0; r < regions; r++) {
            up[r] = r;
        }
        for (var r : even) {
            if (many.get(r) == 2) {
                for (var o : through.get(r).keySet()) {
                    if (o != outer && !odd[o] && many.getOrDefault(o, -1) == 2) {
                        int a = Cells.find(up, r), b = Cells.find(up, o);
                        if (a != b) {
                            up[Math.max(a, b)] = Math.min(a, b);
                        }
                    }
                }
            }
        }
        var about = new HashMap<Integer, Set<Integer>>(); // the single solids about each
        var open = new HashSet<Integer>();
        for (var r : even) {
            if (many.get(r) == 2) {
                var around = about.computeIfAbsent(Cells.find(up, r), k -> new TreeSet<>());
                for (var o : through.get(r).keySet()) {
                    if (o != outer && odd[o]) {
                        around.add(o);
                    }
                }
                if (out.contains(r)) {
                    open.add(Cells.find(up, r));
                }
            }
        }
        for (var r : even) {
            if (many.get(r) == 0) {
                body.solid[r] = false;
                continue;
            }
            var group = Cells.find(up, r);
            if (open.contains(group) && about.get(group).size() == 1) {
                body.flush[r] = true;
            }
        }
    }
}
