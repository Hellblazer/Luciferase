package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;

/**
 * Represents a 3D camera frustum defined by six planes Used for frustum culling operations in 3D graphics All
 * coordinate operations are constrained to positive values only
 *
 * @author hal.hildebrand
 */
public class Frustum3D {

    public final Plane3D nearPlane;
    public final Plane3D farPlane;
    public final Plane3D leftPlane;
    public final Plane3D rightPlane;
    public final Plane3D topPlane;
    public final Plane3D bottomPlane;

    /**
     * Create a frustum from six planes
     *
     * @param nearPlane   near clipping plane
     * @param farPlane    far clipping plane
     * @param leftPlane   left clipping plane
     * @param rightPlane  right clipping plane
     * @param topPlane    top clipping plane
     * @param bottomPlane bottom clipping plane
     */
    public Frustum3D(Plane3D nearPlane, Plane3D farPlane, Plane3D leftPlane, Plane3D rightPlane, Plane3D topPlane,
                     Plane3D bottomPlane) {
        this.nearPlane = nearPlane;
        this.farPlane = farPlane;
        this.leftPlane = leftPlane;
        this.rightPlane = rightPlane;
        this.topPlane = topPlane;
        this.bottomPlane = bottomPlane;
    }

    /**
     * Create an orthographic frustum from parameters. The camera position and {@code lookAt} may have any sign; the
     * four window boundaries may not be negative.
     * <p>
     * For a camera looking exactly along z, either way, with its up vector along y, either way, {@code left} and
     * {@code right} are world x coordinates and {@code bottom} and {@code top} world y coordinates, at every depth.
     * <p>
     * A camera tilted or rolled by less than about 8 degrees from that keeps the rule only at the reference depth, z0:
     * the world z of the centre of the near plane. The side planes pass through (left, (bottom + top) / 2, z0),
     * (right, (bottom + top) / 2, z0), ((left + right) / 2, bottom, z0) and ((left + right) / 2, top, z0), each
     * perpendicular to the camera's right or up axis. Away from those points the bound drifts from the world value by
     * the tangent of the tilt for each unit of depth, and by that of the roll for each unit across the window.
     * <p>
     * For any other camera the window is {@code right - left} wide and {@code top - bottom} high, centred where the
     * point ((left + right) / 2, (bottom + top) / 2, camera z) projects onto the camera's right and up axes. An up
     * vector along the view direction leaves the roll open, and one is chosen.
     *
     * @param cameraPosition camera position
     * @param lookAt         target point to look at, not the camera position
     * @param up             up vector (will be normalized)
     * @param left           left boundary (not negative)
     * @param right          right boundary (must be > left)
     * @param bottom         bottom boundary (not negative)
     * @param top            top boundary (must be > bottom)
     * @param nearDistance   distance to near plane (positive)
     * @param farDistance    distance to far plane (positive, must be > near)
     * @return the orthographic frustum
     * @throws IllegalArgumentException if the parameters are invalid or {@code lookAt} is the camera position
     */
    public static Frustum3D createOrthographic(Point3f cameraPosition, Point3f lookAt, Vector3f up, float left,
                                               float right, float bottom, float top, float nearDistance,
                                               float farDistance) {
        // Camera position and lookAt can be negative as per documentation
        // "Ray origins can be negative in 3D space - only entities in the spatial index must have positive coordinates"

        if (left < 0 || right < 0 || bottom < 0 || top < 0) {
            throw new IllegalArgumentException("All frustum boundaries must be positive");
        }
        if (right <= left) {
            throw new IllegalArgumentException("Right boundary must be greater than left");
        }
        if (top <= bottom) {
            throw new IllegalArgumentException("Top boundary must be greater than bottom");
        }
        if (nearDistance <= 0 || farDistance <= 0) {
            throw new IllegalArgumentException("Near and far distances must be positive");
        }
        if (farDistance <= nearDistance) {
            throw new IllegalArgumentException("Far distance must be greater than near distance");
        }

        // Calculate camera coordinate system
        Vector3f forward = viewDirection(cameraPosition, lookAt);
        Vector3f rightVec = rightAxis(forward, up);

        // Recalculate up to ensure orthogonality
        Vector3f actualUp = new Vector3f();
        actualUp.cross(rightVec, forward);
        actualUp.normalize();

        // Calculate frustum corners
        Point3f nearCenter = new Point3f(cameraPosition.x + forward.x * nearDistance,
                                         cameraPosition.y + forward.y * nearDistance,
                                         cameraPosition.z + forward.z * nearDistance);

        Point3f farCenter = new Point3f(cameraPosition.x + forward.x * farDistance,
                                        cameraPosition.y + forward.y * farDistance,
                                        cameraPosition.z + forward.z * farDistance);

        // Inside is the negative side of every plane, so every normal points out of the volume
        Vector3f nearNormal = new Vector3f(-forward.x, -forward.y, -forward.z);
        Vector3f farNormal = new Vector3f(forward);
        Plane3D nearPlane = Plane3D.fromPointAndNormal(nearCenter, nearNormal);
        Plane3D farPlane = Plane3D.fromPointAndNormal(farCenter, farNormal);

        Point3f leftPoint, rightPoint, bottomPoint, topPoint;

        // Check if camera is roughly axis-aligned (looking along +Z or -Z with Y up)
        float dotZPos = forward.dot(new Vector3f(0, 0, 1));
        float dotZNeg = forward.dot(new Vector3f(0, 0, -1));
        float dotY = Math.abs(actualUp.dot(new Vector3f(0, 1, 0)));

        var worldWindow = (Math.abs(dotZPos) > 0.99f || Math.abs(dotZNeg) > 0.99f) && dotY > 0.99f;

        if (worldWindow) {
            // Camera is axis-aligned, use world coordinates directly
            leftPoint = new Point3f(left, (bottom + top) / 2.0f, nearCenter.z);
            rightPoint = new Point3f(right, (bottom + top) / 2.0f, nearCenter.z);
            bottomPoint = new Point3f((left + right) / 2.0f, bottom, nearCenter.z);
            topPoint = new Point3f((left + right) / 2.0f, top, nearCenter.z);
        } else {
            // General case: transform boundaries to camera space
            // This is more complex and would require full transformation
            // For now, use the offset approach
            float halfWidth = (right - left) / 2.0f;
            float halfHeight = (top - bottom) / 2.0f;
            float centerX = (left + right) / 2.0f;
            float centerY = (bottom + top) / 2.0f;

            // Calculate offsets from camera position to boundary center
            Vector3f toCenter = new Vector3f(centerX - cameraPosition.x, centerY - cameraPosition.y, 0);

            float rightOffset = toCenter.dot(rightVec);
            float upOffset = toCenter.dot(actualUp);

            leftPoint = new Point3f(nearCenter.x + rightVec.x * (rightOffset - halfWidth),
                                    nearCenter.y + rightVec.y * (rightOffset - halfWidth),
                                    nearCenter.z + rightVec.z * (rightOffset - halfWidth));

            rightPoint = new Point3f(nearCenter.x + rightVec.x * (rightOffset + halfWidth),
                                     nearCenter.y + rightVec.y * (rightOffset + halfWidth),
                                     nearCenter.z + rightVec.z * (rightOffset + halfWidth));

            bottomPoint = new Point3f(nearCenter.x + actualUp.x * (upOffset - halfHeight),
                                      nearCenter.y + actualUp.y * (upOffset - halfHeight),
                                      nearCenter.z + actualUp.z * (upOffset - halfHeight));

            topPoint = new Point3f(nearCenter.x + actualUp.x * (upOffset + halfHeight),
                                   nearCenter.y + actualUp.y * (upOffset + halfHeight),
                                   nearCenter.z + actualUp.z * (upOffset + halfHeight));
        }

        // The right and top planes face up their axis and the left and bottom ones down it. A world window has its
        // right at the greater x and its top at the greater y, whichever way the camera's axes run along those.
        var rightSign = worldWindow ? Math.signum(rightVec.x) : 1f;
        var upSign = worldWindow ? Math.signum(actualUp.y) : 1f;
        var rightNormal = new Vector3f(rightVec);
        rightNormal.scale(rightSign);
        var leftNormal = new Vector3f(rightVec);
        leftNormal.scale(-rightSign);
        var topNormal = new Vector3f(actualUp);
        topNormal.scale(upSign);
        var bottomNormal = new Vector3f(actualUp);
        bottomNormal.scale(-upSign);

        Plane3D leftPlane = Plane3D.fromPointAndNormal(leftPoint, leftNormal);
        Plane3D rightPlane = Plane3D.fromPointAndNormal(rightPoint, rightNormal);
        Plane3D topPlane = Plane3D.fromPointAndNormal(topPoint, topNormal);
        Plane3D bottomPlane = Plane3D.fromPointAndNormal(bottomPoint, bottomNormal);

        return new Frustum3D(nearPlane, farPlane, leftPlane, rightPlane, topPlane, bottomPlane);
    }

