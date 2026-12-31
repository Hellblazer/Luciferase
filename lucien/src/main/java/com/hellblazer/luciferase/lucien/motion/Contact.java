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
    private static final Vec3 ZERO = new Vec3(0, 0, 0);

    public static boolean separated(Leg a, Leg b, long time, double radius) {
        return quadratic(a.at(time), b.at(time), ZERO, ZERO, radius).c.signum() > 0;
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
        double lo = start;
        do {
            // A fractional wall stop changes the relative velocity inside the last quantum.
            double hi = Math.min(nextStop(observer, lo, end), nextStop(target, lo, end));
            var q = quadratic(observer.at(lo), target.at(lo), velocity(observer, lo), velocity(target, lo), radius);
            if (armed || q.c.signum() > 0) {
                var entry = q.entry(hi - lo);
                if (entry != null) {
                    double time = Math.min(hi, lo + entry.doubleValue());
                    long due = (long) Math.ceil(time);
                    // A root a fraction of an ulp after an integer may round onto that integer.
                    if (q.c.signum() > 0 && !q.reached(new BigDecimal(due).subtract(new BigDecimal(lo)))) {
                        due++;
                    }
                    return Optional.of(new Contact(interactionId, observer, target, time, due,
                                                   observer.at(time), target.at(time)));
                }
            }
            lo = hi;
        } while (lo < end);
        return Optional.empty();
    }

    private static long expiry(Leg leg, long start) {
        var v = leg.velocity();
        return leg.end() <= start || (v.x() == 0 && v.y() == 0 && v.z() == 0) ? Long.MAX_VALUE : leg.end();
    }

    private static double nextStop(Leg leg, double lo, long end) {
        return leg.stop() != null && leg.stop().time() > lo ? Math.min(leg.stop().time(), end) : end;
    }

    private static Vec3 velocity(Leg leg, double time) {
        return time >= leg.end() || (leg.stop() != null && time >= leg.stop().time()) ? ZERO : leg.velocity();
    }

    // |1000*(p1-p2) + t*(v1-v2)|² - (1000*r)² = a*t² + 2*b*t + c, with t in ms.
    // Keep the input doubles exact until the square root. Even a one-ulp miss is not a tangent.
    private static Quadratic quadratic(Vec3 p1, Vec3 p2, Vec3 v1, Vec3 v2, double radius) {
        if (!Double.isFinite(radius) || radius < 0) {
            throw new IllegalArgumentException("invalid contact radius");
        }
        var a = BigDecimal.ZERO;
        var b = BigDecimal.ZERO;
        var c = new BigDecimal(radius).movePointRight(3).pow(2).negate();
        for (int i = 0; i < 3; i++) {
            var p = new BigDecimal(p1.axis(i)).subtract(new BigDecimal(p2.axis(i))).movePointRight(3);
            var v = new BigDecimal(v1.axis(i)).subtract(new BigDecimal(v2.axis(i)));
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

        BigDecimal entry(double duration) {
            if (c.signum() <= 0) {
                return BigDecimal.ZERO;
            }
            if (b.signum() >= 0 || !reached(new BigDecimal(duration))) {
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
