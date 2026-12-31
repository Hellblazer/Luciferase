package com.hellblazer.luciferase.lucien.motion;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.Optional;

/**
 * Immutable evidence from the view in effect during the sweep. The observer and target
 * retain both versions and frames. The physical time and points precede or equal delivery.
 */
public record Contact(long interactionId, Leg observer, Leg target, double time, long due, Vec3 point,
                      Vec3 targetPoint) {
    public Contact {
        requireCommonFrame(observer, target);
    }

    private static void requireCommonFrame(Leg a, Leg b) {
        if (!a.frame().equals(b.frame())) {
            throw new IllegalArgumentException("contact requires a common frame path");
        }
    }

    public static boolean separated(Leg a, Leg b, long time, double radius) {
        return quadratic(a, b, BigDecimal.valueOf(time), radius).c.signum() > 0;
    }

    /**
     * Predict through the next moving leg expiry. A stopped leg stays put until replaced.
     * Pass armed=true on establishment. Once delivered, a continuous overlap is silent
     * until the pair separates, including separation before a subsequent turn.
     */
    public static Optional<Contact> predict(long interactionId, Leg observer, Leg target, long from,
                                            double radius, boolean armed) {
        long start = Math.max(from, Math.max(observer.start(), target.start()));
        long end = Math.min(expiry(observer, start), expiry(target, start));
        if (end == Long.MAX_VALUE) {
            end = start;
        }
        var lo = BigDecimal.valueOf(start);
        var limit = BigDecimal.valueOf(end);
        do {
            // A fractional wall stop changes the relative velocity inside the last quantum.
            var hi = nextStop(observer, lo, limit).min(nextStop(target, lo, limit));
            var q = quadratic(observer, target, lo, radius);
            if (armed || q.c.signum() > 0) {
                var entry = q.entry(hi.subtract(lo));
                if (entry != null) {
                    var instant = lo.add(entry).min(hi);
                    double time = instant.doubleValue();
                    long due = instant.longValue();
                    var offset = BigDecimal.valueOf(due).subtract(lo);
                    // For roots next to an integer, decide the deadline from the exact polynomial.
                    if (offset.signum() < 0 || (q.c.signum() > 0 && !q.reached(offset))) {
                        due++;
                    }
                    return Optional.of(new Contact(interactionId, observer, target, time, due,
                                                   position(observer, instant), position(target, instant)));
                }
            }
            lo = hi;
        } while (lo.compareTo(limit) < 0);
        return Optional.empty();
    }

    private static long expiry(Leg leg, long start) {
        var v = leg.velocity();
        return leg.end() <= start || (v.x() == 0 && v.y() == 0 && v.z() == 0) ? Long.MAX_VALUE : leg.end();
    }

    private static BigDecimal nextStop(Leg leg, BigDecimal lo, BigDecimal end) {
        if (leg.stop() == null) {
            return end;
        }
        var stop = leg.stopInstant();
        return stop.compareTo(lo) > 0 ? stop.min(end) : end;
    }

    private static boolean stopped(Leg leg, BigDecimal time) {
        return time.compareTo(BigDecimal.valueOf(leg.end())) >= 0
            || (leg.stop() != null && time.compareTo(leg.stopInstant()) >= 0);
    }

    private static Vec3 position(Leg leg, BigDecimal time) {
        return new Vec3(scaledPosition(leg, 0, time).movePointLeft(3).doubleValue(),
                        scaledPosition(leg, 1, time).movePointLeft(3).doubleValue(),
                        scaledPosition(leg, 2, time).movePointLeft(3).doubleValue());
    }

    // Keep positions scaled by 1000. Rounding a non-integral restart position can move
    // the first root past a closed endpoint even when it is exactly on that endpoint.
    private static BigDecimal scaledPosition(Leg leg, int axis, BigDecimal time) {
        if (leg.stop() != null && stopped(leg, time)) {
            return new BigDecimal(leg.stop().point().axis(axis)).movePointRight(3);
        }
        var start = BigDecimal.valueOf(leg.start());
        var elapsed = time.max(start).min(BigDecimal.valueOf(leg.end())).subtract(start);
        return new BigDecimal(leg.origin().axis(axis)).movePointRight(3)
                .add(new BigDecimal(leg.velocity().axis(axis)).multiply(elapsed));
    }

    // |1000*(p1-p2) + t*(v1-v2)|² - (1000*r)² = a*t² + 2*b*t + c, with t in ms.
    // Keep the input doubles exact until the square root. Even a one-ulp miss is not a tangent.
    private static Quadratic quadratic(Leg first, Leg second, BigDecimal time, double radius) {
        requireCommonFrame(first, second);
        if (!Double.isFinite(radius) || radius < 0) {
            throw new IllegalArgumentException("invalid contact radius");
        }
        var a = BigDecimal.ZERO;
        var b = BigDecimal.ZERO;
        var c = new BigDecimal(radius).movePointRight(3).pow(2).negate();
        boolean firstStopped = stopped(first, time);
        boolean secondStopped = stopped(second, time);
        for (int i = 0; i < 3; i++) {
            var p = scaledPosition(first, i, time).subtract(scaledPosition(second, i, time));
            var v1 = firstStopped ? BigDecimal.ZERO : new BigDecimal(first.velocity().axis(i));
            var v2 = secondStopped ? BigDecimal.ZERO : new BigDecimal(second.velocity().axis(i));
            var v = v1.subtract(v2);
            a = a.add(v.multiply(v));
            b = b.add(p.multiply(v));
            c = c.add(p.multiply(p));
        }
        return new Quadratic(a, b, c);
    }

    private record Quadratic(BigDecimal a, BigDecimal b, BigDecimal c) {
        // Given real roots ahead, we have reached entry if inside or already past closest approach.
        boolean reached(BigDecimal t) {
            var slope = a.multiply(t).add(b);
            return slope.signum() >= 0 || slope.add(b).multiply(t).add(c).signum() <= 0;
        }

        BigDecimal entry(BigDecimal duration) {
            if (c.signum() <= 0) {
                return BigDecimal.ZERO;
            }
            if (b.signum() >= 0 || !reached(duration)) {
                return null;
            }
            var discriminant = b.multiply(b).subtract(a.multiply(c));
            if (discriminant.signum() < 0) {
                return null;
            }
            // Rationalized smaller root avoids cancellation for an almost touching pair.
            var denominator = discriminant.sqrt(MathContext.DECIMAL128).subtract(b);
            return c.divide(denominator, MathContext.DECIMAL128);
        }
    }
}