    /**
     * Create a perspective frustum from camera parameters. The camera position and {@code lookAt} may have any sign.
     *
     * @param cameraPosition camera position
     * @param lookAt         target point to look at, not the camera position
     * @param up             up vector (will be normalized)
     * @param fovy           field of view in Y direction (radians, between 0 and pi)
     * @param aspectRatio    width/height ratio (positive)
     * @param nearDistance   distance to near plane (positive)
     * @param farDistance    distance to far plane (positive)
     * @return the perspective frustum
     * @throws IllegalArgumentException if the parameters are invalid or {@code lookAt} is the camera position
     */
    public static Frustum3D createPerspective(Point3f cameraPosition, Point3f lookAt, Vector3f up, float fovy,
                                              float aspectRatio, float nearDistance, float farDistance) {
        // Camera position and lookAt can be negative as per documentation
        // "Ray origins can be negative in 3D space - only entities in the spatial index must have positive coordinates"

        if (nearDistance <= 0 || farDistance <= 0) {
            throw new IllegalArgumentException("Near and far distances must be positive");
        }
        if (farDistance <= nearDistance) {
            throw new IllegalArgumentException("Far distance must be greater than near distance");
        }
        if (fovy <= 0 || fovy >= Math.PI) {
            throw new IllegalArgumentException("Field of view must be between 0 and π radians");
        }
        if (aspectRatio <= 0) {
            throw new IllegalArgumentException("Aspect ratio must be positive");
        }

        // Calculate camera coordinate system
        Vector3f forward = viewDirection(cameraPosition, lookAt);
        Vector3f right = rightAxis(forward, up);

        // Recalculate up to ensure orthogonality
        Vector3f actualUp = new Vector3f();
        actualUp.cross(right, forward);
        actualUp.normalize();

        // Calculate plane positions
        Point3f nearCenter = new Point3f(cameraPosition.x + forward.x * nearDistance,
                                         cameraPosition.y + forward.y * nearDistance,
                                         cameraPosition.z + forward.z * nearDistance);

        Point3f farCenter = new Point3f(cameraPosition.x + forward.x * farDistance,
                                        cameraPosition.y + forward.y * farDistance,
                                        cameraPosition.z + forward.z * farDistance);

        // Create the six planes
        // Near and far planes, facing out of the volume
        Vector3f nearNormal = new Vector3f(-forward.x, -forward.y, -forward.z);
        Vector3f farNormal = new Vector3f(forward);

        Plane3D nearPlane = Plane3D.fromPointAndNormal(nearCenter, nearNormal);
        Plane3D farPlane = Plane3D.fromPointAndNormal(farCenter, farNormal);

        // Side planes. Each passes through the camera; its outward normal comes from the camera axes and the tangent
        // of the half field of view, so it does not depend on the near distance (three points on the near plane's edges
        // are nearly one line when the near distance is a tiny fraction of the scene, and the plane from them is lost).
        // A point p inside has right.d >= -tanW * forward.d for d = p - camera, and so on: the outward normals are
        // -(right + tanW forward), right - tanW forward, up - tanH forward and -(up + tanH forward).
        float tanH = (float) Math.tan(fovy / 2.0f);
        float tanW = tanH * aspectRatio;

        Plane3D leftPlane = sidePlane(cameraPosition, right, forward, -1f, -tanW);
        Plane3D rightPlane = sidePlane(cameraPosition, right, forward, 1f, -tanW);
        Plane3D topPlane = sidePlane(cameraPosition, actualUp, forward, 1f, -tanH);
        Plane3D bottomPlane = sidePlane(cameraPosition, actualUp, forward, -1f, -tanH);

        return new Frustum3D(nearPlane, farPlane, leftPlane, rightPlane, topPlane, bottomPlane);
    }

