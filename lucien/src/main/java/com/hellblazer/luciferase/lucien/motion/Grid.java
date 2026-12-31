package com.hellblazer.luciferase.lucien.motion;

import com.hellblazer.luciferase.geometry.MortonCurve;

import java.math.BigDecimal;
import java.util.OptionalLong;
import java.util.function.LongPredicate;
import java.util.function.LongUnaryOperator;

/** Closed cubic world. The lower coordinate wins each shared face, hence the least Morton key wins. */
public record Grid(Vec3 min, double side, int depth) {
    public Grid {
        if (!Double.isFinite(side) || side <= 0 || depth < 0 || depth > 21) {
            throw new IllegalArgumentException("invalid side or Morton depth");
        }
        for (int i = 0; i < 3; i++) {
            double lo = min.axis(i);
            double hi = lo + side;
            if (!Double.isFinite(hi) || side / (1 << depth) < Math.max(Math.ulp(lo), Math.ulp(hi))) {
                throw new IllegalArgumentException("cell size below coordinate resolution");
            }
        }
    }

    public Vec3 max() {
        return min.plus(new Vec3(side, side, side));
    }

    private double face(int axis, double index) {
        return Math.fma(index, side / (1 << depth), min.axis(axis));
    }

    private int cell(double coordinate, int axis) {
        int lo = 0;
        int hi = (1 << depth) - 1;
        if (coordinate < min.axis(axis) || coordinate > face(axis, hi + 1)) {
            throw new IllegalArgumentException("point outside world");
        }
        // Compare in world coordinates. Subtracting a large offset can round a near miss onto a face.
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (coordinate <= face(axis, mid + 1)) {
                hi = mid;
            } else {
                lo = mid + 1;
            }
        }
        return lo;
    }

    public long key(Vec3 point) {
        return MortonCurve.encode(cell(point.x(), 0), cell(point.y(), 1), cell(point.z(), 2));
    }

    private int[] indices(long key) {
        if (key < 0 || key >>> (3 * depth) != 0) {
            throw new IllegalArgumentException("key outside grid");
        }
        return MortonCurve.decode(key);
    }

    public Vec3 center(long key) {
        var cell = indices(key);
        return new Vec3(face(0, cell[0] + .5), face(1, cell[1] + .5), face(2, cell[2] + .5));
    }

    public double distance(Vec3 point, long key) {
        var cell = indices(key);
        double squared = 0;
        for (int i = 0; i < 3; i++) {
            double p = point.axis(i);
            double delta = p - Math.clamp(p, face(i, cell[i]), face(i, cell[i] + 1));
            squared += delta * delta;
        }
        return Math.sqrt(squared);
    }

    /** Earliest representable change of cell. A line cannot re-enter a convex cell. */
    public OptionalLong firstExit(Leg leg, long after) {
        long current = key(leg.at(after));
        return first(after, leg.end(), t -> key(leg.at(t)) != current);
    }

    /** First later instant outside the holding cell at or beyond the margin. */
    public OptionalLong firstMargin(Leg leg, long after, long holdingKey, double margin) {
        if (margin < 0 || !Double.isFinite(margin)) {
            throw new IllegalArgumentException("invalid transfer margin");
        }
        return first(after, leg.end(), t -> {
            var p = leg.at(t);
            return key(p) != holdingKey && distance(p, holdingKey) >= margin;
        });
    }

    private static OptionalLong first(long after, long end, LongPredicate outside) {
        if (after >= end) {
            return OptionalLong.empty();
        }
        long lo = after + 1;
        if (outside.test(lo)) {
            return OptionalLong.of(lo);
        }
        if (!outside.test(end)) {
            return OptionalLong.empty();
        }
        long hi = end;
        while (hi - lo > 1) {
            long mid = lo + (hi - lo) / 2;
            if (outside.test(mid)) {
                hi = mid;
            } else {
                lo = mid;
            }
        }
        return OptionalLong.of(hi);
    }

    /** Stop at the first world face. Retain the actual hit for sweeps before the rounded deadline. */
    public Leg clip(Leg leg) {
        key(leg.origin());
        var endpoint = leg.at(leg.end());
        if (leg.stop() != null) {
            key(endpoint);
            for (int i = 0; i < 3; i++) {
                double v = leg.velocity().axis(i);
                if ((v > 0 && endpoint.axis(i) == max().axis(i)) ||
                    (v < 0 && endpoint.axis(i) == min.axis(i))) {
                    return leg;
                }
            }
            throw new IllegalArgumentException("wall stop is not on an outward world face");
        }
        double elapsed = Double.POSITIVE_INFINITY;
        int hit = -1;
        double boundary = 0;
        for (int axis = 0; axis < 3; axis++) {
            double limit = Math.clamp(endpoint.axis(axis), min.axis(axis), max().axis(axis));
            if (endpoint.axis(axis) != limit) {
                double dt = (limit - leg.origin().axis(axis)) * 1000 / leg.velocity().axis(axis);
                if (dt < elapsed) {
                    elapsed = dt;
                    hit = axis;
                    boundary = limit;
                }
            }
        }
        if (hit < 0) {
            return leg;
        }
        double time = leg.start() + elapsed;
        var point = leg.at(time);
        double[] p = new double[3];
        for (int axis = 0; axis < 3; axis++) {
            p[axis] = Math.clamp(point.axis(axis), min.axis(axis), max().axis(axis));
        }
        p[hit] = boundary;
        var stop = new Leg.Stop(time, new Vec3(p[0], p[1], p[2]));
        return new Leg(leg.origin(), leg.velocity(), leg.start(), (long) Math.ceil(time), leg.version(), leg.frame(), stop);
    }

    /** Reject any intermediate owner that would be invisible at millisecond resolution. */
    public void checkRoute(Leg leg, LongUnaryOperator owner) {
        if (leg.stop() != null) {
            clip(leg);
        }
        long t = leg.start();
        while (true) {
            var next = firstExit(leg, t);
            if (next.isEmpty()) {
                return;
            }
            t = next.getAsLong();
            checkQuantum(leg, t, owner);
        }
    }

    // The segment moves monotonically on each axis. At a simultaneous crossing, decreasing
    // axes change cell on the face itself, increasing axes immediately afterwards.
    private void checkQuantum(Leg leg, long t, LongUnaryOperator owner) {
        long first = key(leg.at(t - 1));
        long last = key(leg.at(t));
        int[] current = indices(first);
        int[] goal = indices(last);
        long initial = owner.applyAsLong(first);
        long destination = owner.applyAsLong(last);
        boolean departed = false;
        while (true) {
            Fraction earliest = null;
            int axes = 0;
            for (int i = 0; i < 3; i++) {
                if (current[i] == goal[i]) {
                    continue;
                }
                double plane = face(i, current[i] < goal[i] ? current[i] + 1 : current[i]);
                // The sampled endpoints bound which faces to visit. Their rounded
                // difference loses the crossing order, especially after a wall clip.
                var crossing = new Fraction(leg.origin().axis(i), plane, leg.velocity().axis(i));
                int order = earliest == null ? -1 : crossing.compareTo(earliest);
                if (order < 0) {
                    earliest = crossing;
                    axes = 1 << i;
                } else if (order == 0) {
                    axes |= 1 << i;
                }
            }
            if (axes == 0) {
                return;
            }
            for (int direction = -1; direction <= 1; direction += 2) {
                for (int i = 0; i < 3; i++) {
                    if ((axes & (1 << i)) != 0 && Integer.compare(goal[i], current[i]) == direction) {
                        current[i] += direction;
                    }
                }
                long region = owner.applyAsLong(MortonCurve.encode(current[0], current[1], current[2]));
                departed |= region != initial;
                if (departed && region != destination) {
                    throw new IllegalArgumentException("one millisecond skips an intermediate owner");
                }
            }
        }
    }

    // Exact products distinguish arbitrarily thin corner transits from coincident faces.
    private record Fraction(BigDecimal numerator, BigDecimal denominator) implements Comparable<Fraction> {
        Fraction(double start, double plane, double velocity) {
            this(new BigDecimal(plane).subtract(new BigDecimal(start)).abs(),
                 new BigDecimal(velocity).abs());
        }

        @Override
        public int compareTo(Fraction other) {
            return numerator.multiply(other.denominator).compareTo(other.numerator.multiply(denominator));
        }
    }
}
