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
package com.hellblazer.luciferase.lucien.occlusion;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.tetree.Tetree;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Supplier;

/**
 * A seeded scene with real occluders, a camera that moves, and a brute-force visibility oracle that shares no code
 * with the Z-buffer (Luciferase-8znoq.71).
 * <p>
 * The scene lives in a box of the unit cube that every index type accepts (the Prism's triangle needs
 * {@code y <= x} and {@code x + y < 1}: x in [0.3, 0.7], y in [0.05, 0.25]); it is multiplied by {@link Kind#scale}
 * for the Octree and Tetree. Large thin slabs (the occluders: volume above the configured minimum) stand between a
 * camera at z = -1.5 and many small entities (volume below it). Every entity is a solid box with explicit bounds.
 * <p>
 * The oracle: an entity is visible when its box meets the frustum and some sample point on a face turned to the camera
 * lies inside the frustum with the segment from the camera to it clear of every occluder box. Occluders can hide each
 * other and can themselves be visible. Sample points under-report visibility (a sliver between samples can be
 * missed), so an oracle-visible entity is truly visible; the converse is not claimed.
 *
 * @author hal.hildebrand
 */
final class DsocOcclusionScene {

    /** One index type: its name, a factory, the scale of its domain and the level to insert at. */
    record Kind(String name, Supplier<AbstractSpatialIndex<?, LongEntityID, String>> factory, float scale,
                byte level) {
        @Override
        public String toString() {
            return name;
        }
    }

    static final Kind OCTREE = new Kind("Octree", () -> new Octree<>(new SequentialLongIDGenerator()), 1000f,
                                        (byte) 14);
    static final Kind TETREE = new Kind("Tetree", () -> new Tetree<>(new SequentialLongIDGenerator()), 1000f,
                                        (byte) 14);
    static final Kind PRISM  = new Kind("Prism", () -> new Prism<>(new SequentialLongIDGenerator(), 1.0f, 21), 1f,
                                        (byte) 10);
    static final Kind[] KINDS = { OCTREE, TETREE, PRISM };

    static final float FOVY_DEGREES = 30f;
    private static final float X0 = 0.3f, X1 = 0.7f, Y0 = 0.05f, Y1 = 0.25f;

    final Kind                                         kind;
    final AbstractSpatialIndex<?, LongEntityID, String> index;
    final List<LongEntityID>                           smallIds     = new ArrayList<>();
    final List<LongEntityID>                           occluderIds  = new ArrayList<>();
    final Random                                       random;
    /** The volume an entity must exceed to be an occluder; occluders are above it, small entities below. */
    final float                                        minOccluderVolume;
    private long                                       nextId       = 0;

    // The camera of the current frame.
    Point3f   eye    = new Point3f();
    Point3f   target = new Point3f();
    Frustum3D frustum;
    float[]   viewMatrix;
    float[]   projectionMatrix;

    /** SLABS: many thin slabs about the size of a node. WALLS: a few slabs wider than several nodes. */
    enum Profile { SLABS, WALLS }

    DsocOcclusionScene(Kind kind, int smallCount, int occluderCount, long seed) {
        this(kind, smallCount, occluderCount, seed, Profile.SLABS);
    }

    DsocOcclusionScene(Kind kind, int smallCount, int occluderCount, long seed, Profile profile) {
        this.kind = kind;
        this.index = kind.factory.get();
        this.random = new Random(seed);
        // Walls are above this by a wide margin; small entities (h <= 0.015, volume <= 2.7e-5) are below it.
        this.minOccluderVolume = 3e-5f * kind.scale * kind.scale * kind.scale;
        for (int i = 0; i < occluderCount; i++) {
            // Thin slabs between the camera and the small entities: z in [0.05, 0.45].
            float cx = X0 + random.nextFloat() * (X1 - X0);
            float cy = Y0 + random.nextFloat() * (Y1 - Y0);
            float cz = 0.05f + random.nextFloat() * 0.4f;
            float hx = profile == Profile.WALLS ? 0.12f + random.nextFloat() * 0.08f : 0.04f + random.nextFloat() * 0.04f;
            float hy = profile == Profile.WALLS ? 0.06f + random.nextFloat() * 0.04f : 0.03f + random.nextFloat() * 0.02f;
            float hz = 0.005f + random.nextFloat() * 0.01f;
            occluderIds.add(insert(cx, cy, cz, hx, hy, hz));
        }
        for (int i = 0; i < smallCount; i++) {
            float cx = X0 + random.nextFloat() * (X1 - X0);
            float cy = Y0 + random.nextFloat() * (Y1 - Y0);
            float cz = random.nextFloat();
            // Some entities are large enough to reach out of the cell their position puts them in.
            float h = 0.003f + random.nextFloat() * (profile == Profile.WALLS ? 0.012f : 0.007f);
            smallIds.add(insert(cx, cy, cz, h, h, h));
        }
        setCamera(0f);
    }