    private static Vector3f viewDirection(Point3f camera, Point3f lookAt) {
        var forward = new Vector3f(lookAt.x - camera.x, lookAt.y - camera.y, lookAt.z - camera.z);
        if (!(forward.lengthSquared() > 0)) {
            throw new IllegalArgumentException("lookAt must differ from the camera position: " + camera);
        }
        forward.normalize();
        return forward;
    }

    /**
     * The camera's right axis for a view along {@code forward}. An up vector along the view, or a zero one, names no
     * roll: the world z axis then stands in for it, or y for a view along z. Without this the axes, and every plane
     * built on them, are NaN.
     */
    private static Vector3f rightAxis(Vector3f forward, Vector3f up) {
        var upNorm = new Vector3f(up);
        upNorm.normalize();
        var right = new Vector3f();
        right.cross(forward, upNorm);
        if (!(right.lengthSquared() > 1e-10f)) {
            right.cross(forward, Math.abs(forward.z) < 0.9f ? new Vector3f(0, 0, 1) : new Vector3f(0, 1, 0));
        }
        right.normalize();
        return right;
    }

    /**
     * The side plane through {@code camera} whose outward normal is {@code axisSign * axis + forwardCoefficient *
     * forward}, normalized. A point inside the frustum is on its negative side.
     */
    private static Plane3D sidePlane(Point3f camera, Vector3f axis, Vector3f forward, float axisSign,
                                     float forwardCoefficient) {
        var normal = new Vector3f(axisSign * axis.x + forwardCoefficient * forward.x,
                                  axisSign * axis.y + forwardCoefficient * forward.y,
                                  axisSign * axis.z + forwardCoefficient * forward.z);
        return Plane3D.fromPointAndNormal(camera, normal);
    }

