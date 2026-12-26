// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.cull.CullGeometry;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;

import javax.vecmath.Point3f;

/**
 * Whether a tree may hold an answer to a ray, frustum or distance query, judged without its lock: from the extent of the
 * positions written to its index, and for the queries that meet a box from whether it has ever held one. Each test may
 * say yes for a tree with no answer and never says no for a tree with one, which {@link Forest#askTrees} relies on. A
 * tree's global bounds are not used: a write through the tree's index does not grow them.
 * <p>
 * A query point an index may refuse (a negative coordinate) is left to the tree, which then refuses it as it did.
 *
 * @author hal.hildebrand
 */
final class QueryReach {

    /** How many units in the last place of the largest magnitude involved a float test of a position may be out by. */
    private static final int ROUNDING = 16;

    private QueryReach() {
    }

    /** Whether the ray may hit an entity of {@code tree}: a box, or a position within the radius a point is hit at. */
    static boolean mayMeet(TreeNode<?, ?, ?> tree, Ray3D ray) {
        var origin = ray.origin();
        if (!allowed(origin)) {
            return true;
        }
        var index = tree.getSpatialIndex().getEntityManager();
        var extent = index.positionExtent();
        if (extent == null) {
            return false; // it holds nothing
        }
        if (index.mayHaveBoundedEntities() || unbounded(extent)) {
            return true;
        }
        var scale = Math.max(magnitude(extent), magnitude(origin));
        // the hit is measured along the ray, so the rounding grows with how far the extent is
        var far = Math.max(Math.abs(extent.getMaxX() - origin.x),
                           Math.max(Math.abs(extent.getMaxY() - origin.y), Math.abs(extent.getMaxZ() - origin.z)));
        var grow = CullGeometry.POINT_HIT_RADIUS + ROUNDING * (double) Math.ulp(Math.max(scale, far));
        var direction = ray.direction();
        var span = new double[] { 0, ray.maxDistance() };
        return clip(span, origin.x, direction.x, extent.getMinX() - grow, extent.getMaxX() + grow)
        && clip(span, origin.y, direction.y, extent.getMinY() - grow, extent.getMaxY() + grow)
        && clip(span, origin.z, direction.z, extent.getMinZ() - grow, extent.getMaxZ() + grow);
    }

    /** Whether the frustum may hold an entity of {@code tree}: a box it meets, or a position in it. */
    static boolean mayMeet(TreeNode<?, ?, ?> tree, Frustum3D frustum) {
        var index = tree.getSpatialIndex().getEntityManager();
        var extent = index.positionExtent();
        if (extent == null) {
            return false;
        }
        if (index.mayHaveBoundedEntities() || unbounded(extent)) {
            return true;
        }
        for (var plane : frustum.getPlanes()) {
            // inside is the negative side: the corner with the smallest distance decides
            var a = plane.a();
            var b = plane.b();
            var c = plane.c();
            var nearest = (double) a * (a > 0 ? extent.getMinX() : extent.getMaxX())
            + (double) b * (b > 0 ? extent.getMinY() : extent.getMaxY())
            + (double) c * (c > 0 ? extent.getMinZ() : extent.getMaxZ()) + plane.d();
            var scale = (Math.abs(a) + Math.abs(b) + Math.abs(c)) * magnitude(extent) + Math.abs(plane.d());
            if (nearest > ROUNDING * (double) Math.ulp(scale)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether an entity of {@code tree} may have its position within {@code maxDistance} of {@code point}. With no limit,
     * that is every tree.
     */
    static boolean mayBeWithin(TreeNode<?, ?, ?> tree, Point3f point, float maxDistance) {
        if (!(maxDistance < Float.MAX_VALUE) || !allowed(point)) {
            return true;
        }
        var extent = tree.getSpatialIndex().getEntityManager().positionExtent();
        if (extent == null) {
            return false;
        }
        if (unbounded(extent)) {
            return true;
        }
        var x = beyond(point.x, extent.getMinX(), extent.getMaxX());
        var y = beyond(point.y, extent.getMinY(), extent.getMaxY());
        var z = beyond(point.z, extent.getMinZ(), extent.getMaxZ());
        var scale = Math.max(Math.max(magnitude(extent), magnitude(point)), Math.abs(maxDistance));
        return Math.sqrt(x * x + y * y + z * z) <= maxDistance + ROUNDING * (double) Math.ulp(scale);
    }

    /** Narrow {@code span}, a stretch of the ray, to the part between two planes across one axis. */
    private static boolean clip(double[] span, double origin, double direction, double min, double max) {
        if (direction == 0) {
            return origin >= min && origin <= max;
        }
        var first = (min - origin) / direction;
        var second = (max - origin) / direction;
        span[0] = Math.max(span[0], Math.min(first, second));
        span[1] = Math.min(span[1], Math.max(first, second));
        return span[0] <= span[1];
    }

    private static double beyond(double at, double min, double max) {
        return Math.max(0, Math.max(min - at, at - max));
    }

    private static boolean allowed(Point3f point) {
        return point.x >= 0 && point.y >= 0 && point.z >= 0;
    }

    /** Whether the extent is all of space, as it is for a manager that cannot know what it holds. */
    private static boolean unbounded(EntityBounds extent) {
        return Float.isInfinite(extent.getMinX()) || Float.isInfinite(extent.getMaxX())
        || Float.isInfinite(extent.getMinY()) || Float.isInfinite(extent.getMaxY())
        || Float.isInfinite(extent.getMinZ()) || Float.isInfinite(extent.getMaxZ());
    }

    private static float magnitude(EntityBounds box) {
        return Math.max(Math.max(Math.max(Math.abs(box.getMinX()), Math.abs(box.getMaxX())),
                                 Math.max(Math.abs(box.getMinY()), Math.abs(box.getMaxY()))),
                        Math.max(Math.abs(box.getMinZ()), Math.abs(box.getMaxZ())));
    }

    private static float magnitude(Point3f point) {
        return Math.max(Math.abs(point.x), Math.max(Math.abs(point.y), Math.abs(point.z)));
    }
}
