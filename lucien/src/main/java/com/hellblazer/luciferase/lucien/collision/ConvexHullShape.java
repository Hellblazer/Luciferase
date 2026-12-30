/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3d;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.stream.IntStream;

/**
 * The convex hull of a set of points, given in any order. Three points that are not in a line make a flat triangle;
 * four or more must enclose a volume. Points inside the hull are kept among the vertices, and no face names them unless
 * they were on the hull when they were taken.
 *
 * @author hal.hildebrand
 */
public final class ConvexHullShape extends CollisionShape {
    
    private final List<Point3f> vertices;
    private final List<HullFace> faces;
    private EntityBounds cachedBounds;
    
    /**
     * The convex hull of the vertices, each offset by the position.
     *
     * @throws IllegalArgumentException if they enclose no volume (three: if they are in a line), there are fewer than
     *                                  three, or a coordinate is not finite
     */
    public ConvexHullShape(Point3f position, List<Point3f> vertices) {
        super(position);
        this.vertices = new ArrayList<>();
        
        // Transform vertices to world space
        for (var vertex : vertices) {
            var worldVertex = new Point3f(vertex);
            worldVertex.add(position);
            this.vertices.add(worldVertex);
        }
        
        this.faces = buildConvexHull(this.vertices);
        this.cachedBounds = computeBounds();
    }

    /**
     * The vertices where they are, in the world, and the faces as they are: a hull built again from vertices taken back
     * to the origin and out again would round differently.
     */
    private ConvexHullShape(ConvexHullShape original) {
        super(original.position);
        this.vertices = new ArrayList<>(original.vertices.size());
        for (var vertex : original.vertices) {
            this.vertices.add(new Point3f(vertex));
        }
        this.faces = new ArrayList<>(original.faces);
        this.cachedBounds = original.cachedBounds;
    }
    
    @Override
    public CollisionResult collidesWith(CollisionShape other) {
        return CollisionDetector.detectCollision(this, other);
    }
    
    @Override
    public EntityBounds getAABB() {
        return cachedBounds;
    }
    
    @Override
    public Point3f getSupport(Vector3f direction) {
        var maxDot = -Float.MAX_VALUE;
        var support = new Point3f();
        
        for (var vertex : vertices) {
            var dot = vertex.x * direction.x + vertex.y * direction.y + vertex.z * direction.z;
            if (dot > maxDot) {
                maxDot = dot;
                support.set(vertex);
            }
        }
        
        return support;
    }
    
    @Override
    public RayIntersectionResult intersectRay(Ray3D ray) {
        var minT = 0.0f;
        var maxT = ray.maxDistance();
        var closestFace = -1;
        
        // Test ray against each face
        for (int i = 0; i < faces.size(); i++) {
            var face = faces.get(i);
            var t = rayIntersectsFace(ray, face);
            
            if (t >= 0 && t <= maxT) {
                maxT = t;
                closestFace = i;
            }
        }
        
        if (closestFace == -1) {
            return RayIntersectionResult.noIntersection();
        }
        
        var point = ray.pointAt(maxT);
        var normal = faces.get(closestFace).normal;
        
        return RayIntersectionResult.intersection(maxT, point, normal);
    }
    
    @Override
    public void translate(Vector3f delta) {
        position.add(delta);
        for (var vertex : vertices) {
            vertex.add(delta);
        }
        cachedBounds = computeBounds();
    }

    @Override
    public Runnable savePlacement() {
        var placed = super.savePlacement();
        var corners = vertices.stream().map(Point3f::new).toList();
        var box = cachedBounds;
        return () -> {
            placed.run();
            for (var i = 0; i < corners.size(); i++) {
                vertices.get(i).set(corners.get(i));
            }
            cachedBounds = box;
        };
    }

    @Override
    public ConvexHullShape copy() {
        return new ConvexHullShape(this);
    }
    