    /**
     * Validate that all coordinates in a point are positive
     */
    private static void validatePositiveCoordinates(Point3f point, String paramName) {
        if (point.x < 0 || point.y < 0 || point.z < 0) {
            throw new IllegalArgumentException(paramName + " coordinates must be positive, got: " + point);
        }
    }

    /**
     * Test if an axis-aligned bounding box is completely inside the frustum
     *
     * @param minX minimum X coordinate of the box (positive)
     * @param minY minimum Y coordinate of the box (positive)
     * @param minZ minimum Z coordinate of the box (positive)
     * @param maxX maximum X coordinate of the box (positive)
     * @param maxY maximum Y coordinate of the box (positive)
     * @param maxZ maximum Z coordinate of the box (positive)
     * @return true if the box is completely inside the frustum
     * @throws IllegalArgumentException if any coordinate is negative
     */
    public boolean containsAABB(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        if (minX < 0 || minY < 0 || minZ < 0 || maxX < 0 || maxY < 0 || maxZ < 0) {
            throw new IllegalArgumentException("All coordinates must be positive");
        }
        return containsBox(minX, minY, minZ, maxX, maxY, maxZ);
    }

    /** All eight corners inside the frustum. No coordinate validation: a box may extend below zero. */
    private boolean containsBox(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        // For each plane, check if all vertices of the box are on the inside
        Point3f[] vertices = { new Point3f(minX, minY, minZ), new Point3f(maxX, minY, minZ), new Point3f(minX, maxY,
                                                                                                         minZ),
                               new Point3f(maxX, maxY, minZ), new Point3f(minX, minY, maxZ), new Point3f(maxX, minY,
                                                                                                         maxZ),
                               new Point3f(minX, maxY, maxZ), new Point3f(maxX, maxY, maxZ) };

        for (Point3f vertex : vertices) {
            if (!(nearPlane.distanceToPoint(vertex) <= 0 && farPlane.distanceToPoint(vertex) <= 0
                  && leftPlane.distanceToPoint(vertex) <= 0 && rightPlane.distanceToPoint(vertex) <= 0
                  && topPlane.distanceToPoint(vertex) <= 0 && bottomPlane.distanceToPoint(vertex) <= 0)) {
                return false;
            }
        }

        return true;
    }

