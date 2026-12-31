package com.hellblazer.luciferase.lucien.motion;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.List;
import java.util.Objects;

/**
 * Linear motion in units per second. Deadlines are absolute simulation milliseconds.
 * A wall can stop the body a fraction of a millisecond before its leg-end event.
 */
public record Leg(Vec3 origin, Vec3 velocity, long start, long end, long version, List<Long> frame, Stop stop) {
    public record Stop(double time, Vec3 point) {
        public Stop {
            Objects.requireNonNull(point);
        }
    }

    public Leg(Vec3 origin, Vec3 velocity, long start, long end, long version, List<Long> frame) {
        this(origin, velocity, start, end, version, frame, null);
    }

    public Leg {
        Objects.requireNonNull(origin);
        Objects.requireNonNull(velocity);
        frame = List.copyOf(frame);
        if (start < 0 || start > end) {
            throw new IllegalArgumentException("invalid leg interval");
        }
        if (stop != null) {
            validateStop(origin, velocity, start, end, stop);
        }
    }

    // A stop must be the projection onto a plane through one of its coordinates.
    // Grid.clip additionally checks that plane against the first outward world face.
    private static Crossing validateStop(Vec3 origin, Vec3 velocity, long start, long end, Stop stop) {
        for (int i = 0; i < 3; i++) {
            double v = velocity.axis(i);
            double plane = stop.point.axis(i);
            if (v == 0 || (v > 0 ? plane < origin.axis(i) : plane > origin.axis(i))) {
                continue;
            }
            var hit = new Crossing(origin.axis(i), plane, v);
            if (hit.compareTo(Crossing.duration(end - start)) <= 0 && hit.ceil() == end - start
                && hit.stop(origin, velocity, start).equals(stop)) {
                return hit;
            }
        }
        throw new IllegalArgumentException("wall stop off trajectory");
    }

    BigDecimal stopInstant() {
        return validateStop(origin, velocity, start, end, stop).instant(start);
    }

    /** Non-negative elapsed milliseconds as a ratio. Delay division until materializing a coordinate or time. */
    record Crossing(BigDecimal numerator, BigDecimal denominator) implements Comparable<Crossing> {
        Crossing(double origin, double plane, double velocity) {
            this(new BigDecimal(plane).subtract(new BigDecimal(origin)).abs().movePointRight(3),
                 new BigDecimal(velocity).abs());
        }

        static Crossing duration(long millis) {
            return new Crossing(BigDecimal.valueOf(millis), BigDecimal.ONE);
        }

        @Override
        public int compareTo(Crossing other) {
            return numerator.multiply(other.denominator).compareTo(other.numerator.multiply(denominator));
        }

        long ceil() {
            return numerator.divide(denominator, 0, RoundingMode.CEILING).longValueExact();
        }

        long floor() {
            return numerator.divide(denominator, 0, RoundingMode.FLOOR).longValueExact();
        }

        BigDecimal instant(long start) {
            return BigDecimal.valueOf(start).add(numerator.divide(denominator, MathContext.DECIMAL128));
        }

        Stop stop(Vec3 origin, Vec3 velocity, long start) {
            var divisor = denominator.movePointRight(3);
            var point = new double[3];
            for (int i = 0; i < 3; i++) {
                var position = new BigDecimal(origin.axis(i)).multiply(divisor)
                        .add(new BigDecimal(velocity.axis(i)).multiply(numerator));
                point[i] = position.divide(divisor, MathContext.DECIMAL128).doubleValue();
            }
            return new Stop(instant(start).doubleValue(), new Vec3(point[0], point[1], point[2]));
        }
    }

    public Vec3 at(long millis) {
        if (stop != null && millis >= end) {
            return stop.point;
        }
        return position(Math.clamp(millis, start, end) - start);
    }

    public Vec3 at(double millis) {
        if (stop != null && (millis > stop.time || (millis == stop.time &&
            new BigDecimal(millis).compareTo(stopInstant()) >= 0))) {
            return stop.point;
        }
        return position(Math.clamp(millis, start, end) - start);
    }

    private Vec3 position(double elapsed) {
        return origin.plus(velocity.times(elapsed / 1000));
    }
}
