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

    /** Stop at the first outward face, including a hit hidden by rounding the endpoint. */
    public Leg clip(Leg leg) {
        var hit = firstWall(leg);
        if (hit == null) {
            return leg;
        }
        var stop = hit.stop(leg.origin(), leg.velocity(), leg.start());
        return new Leg(leg.origin(), leg.velocity(), leg.start(), leg.start() + hit.ceil(), leg.version(),
                       leg.frame(), stop);
    }

    private Leg.Crossing firstWall(Leg leg) {
        key(leg.origin());
        var duration = Leg.Crossing.duration(leg.end() - leg.start());
        Leg.Crossing first = null;
        for (int i = 0; i < 3; i++) {
            double speed = leg.velocity().axis(i);
            if (speed == 0) {
                continue;
            }
            double face = speed > 0 ? max().axis(i) : min.axis(i);
            var hit = new Leg.Crossing(leg.origin().axis(i), face, speed);
            if (hit.compareTo(duration) <= 0 && (first == null || hit.compareTo(first) < 0)) {
                first = hit;
            }
        }
        if (leg.stop() != null && (first == null || first.ceil() != leg.end() - leg.start() ||
            !first.stop(leg.origin(), leg.velocity(), leg.start()).equals(leg.stop()))) {
            throw new IllegalArgumentException("stop does not match first outward world face");
        }
        return first;
    }

    /** Walk the physical segment face by face and check that each owner is visible on the simulation clock. */
    public void checkRoute(Leg leg, LongUnaryOperator owner) {
        var duration = Leg.Crossing.duration(leg.end() - leg.start());
        var wall = firstWall(leg);
        if (leg.stop() == null && wall != null && wall.compareTo(duration) < 0) {
            throw new IllegalArgumentException("clip leg before checking route");
        }
        var limit = wall == null ? duration : wall;
        long initial = key(leg.origin());
        int[] cell = indices(initial);
        long region = owner.applyAsLong(initial);
        long visible = leg.start();
        while (true) {
            Leg.Crossing earliest = null;
            int axes = 0;
            for (int i = 0; i < 3; i++) {
                double speed = leg.velocity().axis(i);
                if (speed == 0) {
                    continue;
                }
                int next = speed > 0 ? cell[i] + 1 : cell[i];
                if (next == 0 || next == (1 << depth)) {
                    continue;
                }
                var crossing = new Leg.Crossing(leg.origin().axis(i), face(i, next), speed);
                int order = crossing.compareTo(limit);
                // Lower coordinates own the face. A positive step needs travel beyond it.
                if (order > 0 || (order == 0 && speed > 0)) {
                    continue;
                }
                int rank = earliest == null ? -1 : crossing.compareTo(earliest);
                if (rank < 0) {
                    earliest = crossing;
                    axes = 1 << i;
                } else if (rank == 0) {
                    axes |= 1 << i;
                }
            }
            if (earliest == null) {
                if (owner.applyAsLong(key(leg.at(leg.end()))) != region) {
                    throw new IllegalArgumentException("rounded endpoint changes owner");
                }
                return;
            }
            // Resolve all axes entering on the face together, then all entering just after.
            for (int direction = -1; direction <= 1; direction += 2) {
                for (int i = 0; i < 3; i++) {
                    if ((axes & (1 << i)) != 0 && Math.signum(leg.velocity().axis(i)) == direction) {
                        cell[i] += direction;
                    }
                }
                long next = owner.applyAsLong(MortonCurve.encode(cell[0], cell[1], cell[2]));
                if (next != region) {
                    long due = leg.start() + (direction < 0 ? earliest.ceil() : earliest.floor() + 1);
                    if (due <= visible || owner.applyAsLong(key(leg.at(due))) != next) {
                        throw new IllegalArgumentException("one millisecond skips an intermediate owner");
                    }
                    region = next;
                    visible = due;
                }
            }
        }
    }
}