    /**
     * Test if a cube is completely inside the frustum
     *
     * @param cube the cube to test
     * @return true if cube is completely inside the frustum
     */
    public boolean containsCube(Spatial.Cube cube) {
        return containsAABB(cube.originX(), cube.originY(), cube.originZ(), cube.originX() + cube.extent(),
                            cube.originY() + cube.extent(), cube.originZ() + cube.extent());
    }

    /**
     * Test if a point is inside the frustum A point is inside if it's on the negative side of all planes (inside
     * half-space)
     *
     * @param point the point to test (positive coordinates only)
     * @return true if point is inside the frustum
     * @throws IllegalArgumentException if any coordinate is negative
     */
    public boolean containsPoint(Point3f point) {
        validatePositiveCoordinates(point, "point");

        return nearPlane.distanceToPoint(point) <= 0 && farPlane.distanceToPoint(point) <= 0
        && leftPlane.distanceToPoint(point) <= 0 && rightPlane.distanceToPoint(point) <= 0 && topPlane.distanceToPoint(
        point) <= 0 && bottomPlane.distanceToPoint(point) <= 0;
    }

    /**
     * Get all six planes of the frustum
     *
     * @return array of the six frustum planes
     */
    public Plane3D[] getPlanes() {
        return new Plane3D[] { nearPlane, farPlane, leftPlane, rightPlane, topPlane, bottomPlane };
    }

    /**
     * Test if an axis-aligned bounding box intersects with the frustum Uses separating axis theorem - if the box is
     * completely outside any plane, no intersection
     *
     * @param minX minimum X coordinate of the box (positive)
     * @param minY minimum Y coordinate of the box (positive)
     * @param minZ minimum Z coordinate of the box (positive)
     * @param maxX maximum X coordinate of the box (positive)
     * @param maxY maximum Y coordinate of the box (positive)
     * @param maxZ maximum Z coordinate of the box (positive)
     * @return true if the box intersects the frustum
     * @throws IllegalArgumentException if any coordinate is negative
     */
    public boolean intersectsAABB(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        if (minX < 0 || minY < 0 || minZ < 0 || maxX < 0 || maxY < 0 || maxZ < 0) {
            throw new IllegalArgumentException("All coordinates must be positive");
        }
        return intersectsBox(minX, minY, minZ, maxX, maxY, maxZ);
    }

    /** Separating-plane box test. No coordinate validation: a box may extend below zero. */
    private boolean intersectsBox(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        // The box is outside if it is completely outside any frustum plane; touching counts as outside. Per plane the
        // corner that is furthest inside decides: all eight corners are outside exactly when that one is.
        return !boxOutside(nearPlane, minX, minY, minZ, maxX, maxY, maxZ)
               && !boxOutside(farPlane, minX, minY, minZ, maxX, maxY, maxZ)
               && !boxOutside(leftPlane, minX, minY, minZ, maxX, maxY, maxZ)
               && !boxOutside(rightPlane, minX, minY, minZ, maxX, maxY, maxZ)
               && !boxOutside(topPlane, minX, minY, minZ, maxX, maxY, maxZ)
               && !boxOutside(bottomPlane, minX, minY, minZ, maxX, maxY, maxZ);
    }