    private LongEntityID insert(float cx, float cy, float cz, float hx, float hy, float hz) {
        var s = kind.scale;
        var id = new LongEntityID(nextId++);
        var pos = new Point3f(cx * s, cy * s, cz * s);
        index.insert(id, pos, kind.level, "e" + id.getValue(), new EntityBounds(pos, hx * s, hy * s, hz * s));
        return id;
    }

    /** The configuration both the scene and the tests use: node and entity occlusion on, the scene's occluder size. */
    DSOCConfiguration config() {
        return DSOCConfiguration.defaultConfig().withEnabled(true).withEnableHierarchicalOcclusion(true)
                                .withMinOccluderVolume(minOccluderVolume);
    }

    /** Frame {@code phase}: the camera drifts on a small seeded arc, always looking at the middle of the scene. */
    void setCamera(float phase) {
        var s = kind.scale;
        eye = new Point3f((0.5f + 0.12f * (float) Math.sin(phase)) * s, (0.15f + 0.04f * (float) Math.cos(phase)) * s,
                          -1.5f * s);
        target = new Point3f(0.5f * s, 0.15f * s, 0.5f * s);
        float near = 0.1f * s, far = 10f * s;
        frustum = Frustum3D.createPerspective(eye, target, new Vector3f(0, 1, 0),
                                              (float) Math.toRadians(FOVY_DEGREES), 1f, near, far);
        viewMatrix = viewMatrix(eye, target);
        projectionMatrix = perspective(FOVY_DEGREES, 1f, near, far);
    }

    void applyCameraToIndex() {
        index.updateCamera(viewMatrix, projectionMatrix, eye);
    }

    /** Move {@code count} seeded small entities by up to 0.01 (unit scale), staying inside the scene box. */
    void moveSmallEntities(int count) {
        var s = kind.scale;
        for (int i = 0; i < count; i++) {
            var id = smallIds.get(random.nextInt(smallIds.size()));
            var p = index.getEntityPosition(id);
            float nx = clamp(p.x + (random.nextFloat() - 0.5f) * 0.02f * s, X0 * s, X1 * s);
            float ny = clamp(p.y + (random.nextFloat() - 0.5f) * 0.02f * s, Y0 * s, Y1 * s);
            float nz = clamp(p.z + (random.nextFloat() - 0.5f) * 0.02f * s, 0f, 0.99f * s);
            index.updateEntity(id, new Point3f(nx, ny, nz), kind.level);
        }
    }

