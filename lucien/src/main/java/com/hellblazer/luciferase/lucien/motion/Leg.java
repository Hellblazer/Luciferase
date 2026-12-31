package com.hellblazer.luciferase.lucien.motion;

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
        if (stop != null && (!(stop.time >= start) || Math.ceil(stop.time) != end)) {
            throw new IllegalArgumentException("wall stop must be in the last quantum");
        }
    }

    public Vec3 at(long millis) {
        if (stop != null && millis >= end) {
            return stop.point;
        }
        return position(Math.clamp(millis, start, end) - start);
    }

    public Vec3 at(double millis) {
        if (stop != null && millis >= stop.time) {
            return stop.point;
        }
        return position(Math.clamp(millis, start, end) - start);
    }

    private Vec3 position(double elapsed) {
        return origin.plus(velocity.times(elapsed / 1000));
    }
}