    private static boolean boxOutside(Plane3D plane, float minX, float minY, float minZ, float maxX, float maxY,
                                      float maxZ) {
        // Inside is the negative side: the corner with the smallest distance takes the low end of each axis the normal
        // points up and the high end of each it points down.
        float x = plane.a() > 0 ? minX : maxX;
        float y = plane.b() > 0 ? minY : maxY;
        float z = plane.c() > 0 ? minZ : maxZ;
        return plane.a() * x + plane.b() * y + plane.c() * z + plane.d() >= 0;
    }

    /**
     * Test if a cube intersects with the frustum
     *
     * @param cube the cube to test intersection with
     * @return true if cube intersects the frustum
     */
    public boolean intersectsCube(Spatial.Cube cube) {
        return intersectsAABB(cube.originX(), cube.originY(), cube.originZ(), cube.originX() + cube.extent(),
                              cube.originY() + cube.extent(), cube.originZ() + cube.extent());
    }

    /**
     * Get the distance to the near plane from the origin
     * Note: This is an approximation based on the plane's distance from origin
     * 
     * @return approximate near plane distance
     */
    public float getNearPlane() {
        // The near plane distance is the absolute value of the plane's distance from origin
        // For a properly constructed frustum, this should be positive
        return Math.abs(nearPlane.d());
    }
    
    /**
     * Get the distance to the far plane from the origin
     * Note: This is an approximation based on the plane's distance from origin
     * 
     * @return approximate far plane distance
     */
    public float getFarPlane() {
        // The far plane distance is the absolute value of the plane's distance from origin
        // For a properly constructed frustum, this should be positive
        return Math.abs(farPlane.d());
    }
    
    /**
     * Test if frustum intersects with entity bounds.
     * <p>
     * Unlike {@link #intersectsAABB}, an entity's bounds may extend below zero: an entity whose position is in the
     * index's positive domain but whose extent crosses an axis (a box of half-size 0.1 around a point at x = 0.05)
     * is a valid entity, and the frustum may reach the part of it that is below zero. The coordinate check belongs
     * to the domain geometry (cells, points), not to an entity's extent (Luciferase-8znoq.71).
     *
     * @param bounds the entity bounds to test
     * @return true if the bounds intersect the frustum
     */
    public boolean intersects(EntityBounds bounds) {
        return intersectsBox(bounds.getMinX(), bounds.getMinY(), bounds.getMinZ(),
                             bounds.getMaxX(), bounds.getMaxY(), bounds.getMaxZ());
    }

    /**
     * {@link #intersects(EntityBounds)} for a box given by its extremes, so a caller that unions boxes need not
     * allocate one. Same coordinate rule: the box may extend below zero.
     */
    public boolean intersectsBounds(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        return intersectsBox(minX, minY, minZ, maxX, maxY, maxZ);
    }

    /**
     * Test if the entity bounds are completely inside the frustum. Same coordinate rule as
     * {@link #intersects(EntityBounds)}: the bounds may extend below zero.
     *
     * @param bounds the entity bounds to test
     * @return true if every corner of the bounds is inside the frustum
     */
    public boolean contains(EntityBounds bounds) {
        return containsBox(bounds.getMinX(), bounds.getMinY(), bounds.getMinZ(),
                           bounds.getMaxX(), bounds.getMaxY(), bounds.getMaxZ());
    }

    @Override
    public String toString() {
        return String.format("Frustum3D[near=%s, far=%s, left=%s, right=%s, top=%s, bottom=%s]", nearPlane, farPlane,
                             leftPlane, rightPlane, topPlane, bottomPlane);
    }
}