    /** Whether the point is in the hull, its surface included. A flat triangle holds only the points on it. */
    public boolean containsPoint(Point3f point) {
        if (faces.size() == 1) {
            var face = faces.getFirst();
            var crossing = RayClip.triangle(point, face.normal, vertices.get(face.v0), vertices.get(face.v1),
                                            vertices.get(face.v2));
            return crossing != null && crossing.t() == 0;
        }
        for (var face : faces) {
            if (above(vertices, face.v0, face.v1, face.v2, point) > 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Get the vertices of the convex hull
     */
    public List<Point3f> getVertices() {
        return new ArrayList<>(vertices);
    }
    
    /**
     * Get the faces of the convex hull
     */
    public List<HullFace> getFaces() {
        return new ArrayList<>(faces);
    }
    
    /**
     * Get the centroid of the convex hull
     */
    public Point3f getCentroid() {
        var centroid = new Point3f();
        for (var vertex : vertices) {
            centroid.add(vertex);
        }
        centroid.scale(1.0f / vertices.size());
        return centroid;
    }
    
    private EntityBounds computeBounds() {
        var min = new Point3f(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE);
        var max = new Point3f(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE);
        
        for (var vertex : vertices) {
            min.x = Math.min(min.x, vertex.x);
            min.y = Math.min(min.y, vertex.y);
            min.z = Math.min(min.z, vertex.z);
            max.x = Math.max(max.x, vertex.x);
            max.y = Math.max(max.y, vertex.y);
            max.z = Math.max(max.z, vertex.z);
        }
        
        return new EntityBounds(min, max);
    }
    
    /** Positive if the point is on the side of the face its corners go anticlockwise from, exactly. */
    private static double above(List<Point3f> points, int v0, int v1, int v2, Point3f point) {
        var corner = points.get(v0);
        return Determinant.of(points.get(v1), corner, points.get(v2), corner, point, corner);
    }

    private static boolean inLine(Point3f a, Point3f b, Point3f c) {
        var origin = new Point3f();
        for (var axis : new Vector3f[] { new Vector3f(1, 0, 0), new Vector3f(0, 1, 0), new Vector3f(0, 0, 1) }) {
            if (Determinant.of(axis, origin, b, a, c, a) != 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * The hull's faces, as triangles whose corners go anticlockwise seen from outside: a tetrahedron of four of the
     * points, then each other point in turn. The faces a point is above are replaced by the triangles from it to the
     * edges around them.
     */
    private static List<HullFace> buildConvexHull(List<Point3f> points) {
        for (var point : points) {
            if (!Float.isFinite(point.x) || !Float.isFinite(point.y) || !Float.isFinite(point.z)) {
                throw new IllegalArgumentException("A hull's points must be finite: " + point);
            }
        }
        var all = IntStream.range(0, points.size());
        var b = all.filter(i -> !points.get(i).equals(points.get(0))).findFirst().orElse(-1);
        var c = b < 0 ? -1 : IntStream.range(0, points.size())
                                      .filter(i -> !inLine(points.get(0), points.get(b), points.get(i)))
                                      .findFirst()
                                      .orElse(-1);
        if (c < 0) {
            throw new IllegalArgumentException("A hull needs three points that are not in a line: " + points);
        }
        if (points.size() == 3) {
            return new ArrayList<>(List.of(face(points, 0, 1, 2)));
        }
        var d = IntStream.range(0, points.size())
                         .filter(i -> above(points, 0, b, c, points.get(i)) != 0)
                         .findFirst()
                         .orElse(-1);
        if (d < 0) {
            throw new IllegalArgumentException("A hull of " + points.size() + " points needs one off their plane: "
                                               + points);
        }
        // turn the first triangle so that the fourth point is below it
        var under = above(points, 0, b, c, points.get(d)) < 0;
        var second = under ? b : c;
        var third = under ? c : b;
        var faces = new ArrayList<int[]>();
        faces.add(new int[] { 0, second, third });
        faces.add(new int[] { second, 0, d });
        faces.add(new int[] { third, second, d });
        faces.add(new int[] { 0, third, d });
        for (var i = 0; i < points.size(); i++) {
            var point = points.get(i);
            var seen = new ArrayList<int[]>();
            for (var face : faces) {
                if (above(points, face[0], face[1], face[2], point) > 0) {
                    seen.add(face);
                }
            }
            if (seen.isEmpty()) {
                continue;
            }
            faces.removeAll(seen);
            var edges = new HashSet<List<Integer>>();
            for (var face : seen) {
                for (var corner = 0; corner < 3; corner++) {
                    edges.add(List.of(face[corner], face[(corner + 1) % 3]));
                }
            }
            for (var face : seen) {
                for (var corner = 0; corner < 3; corner++) {
                    var from = face[corner];
                    var to = face[(corner + 1) % 3];
                    if (!edges.contains(List.of(to, from))) {
                        faces.add(new int[] { from, to, i });
                    }
                }
            }
        }
        var hull = new ArrayList<HullFace>(faces.size());
        for (var face : faces) {
            hull.add(face(points, face[0], face[1], face[2]));
        }
        return hull;
    }

    /** A face with the normal its corners' order gives it, worked out in double so that a sliver keeps one. */
    private static HullFace face(List<Point3f> points, int v0, int v1, int v2) {
        var edge1 = new Vector3d(points.get(v1));
        edge1.sub(new Vector3d(points.get(v0)));
        var edge2 = new Vector3d(points.get(v2));
        edge2.sub(new Vector3d(points.get(v0)));
        var normal = new Vector3d();
        normal.cross(edge1, edge2);
        normal.normalize();
        return new HullFace(v0, v1, v2, new Vector3f(normal));
    }
    
    private float rayIntersectsFace(Ray3D ray, HullFace face) {
        var hit = RayClip.triangle(ray.origin(), ray.direction(), vertices.get(face.v0), vertices.get(face.v1),
                                   vertices.get(face.v2));
        return hit == null || hit.t() < 0 ? -1 : (float) hit.t();
    }
    
    /**
     * Represents a face of the convex hull
     */
    public static class HullFace {
        public final int v0, v1, v2;
        public final Vector3f normal;

        private HullFace(int v0, int v1, int v2, Vector3f normal) {
            this.v0 = v0;
            this.v1 = v1;
            this.v2 = v2;
            this.normal = normal;
        }
        
        public HullFace(int v0, int v1, int v2, List<Point3f> vertices) {
            this.v0 = v0;
            this.v1 = v1;
            this.v2 = v2;
            
            // Compute face normal
            var edge1 = new Vector3f();
            edge1.sub(vertices.get(v1), vertices.get(v0));
            var edge2 = new Vector3f();
            edge2.sub(vertices.get(v2), vertices.get(v0));
            
            this.normal = new Vector3f();
            this.normal.cross(edge1, edge2);
            this.normal.normalize();
            
            // Ensure normal points outward (simplified - assumes convex shape centered around origin)
            var faceCentroid = new Point3f();
            faceCentroid.add(vertices.get(v0));
            faceCentroid.add(vertices.get(v1));
            faceCentroid.add(vertices.get(v2));
            faceCentroid.scale(1.0f / 3.0f);
            
            // Compute hull centroid (approximate)
            var hullCentroid = new Point3f();
            for (var v : vertices) {
                hullCentroid.add(v);
            }
            hullCentroid.scale(1.0f / vertices.size());
            
            // Check if normal points outward
            var toFace = new Vector3f();
            toFace.sub(faceCentroid, hullCentroid);
            
            if (toFace.dot(normal) < 0) {
                normal.scale(-1); // Flip to point outward
            }
        }
    }
}