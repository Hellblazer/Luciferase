// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.Ray3D;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3d;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Capsules at the edges of what a capsule is: a segment of next to no length or of none, and parts that are not finite.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class CapsuleDegenerateTest {

    private static Vector3f direction(Random random) {
        var direction = new Vector3f();
        do {
            direction.set(2 * random.nextFloat() - 1, 2 * random.nextFloat() - 1, 2 * random.nextFloat() - 1);
        } while (direction.lengthSquared() > 1 || direction.lengthSquared() < 0.01f);
        direction.normalize();
        return direction;
    }

    /** The vector from the nearest point of the segment to the point, worked out in doubles. */
    private static Vector3d fromSegment(Point3f point, Point3f a, Point3f b) {
        var along = new Vector3d(b.x - (double) a.x, b.y - (double) a.y, b.z - (double) a.z);
        var off = new Vector3d(point.x - (double) a.x, point.y - (double) a.y, point.z - (double) a.z);
        var t = along.lengthSquared() == 0 ? 0 : Math.max(0, Math.min(1, off.dot(along) / along.lengthSquared()));
        off.scaleAdd(-t, along, off);
        return off;
    }

    /** The answer for a pair of which the first is the capsule: that deep, and that way from it to the other. */
    private static void check(List<String> wrong, String what, CollisionShape capsule, CollisionShape other,
                              double depth, Vector3f way) {
        for (var swapped : new boolean[] { false, true }) {
            var result = swapped ? other.collidesWith(capsule) : capsule.collidesWith(other);
            var expected = new Vector3f(way);
            if (swapped) {
                expected.negate();
            }
            if (!result.collides || !(Math.abs(result.penetrationDepth - depth) <= 1e-5)
                || !result.normalFromFirst().epsilonEquals(expected, 1e-4f)) {
                wrong.add(what + (swapped ? ", swapped: " : ": ") + (result.collides ? "deep "
                + result.penetrationDepth + " toward " + result.normalFromFirst() : "no hit") + ", not " + depth
                          + " toward " + expected);
            }
        }
    }

    /**
     * A capsule a thousandth long, or less, is the same swept ball as a longer one: how deep a sphere or a capsule is in
     * it, and which way, follow its segment on either side of that length, and so does the normal where a ray meets it.
     */
    @Test
    void aVeryShortCapsuleIsMetWhereItsSegmentIs() {
        var random = new Random(41);
        var wrong = new ArrayList<String>();
        for (var length : new float[] { 1e-5f, 5e-4f, 9.9e-4f, 1.01e-3f, 2e-3f }) {
            for (var i = 0; i < 40; i++) {
                var half = direction(random);
                half.scale(length / 2);
                var a = new Point3f(half);
                a.negate();
                var b = new Point3f(half);
                var capsule = new CapsuleShape(a, b, 1);

                var toward = direction(random);
                var centre = new Point3f(toward);
                centre.scale(1.5f);
                var off = fromSegment(centre, a, b);
                var depth = 2 - off.length();
                off.normalize();
                check(wrong, "sphere, length " + length, capsule, new SphereShape(centre, 1), depth, new Vector3f(off));

                // a second capsule that starts there and runs straight on, so that its near end is its nearest point
                var far = new Point3f(toward);
                far.scale(3);
                check(wrong, "capsule, length " + length, capsule, new CapsuleShape(centre, far, 1), depth,
                      new Vector3f(off));

                // a ray at the side, through the point the capsule is centred on
                var across = new Vector3f();
                across.cross(half, direction(random));
                across.normalize();
                var origin = new Point3f(across);
                origin.scale(5);
                var inward = new Vector3f(across);
                inward.negate();
                var hit = capsule.intersectRay(new Ray3D(origin, inward, 10));
                var normal = new Vector3f(fromSegment(hit.intersectionPoint, a, b));
                normal.normalize();
                if (!hit.normal.epsilonEquals(normal, 1e-5f)) {
                    wrong.add("ray, length " + length + ": " + hit.normal + " not " + normal);
                }
            }
        }
        assertEquals(0, wrong.size(),
                     () -> wrong.size() + "\n" + String.join("\n", wrong.subList(0, Math.min(5, wrong.size()))));
    }

    /**
     * A capsule of no length answers spheres and capsules as a sphere of its radius at its centre does, and where the
     * centres coincide, or it sits on another capsule's axis, its answer is still a direction, across that axis.
     */
    @Test
    void aCapsuleOfNoLengthIsMetAsASphereByRoundShapes() {
        var random = new Random(43);
        var wrong = new ArrayList<String>();
        var centre = new Point3f(3, -2, 5);
        var ball = new CapsuleShape(centre, centre, 1);
        var sphere = new SphereShape(centre, 1);
        var hits = 0;
        for (var i = 0; i < 200; i++) {
            var at = direction(random);
            at.scale(0.2f + 2 * random.nextFloat());
            var from = new Point3f(at);
            from.add(centre);
            var run = direction(random);
            run.scale(2);
            var to = new Point3f(from);
            to.add(run);
            for (var other : new CollisionShape[] { new SphereShape(from, 1), new CapsuleShape(from, to, 1),
                                                    new CapsuleShape(to, from, 1), new CapsuleShape(from, from, 1) }) {
                var expected = sphere.collidesWith(other);
                if (!expected.collides) {
                    if (ball.collidesWith(other).collides || other.collidesWith(ball).collides) {
                        wrong.add("case " + i + ": the capsule hits what the sphere misses");
                    }
                    continue;
                }
                hits++;
                check(wrong, "case " + i + " " + other.getClass().getSimpleName(), ball, other,
                      expected.penetrationDepth, expected.normalFromFirst());
            }
        }

        var through = new CapsuleShape(new Point3f(1, -2, 5), new Point3f(5, -2, 5), 1);
        for (var other : new CollisionShape[] { sphere, ball, through }) {
            for (var result : List.of(ball.collidesWith(other), other.collidesWith(ball))) {
                var way = result.normalFromFirst();
                if (!result.collides || result.penetrationDepth != 2 || !(Math.abs(way.length() - 1) <= 1e-5f)
                    || other == through && !(Math.abs(way.x) <= 1e-5f)) {
                    wrong.add("centred on " + other.getClass().getSimpleName() + ": " + result.penetrationDepth
                              + " toward " + way);
                }
            }
        }
        assertEquals(0, wrong.size(),
                     () -> wrong.size() + "\n" + String.join("\n", wrong.subList(0, Math.min(5, wrong.size()))));
        assertTrue(hits > 200, "hits " + hits);
    }

    /** As a hull refuses points that are not finite, a capsule refuses ends, a height or a radius that are not. */
    @Test
    void aCapsuleWithAPartThatIsNotFiniteIsRefused() {
        var good = new Point3f(1, 2, 3);
        for (var bad : new float[] { Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY }) {
            for (var point : new Point3f[] { new Point3f(bad, 2, 3), new Point3f(1, bad, 3), new Point3f(1, 2, bad) }) {
                assertThrows(IllegalArgumentException.class, () -> new CapsuleShape(point, good, 1), point::toString);
                assertThrows(IllegalArgumentException.class, () -> new CapsuleShape(good, point, 1), point::toString);
                assertThrows(IllegalArgumentException.class, () -> new CapsuleShape(point, 2, 1), point::toString);
            }
            assertThrows(IllegalArgumentException.class, () -> new CapsuleShape(good, good, bad), "radius " + bad);
            assertThrows(IllegalArgumentException.class, () -> new CapsuleShape(good, bad, 1), "height " + bad);
            assertThrows(IllegalArgumentException.class, () -> new CapsuleShape(good, 2, bad), "radius " + bad);
        }
    }
}
