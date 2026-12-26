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

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.SmallSpanLimit;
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
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A seeded scene with real occluders, a camera that moves, and a brute-force visibility oracle that shares no code
 * with the Z-buffer or with {@link Frustum3D} (Luciferase-8znoq.71).
 * <p>
 * The scene lives in a box of the unit cube that every index type accepts (the Prism's triangle needs
 * {@code y <= x} and {@code x + y < 1}: x in [0.3, 0.7], y in [0.05, 0.25]); it is multiplied by {@link Kind#scale}
 * for the Octree and Tetree. Occluders are solid boxes with a volume above the configured minimum, the other entities
 * boxes below it. Every entity has explicit bounds.
 * <p>
 * Three camera rigs: {@link Rig#ARC} drifts on a small arc in front of the scene looking at its middle; {@link
 * Rig#ORBIT} circles the scene, rolls, and moves its target; {@link Rig#INSIDE} sits inside the scene and turns on
 * the spot, so entities and occluders lie behind it and straddle the eye plane, and some occluders reach across the
 * near plane.
 * <p>
 * The scene keeps the position and bounds it asked the index for ("truth"); the index may hold older ones (a deferred
 * update), and the oracle reads only the truth.
 * <p>
 * The oracle: an entity is visible when some point on a face turned to the camera lies inside the view volume (the
 * clip-space test of the camera matrices, not {@code Frustum3D}) and the segment from the camera to it is clear of
 * every other occluder box. {@link #truth()} samples 5 x 5 points per face; {@link #denseVisible} samples 33 x 33
 * per face plus 257 per edge and the corners. Samples under-report visibility, so an entity either call visible is
 * truly visible; the dense call is the check applied to every entity DSOC drops.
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
    /** Under a small spanning limit, at a level whose cells are smaller than the occluders, which are filed coarser. */
    static final Kind SFC_LIMITED     = new Kind("SFCArray, span limit",
                                                 () -> SmallSpanLimit.apply(new SFCArrayIndex<LongEntityID, String>(
                                                 new SequentialLongIDGenerator())), 1000f, (byte) 17);
    static final Kind PYRAMID_LIMITED = new Kind("Pyramid, span limit",
                                                 () -> SmallSpanLimit.apply(new PyramidIndex<LongEntityID, String>(
                                                 new SequentialLongIDGenerator())), 1000f, (byte) 17);

    static final float FOVY_DEGREES = 30f;
    private static final float X0 = 0.3f, X1 = 0.7f, Y0 = 0.05f, Y1 = 0.25f;
    private static final float EYE_X = 0.5f, EYE_Y = 0.15f, EYE_Z = 0.5f;

    /** SLABS: many thin slabs about the size of a node. WALLS: a few slabs wider than several nodes. AROUND: boxes of
     *  every orientation around a camera in the middle of the scene, some beside the eye. NEAR: AROUND with a near
     *  plane at 0.001 and wide thin slabs across it. */
    enum Profile { SLABS, WALLS, AROUND, NEAR }

    /** How the camera moves. */
    enum Rig { ARC, ORBIT, INSIDE }

    final Kind                                         kind;
    final Profile                                      profile;
    final Rig                                          rig;
    final AbstractSpatialIndex<?, LongEntityID, String> index;
    final List<LongEntityID>                           smallIds     = new ArrayList<>();
    final List<LongEntityID>                           occluderIds  = new ArrayList<>();
    final Random                                       random;
    /** The volume an entity must exceed to be an occluder; occluders are above it, small entities below. */
    final float                                        minOccluderVolume;
    /** What the scene last asked the index for, per entity. */
    final Map<LongEntityID, Point3f>                   truthPosition = new HashMap<>();
    final Map<LongEntityID, EntityBounds>              truthBounds   = new HashMap<>();
    private long                                       nextId       = 0;
    /** The index's clock once {@link #useFrameClock} is called; null while it reads the system's. */
    private TestClock                                  frameClock;
    private long                                       frameMillis;

    /** The time a {@link #step} takes on the {@link #useFrameClock frame clock}. */
    static final long FRAME_MILLIS = 16;

    // The camera of the current frame.
    Point3f   eye    = new Point3f();
    Point3f   target = new Point3f();
    float     near, far;
    Frustum3D frustum;
    float[]   viewMatrix;
    float[]   projectionMatrix;

    DsocOcclusionScene(Kind kind, int smallCount, int occluderCount, long seed) {
        this(kind, smallCount, occluderCount, seed, Profile.SLABS, Rig.ARC);
    }

    DsocOcclusionScene(Kind kind, int smallCount, int occluderCount, long seed, Profile profile) {
        this(kind, smallCount, occluderCount, seed, profile, Rig.ARC);
    }

    DsocOcclusionScene(Kind kind, int smallCount, int occluderCount, long seed, Profile profile, Rig rig) {
        this.kind = kind;
        this.profile = profile;
        this.rig = rig;
        this.index = kind.factory.get();
        this.random = new Random(seed);
        // Walls are above this by a wide margin; small entities (h <= 0.015, volume <= 2.7e-5) are below it.
        this.minOccluderVolume = 3e-5f * kind.scale * kind.scale * kind.scale;
        setCamera(0f);
        for (int i = 0; i < occluderCount; i++) {
            occluderIds.add(newOccluder(i));
        }
        for (int i = 0; i < smallCount; i++) {
            float cx = X0 + random.nextFloat() * (X1 - X0);
            float cy = Y0 + random.nextFloat() * (Y1 - Y0);
            float cz = random.nextFloat();
            // Some entities are large enough to reach out of the cell their position puts them in.
            float h = 0.003f + random.nextFloat() * (profile == Profile.WALLS ? 0.012f : 0.007f);
            // One entity in eight has no bounds at all: the standard cull tests its point, and so must DSOC.
            smallIds.add(i % 8 == 0 ? insertPoint(cx, cy, cz) : insert(cx, cy, cz, h, h, h));
        }
    }

    private LongEntityID newOccluder(int i) {
        if (profile == Profile.NEAR && i < 6) {
            // A wide thin slab 0.0009 to 0.034 from the eye along one axis: every other one is 0.0009 to 0.0018 from
            // it, across the 0.001 near plane (half thickness 0.0008), and wide enough that its screen corners are far
            // off the viewport.
            int axis = random.nextInt(3);
            float sign = random.nextBoolean() ? 1f : -1f;
            float d = i % 2 == 0 ? 0.0009f + random.nextFloat() * 0.0009f : 0.004f + random.nextFloat() * 0.03f;
            float[] c = { EYE_X + (random.nextFloat() - 0.5f) * 0.01f, EYE_Y + (random.nextFloat() - 0.5f) * 0.004f,
                          EYE_Z + (random.nextFloat() - 0.5f) * 0.01f };
            c[axis] = new float[] { EYE_X, EYE_Y, EYE_Z }[axis] + sign * d;
            float[] h = { 0.08f, 0.02f, 0.08f };
            h[axis] = 0.0008f;
            if (axis == 1) {
                h[1] = 0.0008f;
                h[0] = 0.05f;
                h[2] = 0.05f;
            }
            return insert(c[0], c[1], c[2], h[0], h[1], h[2]);
        }
        if (profile == Profile.AROUND || profile == Profile.NEAR) {
            for (;;) {
                float cx = X0 + random.nextFloat() * (X1 - X0);
                float cy = Y0 + random.nextFloat() * (Y1 - Y0);
                float cz = random.nextFloat();
                float[] h = { 0.02f + random.nextFloat() * 0.03f, 0.02f + random.nextFloat() * 0.03f,
                              0.02f + random.nextFloat() * 0.03f };
                h[random.nextInt(3)] = 0.1f + random.nextFloat() * 0.1f;          // one long side
                h[random.nextInt(3)] = Math.min(h[0], 0.005f + random.nextFloat() * 0.01f); // and a thin one
                if (i < 4) {   // beside the eye: reaches across the eye plane and the near plane at some yaw
                    cx = EYE_X + (random.nextFloat() - 0.5f) * 0.08f;
                    cy = EYE_Y + (random.nextFloat() - 0.5f) * 0.04f;
                    cz = EYE_Z + (random.nextFloat() - 0.5f) * 0.08f;
                    h[0] = 0.03f + random.nextFloat() * 0.03f;
                    h[1] = 0.03f + random.nextFloat() * 0.03f;
                    h[2] = 0.004f + random.nextFloat() * 0.004f;
                    if (random.nextBoolean()) {
                        var t = h[2];
                        h[2] = h[0];
                        h[0] = t;
                    }
                }
                if (8 * h[0] * h[1] * h[2] * kind.scale * kind.scale * kind.scale <= minOccluderVolume * 1.2f) {
                    continue;
                }
                if (containsEye(cx, cy, cz, h[0], h[1], h[2], 0.012f)) {
                    continue;
                }
                return insert(cx, cy, cz, h[0], h[1], h[2]);
            }
        }
        // Thin slabs between the camera and the small entities: z in [0.05, 0.45].
        float cx = X0 + random.nextFloat() * (X1 - X0);
        float cy = Y0 + random.nextFloat() * (Y1 - Y0);
        float cz = 0.05f + random.nextFloat() * 0.4f;
        float hx = profile == Profile.WALLS ? 0.12f + random.nextFloat() * 0.08f : 0.04f + random.nextFloat() * 0.04f;
        float hy = profile == Profile.WALLS ? 0.06f + random.nextFloat() * 0.04f : 0.03f + random.nextFloat() * 0.02f;
        float hz = 0.005f + random.nextFloat() * 0.01f;
        return insert(cx, cy, cz, hx, hy, hz);
    }

    /** Does the box (unit-scale centre and half sizes), grown by {@code margin}, contain the eye of the INSIDE rig? */
    private boolean containsEye(float cx, float cy, float cz, float hx, float hy, float hz, float margin) {
        if (rig != Rig.INSIDE || profile == Profile.NEAR && margin > 0.001f && Math.min(hx, Math.min(hy, hz)) < 0.001f) {
            return false;
        }
        return Math.abs(cx - EYE_X) < hx + margin && Math.abs(cy - EYE_Y) < hy + margin
        && Math.abs(cz - EYE_Z) < hz + margin;
    }

    private LongEntityID insert(float cx, float cy, float cz, float hx, float hy, float hz) {
        var s = kind.scale;
        var id = new LongEntityID(nextId++);
        var pos = new Point3f(cx * s, cy * s, cz * s);
        var bounds = new EntityBounds(pos, hx * s, hy * s, hz * s);
        index.insert(id, pos, kind.level, "e" + id.getValue(), bounds);
        truthPosition.put(id, pos);
        truthBounds.put(id, bounds);
        return id;
    }

    private LongEntityID insertPoint(float cx, float cy, float cz) {
        var s = kind.scale;
        var id = new LongEntityID(nextId++);
        var pos = new Point3f(cx * s, cy * s, cz * s);
        index.insert(id, pos, kind.level, "e" + id.getValue());
        truthPosition.put(id, pos);
        truthBounds.put(id, EntityBounds.point(pos));
        return id;
    }

    /** The configuration both the scene and the tests use: node and entity occlusion on, the scene's occluder size. */
    DSOCConfiguration config() {
        return DSOCConfiguration.defaultConfig().withEnabled(true).withEnableHierarchicalOcclusion(true)
                                .withMinOccluderVolume(minOccluderVolume);
    }

    /** {@link #config()} with a temporal bounding volume for every entity that turns hidden, valid for 6 frames. */
    DSOCConfiguration configWithDeferral() {
        return config().withAlwaysCreateTbv(true)
                       .withTBVStrategy(new com.hellblazer.luciferase.lucien.occlusion.FixedDurationTBVStrategy(6, 0.1f,
                                                                                                                0f));
    }

    /** Frame {@code phase} of the rig: eye, target and roll, then the frustum and the matrices. */
    void setCamera(float phase) {
        var s = kind.scale;
        float roll = 0f;
        float nearUnit = 0.1f;
        switch (rig) {
            case ARC -> {
                eye = new Point3f((EYE_X + 0.12f * (float) Math.sin(phase)) * s,
                                  (EYE_Y + 0.04f * (float) Math.cos(phase)) * s, -1.5f * s);
                target = new Point3f(EYE_X * s, EYE_Y * s, 0.5f * s);
            }
            case ORBIT -> {
                float a = 0.5f + phase * 0.4f;
                eye = new Point3f((EYE_X + 1.5f * (float) Math.cos(a)) * s, (EYE_Y + 0.08f * (float) Math.sin(phase)) * s,
                                  (0.5f + 1.5f * (float) Math.sin(a)) * s);
                target = new Point3f((EYE_X + 0.1f * (float) Math.sin(phase)) * s,
                                     (EYE_Y + 0.03f * (float) Math.cos(phase)) * s,
                                     (0.5f + 0.2f * (float) Math.cos(phase * 0.7f)) * s);
                roll = 0.5f * (float) Math.sin(phase * 1.1f);
            }
            case INSIDE -> {
                eye = new Point3f((EYE_X + 0.01f * (float) Math.sin(phase)) * s, EYE_Y * s,
                                  (EYE_Z + 0.01f * (float) Math.cos(phase * 1.7f)) * s);
                float yaw = phase * 2.3f, pitch = 0.2f * (float) Math.sin(phase * 0.9f);
                target = new Point3f(eye.x + 0.3f * s * (float) (Math.cos(pitch) * Math.sin(yaw)),
                                     eye.y + 0.3f * s * (float) Math.sin(pitch),
                                     eye.z + 0.3f * s * (float) (Math.cos(pitch) * Math.cos(yaw)));
                roll = 0.4f * (float) Math.sin(phase * 0.6f);
                nearUnit = profile == Profile.NEAR ? 0.001f : 0.02f;
            }
        }
        near = nearUnit * s;
        far = 10f * s;
        var forward = new Vector3f(target.x - eye.x, target.y - eye.y, target.z - eye.z);
        forward.normalize();
        var up = rolledUp(forward, roll);
        frustum = Frustum3D.createPerspective(eye, target, up, (float) Math.toRadians(FOVY_DEGREES), 1f, near, far);
        viewMatrix = viewMatrix(eye, target, up);
        projectionMatrix = perspective(FOVY_DEGREES, 1f, near, far);
    }

    /** World up (0, 1, 0) turned by {@code roll} radians about the view direction (Rodrigues). */
    private static Vector3f rolledUp(Vector3f forward, float roll) {
        var u = new Vector3f(0, 1, 0);
        var cross = new Vector3f();
        cross.cross(forward, u);
        float dot = forward.dot(u);
        var out = new Vector3f();
        out.scaleAdd((float) Math.cos(roll), u, new Vector3f());
        out.scaleAdd((float) Math.sin(roll), cross, out);
        out.scaleAdd(dot * (1f - (float) Math.cos(roll)), forward, out);
        return out;
    }

    void applyCameraToIndex() {
        index.updateCamera(viewMatrix, projectionMatrix, eye);
    }

    /**
     * Give the index a clock that moves on {@link #FRAME_MILLIS} at each {@link #step} and not between. A moved entity's
     * speed, which decides whether DSOC gives it a temporal bounding volume, is then the same in every run; on the system
     * clock it is how far it moved over however long the test took, and the number DSOC culls varies from run to run.
     * Call it before {@code enableDSOC}. Not the default: a test of the cull's cost needs a clock that moves within a
     * cull.
     */
    DsocOcclusionScene useFrameClock() {
        return useFrameClock(FRAME_MILLIS);
    }

    /** {@link #useFrameClock()} with frames of {@code millis}. */
    DsocOcclusionScene useFrameClock(long millis) {
        frameMillis = millis;
        frameClock = new TestClock(1_000L);
        index.setClock(frameClock);
        return this;
    }

    /** Fails unless the index reads the {@link #useFrameClock frame clock} and {@code frames} steps were on it. */
    void assertOnFrameClock(int frames) {
        assertEquals(1_000L + frames * frameMillis, index.getClock().currentTimeMillis(), "on the frame clock");
    }

    /** One frame of the scene: camera, frame counter, then seeded moves. Two scenes with one seed stay in step. */
    void step(int frame, int smallMoves, int occluderMoves) {
        if (frameClock != null) {
            frameClock.advance(frameMillis);
        }
        setCamera(frame * 0.15f);
        applyCameraToIndex();
        index.nextFrame();
        if (frame > 0) {
            moveSmallEntities(smallMoves);
            for (int i = 0; i < occluderMoves; i++) {
                moveOneOccluder();
            }
        }
    }

    /** Move {@code count} seeded small entities by up to 0.01 (unit scale), staying inside the scene box. */
    void moveSmallEntities(int count) {
        var s = kind.scale;
        for (int i = 0; i < count; i++) {
            var id = smallIds.get(random.nextInt(smallIds.size()));
            var p = truthPosition.get(id);
            float nx = clamp(p.x + (random.nextFloat() - 0.5f) * 0.02f * s, X0 * s, X1 * s);
            float ny = clamp(p.y + (random.nextFloat() - 0.5f) * 0.02f * s, Y0 * s, Y1 * s);
            float nz = clamp(p.z + (random.nextFloat() - 0.5f) * 0.02f * s, 0f, 0.99f * s);
            move(id, new Point3f(nx, ny, nz));
        }
    }

    /** Move {@code count} seeded small entities to seeded places anywhere in the scene box (most hide or show at once). */
    void teleportSmallEntities(int count) {
        var s = kind.scale;
        for (int i = 0; i < count; i++) {
            var id = smallIds.get(random.nextInt(smallIds.size()));
            float nx = (X0 + random.nextFloat() * (X1 - X0)) * s;
            float ny = (Y0 + random.nextFloat() * (Y1 - Y0)) * s;
            float nz = random.nextFloat() * 0.99f * s;
            move(id, new Point3f(nx, ny, nz));
        }
    }

    /**
     * Replace the entity in the index: {@code removeFirst} removes it and inserts it again; otherwise the insert goes
     * over the entity that is there. The new position and box (half size {@code h}, unit scale) are the entity's
     * truth from then on.
     */
    void reinsert(LongEntityID id, Point3f at, float h, boolean removeFirst) {
        var s = kind.scale;
        if (removeFirst) {
            index.removeEntity(id);
        }
        var bounds = new EntityBounds(at, h * s, h * s, h * s);
        index.insert(id, at, kind.level, "e" + id.getValue(), bounds);
        truthPosition.put(id, at);
        truthBounds.put(id, bounds);
    }

    /** Move one seeded occluder by up to 0.02 (unit scale) in x and y; one that would swallow the eye stays. */
    void moveOneOccluder() {
        var s = kind.scale;
        var id = occluderIds.get(random.nextInt(occluderIds.size()));
        var p = truthPosition.get(id);
        float nx = clamp(p.x + (random.nextFloat() - 0.5f) * 0.04f * s, X0 * s, X1 * s);
        float ny = clamp(p.y + (random.nextFloat() - 0.5f) * 0.04f * s, Y0 * s, Y1 * s);
        var b = truthBounds.get(id);
        if (containsEye(nx / s, ny / s, p.z / s, (b.getMaxX() - b.getMinX()) / 2 / s, (b.getMaxY() - b.getMinY()) / 2 / s,
                        (b.getMaxZ() - b.getMinZ()) / 2 / s, 0.012f)) {
            return;
        }
        move(id, new Point3f(nx, ny, p.z));
    }

    /** An extra small box at a unit-scale centre, outside the seeded lists (a test's own entity). */
    LongEntityID addExtra(float cx, float cy, float cz, float h) {
        return insert(cx, cy, cz, h, h, h);
    }

    /** Move one entity to {@code to} (world units) and tell the index. */
    void moveTo(LongEntityID id, Point3f to) {
        move(id, to);
    }

    /**
     * How the oracle sees a box of half size {@code h} (unit scale) at unit-scale centre: 0 not in the view volume, 1
     * in it and hidden under the dense sampler, 2 visible.
     */
    int classifyDense(float cx, float cy, float cz, float h) {
        prepareBlockers();
        var s = kind.scale;
        var b = new EntityBounds(new Point3f(cx * s, cy * s, cz * s), h * s, h * s, h * s);
        return outsideOnePlane(b) ? 0 : sample(new LongEntityID(-1), b, 33, 257);
    }

    void move(LongEntityID id, Point3f to) {
        var from = truthPosition.get(id);
        var b = truthBounds.get(id);
        float dx = to.x - from.x, dy = to.y - from.y, dz = to.z - from.z;
        truthPosition.put(id, to);
        truthBounds.put(id, new EntityBounds(new Point3f(b.getMinX() + dx, b.getMinY() + dy, b.getMinZ() + dz),
                                             new Point3f(b.getMaxX() + dx, b.getMaxY() + dy, b.getMaxZ() + dz)));
        index.updateEntity(id, to, kind.level);
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    // ---- the oracle --------------------------------------------------------------------------------------------

    /** What the oracle says about the current truth and the current camera. */
    record Truth(Set<LongEntityID> inFrustum, Set<LongEntityID> visible) {
        /** In the view volume and hidden by solid occluders: the entities DSOC may cull. */
        Set<LongEntityID> hidden() {
            var h = new HashSet<>(inFrustum);
            h.removeAll(visible);
            return h;
        }
    }

    private List<LongEntityID> blockerIds;
    private double[][]         blockerBoxes;
    private double[]           eyeD;

    private void prepareBlockers() {
        var blockers = new ArrayList<LongEntityID>();
        for (var id : truthBounds.keySet()) {
            if (truthBounds.get(id).volume() > minOccluderVolume) {
                blockers.add(id);
            }
        }
        blockers.sort(Comparator.comparingLong(LongEntityID::getValue));
        blockerIds = blockers;
        blockerBoxes = new double[blockers.size()][];
        for (int i = 0; i < blockers.size(); i++) {
            var b = truthBounds.get(blockers.get(i));
            blockerBoxes[i] = new double[] { b.getMinX(), b.getMinY(), b.getMinZ(), b.getMaxX(), b.getMaxY(),
                                             b.getMaxZ() };
        }
        eyeD = new double[] { eye.x, eye.y, eye.z };
    }

    Truth truth() {
        prepareBlockers();
        var inFrustum = new HashSet<LongEntityID>();
        var visible = new HashSet<LongEntityID>();
        for (var id : truthBounds.keySet()) {
            var b = truthBounds.get(id);
            if (outsideOnePlane(b)) {
                continue;
            }
            var r = sample(id, b, 5, 5);
            if (r != 0) {
                inFrustum.add(id);
            }
            if (r == 2) {
                visible.add(id);
            }
        }
        return new Truth(inFrustum, visible);
    }

    /** The dense check: 33 x 33 per camera-facing face, 257 along each edge, and the corners. */
    boolean denseVisible(LongEntityID id) {
        if (blockerIds == null) {
            prepareBlockers();
        }
        var b = truthBounds.get(id);
        return !outsideOnePlane(b) && sample(id, b, 33, 257) == 2;
    }

    /** Re-read the truth for a new frame before {@link #denseVisible} (blockers move). */
    void refresh() {
        prepareBlockers();
    }

    /** True when all eight corners lie outside one plane of the view volume: no point of the box is in it. */
    private boolean outsideOnePlane(EntityBounds b) {
        double[][] c = new double[8][];
        int k = 0;
        for (int i = 0; i < 2; i++) {
            for (int j = 0; j < 2; j++) {
                for (int l = 0; l < 2; l++) {
                    c[k++] = clipD(i == 0 ? b.getMinX() : b.getMaxX(), j == 0 ? b.getMinY() : b.getMaxY(),
                                   l == 0 ? b.getMinZ() : b.getMaxZ());
                }
            }
        }
        for (int plane = 0; plane < 6; plane++) {
            boolean allOut = true;
            for (var v : c) {
                if (!planeOut(v, plane)) {
                    allOut = false;
                    break;
                }
            }
            if (allOut) {
                return true;
            }
        }
        return false;
    }

    private static boolean planeOut(double[] v, int plane) {
        return switch (plane) {
            case 0 -> v[0] < -v[3];
            case 1 -> v[0] > v[3];
            case 2 -> v[1] < -v[3];
            case 3 -> v[1] > v[3];
            case 4 -> v[2] < -v[3];
            default -> v[2] > v[3];
        };
    }

    /** Inside the view volume, with a margin that makes the oracle under-report at the boundary. */
    private boolean inView(double x, double y, double z, double margin) {
        var v = clipD(x, y, z);
        double w = v[3] * (1 - margin);
        return v[3] > 0 && Math.abs(v[0]) <= w && Math.abs(v[1]) <= w && Math.abs(v[2]) <= w;
    }

    private double[] clipD(double x, double y, double z) {
        double[] eyeSpace = new double[4];
        double[] out = new double[4];
        double[] v = { x, y, z, 1.0 };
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

    /**
     * 0: no sample inside the view volume; 1: some sample inside, none unobstructed; 2: some sample inside and
     * unobstructed. {@code grid} samples per axis on each camera-facing face; {@code edge} per edge (0 for none).
     */
    private int sample(LongEntityID self, EntityBounds b, int grid, int edge) {
        double[] lo = { b.getMinX(), b.getMinY(), b.getMinZ() };
        double[] hi = { b.getMaxX(), b.getMaxY(), b.getMaxZ() };
        boolean any = false;
        double[] p = new double[3];
        int lastBlocker = 0;
        if (lo[0] == hi[0] && lo[1] == hi[1] && lo[2] == hi[2]) {
            // A point: the entity has no extent.
            if (!inView(lo[0], lo[1], lo[2], 0)) {
                return 0;
            }
            return inView(lo[0], lo[1], lo[2], 1e-3) && firstClearBlocker(self, lo, 0) < 0 ? 2 : 1;
        }
        for (int axis = 0; axis < 3; axis++) {
            for (int side = 0; side < 2; side++) {
                double plane = side == 0 ? lo[axis] : hi[axis];
                boolean facing = side == 0 ? eyeD[axis] <= plane : eyeD[axis] >= plane;
                int a1 = (axis + 1) % 3, a2 = (axis + 2) % 3;
                for (int i = 0; i < grid; i++) {
                    for (int j = 0; j < grid; j++) {
                        p[axis] = plane;
                        p[a1] = lo[a1] + (hi[a1] - lo[a1]) * i / (grid - 1);
                        p[a2] = lo[a2] + (hi[a2] - lo[a2]) * j / (grid - 1);
                        if (!inView(p[0], p[1], p[2], 1e-3)) {
                            if (!any && inView(p[0], p[1], p[2], 0)) {
                                any = true;
                            }
                            continue;
                        }
                        any = true;
                        if (!facing) {
                            continue;
                        }
                        lastBlocker = firstClearBlocker(self, p, lastBlocker);
                        if (lastBlocker < 0) {
                            return 2;
                        }
                    }
                }
            }
        }
        if (edge > 0) {
            // The twelve edges, corners included. An edge can be seen only when one of the two faces that meet at it
            // is turned to the camera.
            for (int axis = 0; axis < 3; axis++) {
                int a1 = (axis + 1) % 3, a2 = (axis + 2) % 3;
                for (int c = 0; c < 4; c++) {
                    int s1 = c & 1, s2 = (c >> 1) & 1;
                    p[a1] = s1 == 0 ? lo[a1] : hi[a1];
                    p[a2] = s2 == 0 ? lo[a2] : hi[a2];
                    boolean facing = turned(a1, s1, lo, hi) || turned(a2, s2, lo, hi);
                    for (int i = 0; i < edge; i++) {
                        p[axis] = lo[axis] + (hi[axis] - lo[axis]) * i / (edge - 1);
                        if (inView(p[0], p[1], p[2], 1e-3)) {
                            any = true;
                            if (facing) {
                                lastBlocker = firstClearBlocker(self, p, lastBlocker);
                                if (lastBlocker < 0) {
                                    return 2;
                                }
                            }
                        }
                    }
                }
            }
        }
        return any ? 1 : 0;
    }

    /** Is the face of the box on {@code axis}, at its low ({@code side} 0) or high end, turned to the eye? */
    private boolean turned(int axis, int side, double[] lo, double[] hi) {
        return side == 0 ? eyeD[axis] <= lo[axis] : eyeD[axis] >= hi[axis];
    }

    /**
     * -1 when the segment from the eye to {@code p} is clear of every other occluder, else the index of a blocker
     * (the next call tries it first: one blocker usually hides a whole box).
     */
    private int firstClearBlocker(LongEntityID self, double[] p, int tryFirst) {
        if (tryFirst >= 0 && tryFirst < blockerBoxes.length && !blockerIds.get(tryFirst).equals(self)
            && segmentHitsBox(eyeD, p, blockerBoxes[tryFirst])) {
            return tryFirst;
        }
        for (int i = 0; i < blockerBoxes.length; i++) {
            if (!blockerIds.get(i).equals(self) && segmentHitsBox(eyeD, p, blockerBoxes[i])) {
                return i;
            }
        }
        return -1;
    }

    /** Does the open segment from {@code from} to {@code to} pass through the interior of the box? */
    static boolean segmentHitsBox(double[] from, double[] to, double[] box) {
        double tMin = 0, tMax = 1 - 1e-6;
        for (int a = 0; a < 3; a++) {
            double d = to[a] - from[a];
            double lo = box[a], hi = box[a + 3];
            if (Math.abs(d) < 1e-12) {
                if (from[a] <= lo || from[a] >= hi) {
                    return false;
                }
            } else {
                double t1 = (lo - from[a]) / d, t2 = (hi - from[a]) / d;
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

    static float[] viewMatrix(Point3f eye, Point3f center, Vector3f up) {
        var f = new Vector3f(center.x - eye.x, center.y - eye.y, center.z - eye.z);
        f.normalize();
        var s = new Vector3f();
        s.cross(f, up);
        s.normalize();
        var u = new Vector3f();
        u.cross(s, f);
        var e = new Vector3f(eye);
        return new float[] { s.x, s.y, s.z, -s.dot(e), u.x, u.y, u.z, -u.dot(e), -f.x, -f.y, -f.z, f.dot(e), 0, 0, 0,
                             1 };
    }

    static float[] viewMatrix(Point3f eye, Point3f center) {
        return viewMatrix(eye, center, new Vector3f(0, 1, 0));
    }

    static float[] perspective(float fovyDegrees, float aspect, float near, float far) {
        float f = (float) (1.0 / Math.tan(Math.toRadians(fovyDegrees) / 2.0));
        return new float[] { f / aspect, 0, 0, 0, 0, f, 0, 0, 0, 0, (far + near) / (near - far),
                             2f * far * near / (near - far), 0, 0, -1, 0 };
    }

    static float[] transpose(float[] m) {
        var t = new float[16];
        for (int i = 0; i < 4; i++) {
            for (int j = 0; j < 4; j++) {
                t[j * 4 + i] = m[i * 4 + j];
            }
        }
        return t;
    }

    /** Clip-space {@code [x, y, z, w]} of {@code p} under the current camera, with the row-major matrices above. */
    float[] clip(Point3f p) {
        var d = clipD(p.x, p.y, p.z);
        return new float[] { (float) d[0], (float) d[1], (float) d[2], (float) d[3] };
    }

    /** Is {@code p} inside the view volume by the camera matrices (the independent half of the frustum agreement)? */
    boolean inViewByMatrices(Point3f p, double margin) {
        return inView(p.x, p.y, p.z, margin);
    }

    /** Apply the moves the index asked for: each requested entity is updated to the position the scene holds. */
    int flushRequestedUpdates() {
        var wanted = index.getEntitiesNeedingUpdate();
        for (var id : wanted) {
            index.updateEntity(id, truthPosition.get(id), kind.level);
        }
        return wanted.size();
    }
}