    /** Move one seeded occluder by up to 0.02 (unit scale) in x and y. */
    void moveOneOccluder() {
        var s = kind.scale;
        var id = occluderIds.get(random.nextInt(occluderIds.size()));
        var p = index.getEntityPosition(id);
        float nx = clamp(p.x + (random.nextFloat() - 0.5f) * 0.04f * s, X0 * s, X1 * s);
        float ny = clamp(p.y + (random.nextFloat() - 0.5f) * 0.04f * s, Y0 * s, Y1 * s);
        index.updateEntity(id, new Point3f(nx, ny, p.z), kind.level);
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    // ---- the oracle --------------------------------------------------------------------------------------------

    /** What the oracle says about the current state of the index and the current camera. */
    record Truth(Set<LongEntityID> inFrustum, Set<LongEntityID> visible) {
        /** In the frustum and hidden by solid occluders: the entities DSOC may cull. */
        Set<LongEntityID> hidden() {
            var h = new HashSet<>(inFrustum);
            h.removeAll(visible);
            return h;
        }
    }

    Truth truth() {
        var ids = new ArrayList<LongEntityID>(smallIds);
        ids.addAll(occluderIds);
        var bounds = new HashMap<LongEntityID, EntityBounds>();
        for (var id : ids) {
            bounds.put(id, index.getEntityBounds(id));
        }
        var blockers = new ArrayList<LongEntityID>();
        for (var id : ids) {
            if (bounds.get(id).volume() > minOccluderVolume) {
                blockers.add(id);
            }
        }
        var inFrustum = new HashSet<LongEntityID>();
        var visible = new HashSet<LongEntityID>();
        for (var id : ids) {
            var b = bounds.get(id);
            if (!frustum.intersects(b)) {
                continue;
            }
            inFrustum.add(id);
            if (anySampleUnobstructed(id, b, blockers, bounds)) {
                visible.add(id);
            }
        }
        return new Truth(inFrustum, visible);
    }

    private boolean anySampleUnobstructed(LongEntityID self, EntityBounds b, List<LongEntityID> blockers,
                                          Map<LongEntityID, EntityBounds> bounds) {
        double[] lo = { b.getMinX(), b.getMinY(), b.getMinZ() };
        double[] hi = { b.getMaxX(), b.getMaxY(), b.getMaxZ() };
        double[] e = { eye.x, eye.y, eye.z };
        final int grid = 5;
        for (int axis = 0; axis < 3; axis++) {
            for (int side = 0; side < 2; side++) {
                double plane = side == 0 ? lo[axis] : hi[axis];
                // Only a face turned to the camera can be seen.
                if (side == 0 ? e[axis] > plane : e[axis] < plane) {
                    continue;
                }
                int a1 = (axis + 1) % 3, a2 = (axis + 2) % 3;
                for (int i = 0; i < grid; i++) {
                    for (int j = 0; j < grid; j++) {
                        double[] p = new double[3];
                        p[axis] = plane;
                        p[a1] = lo[a1] + (hi[a1] - lo[a1]) * i / (grid - 1);
                        p[a2] = lo[a2] + (hi[a2] - lo[a2]) * j / (grid - 1);
                        var pt = new Point3f((float) p[0], (float) p[1], (float) p[2]);
                        if (pt.x < 0 || pt.y < 0 || pt.z < 0 || !frustum.containsPoint(pt)) {
                            continue;
                        }
                        boolean blocked = false;
                        for (var blocker : blockers) {
                            if (!blocker.equals(self) && segmentHitsBox(e, p, bounds.get(blocker))) {
                                blocked = true;
                                break;
                            }
                        }
                        if (!blocked) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    /** Does the open segment from {@code from} to {@code to} pass through the interior of {@code box}? */
    static boolean segmentHitsBox(double[] from, double[] to, EntityBounds box) {
        double[] lo = { box.getMinX(), box.getMinY(), box.getMinZ() };
        double[] hi = { box.getMaxX(), box.getMaxY(), box.getMaxZ() };
        double tMin = 0, tMax = 1 - 1e-6;
        for (int a = 0; a < 3; a++) {
            double d = to[a] - from[a];
            if (Math.abs(d) < 1e-12) {
                if (from[a] <= lo[a] || from[a] >= hi[a]) {
                    return false;
                }
            } else {
                double t1 = (lo[a] - from[a]) / d, t2 = (hi[a] - from[a]) / d;
                if (t1 > t2) {
                    double t = t1;
                    t1 = t2;
                    t2 = t;
                }
                tMin = Math.max(tMin, t1);
                tMax = Math.min(tMax, t2);
                if (tMin >= tMax) {
                    return false;
                }
            }
        }
        return true;
    }

    // ---- camera matrices (row-major, GL clip semantics: what HierarchicalZBuffer.updateCamera documents) ----------

    static float[] viewMatrix(Point3f eye, Point3f center) {
        var f = new Vector3f(center.x - eye.x, center.y - eye.y, center.z - eye.z);
        f.normalize();
        var s = new Vector3f();
        s.cross(f, new Vector3f(0, 1, 0));
        s.normalize();
        var u = new Vector3f();
        u.cross(s, f);
        var e = new Vector3f(eye);
        return new float[] { s.x, s.y, s.z, -s.dot(e), u.x, u.y, u.z, -u.dot(e), -f.x, -f.y, -f.z, f.dot(e), 0, 0, 0,
                             1 };
    }

    static float[] perspective(float fovyDegrees, float aspect, float near, float far) {
        float f = (float) (1.0 / Math.tan(Math.toRadians(fovyDegrees) / 2.0));
        return new float[] { f / aspect, 0, 0, 0, 0, f, 0, 0, 0, 0, (far + near) / (near - far),
                             2f * far * near / (near - far), 0, 0, -1, 0 };
    }

    /** Clip-space {@code [x, y, z, w]} of {@code p} under the current camera, with the row-major matrices above. */
    float[] clip(Point3f p) {
        float[] v = { p.x, p.y, p.z, 1f };
        float[] eyeSpace = new float[4];
        float[] out = new float[4];
        for (int i = 0; i < 4; i++) {
            for (int j = 0; j < 4; j++) {
                eyeSpace[i] += viewMatrix[i * 4 + j] * v[j];
            }
        }
        for (int i = 0; i < 4; i++) {
            for (int j = 0; j < 4; j++) {
                out[i] += projectionMatrix[i * 4 + j] * eyeSpace[j];
            }
        }
        return out;
    }
}
