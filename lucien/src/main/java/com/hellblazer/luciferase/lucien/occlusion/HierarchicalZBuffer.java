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

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import javax.vecmath.Point3f;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Hierarchical Z-Buffer for efficient occlusion culling.
 * Uses a pyramid of depth buffers at different resolutions to quickly test
 * occlusion of bounding volumes.
 *
 * @author hal.hildebrand
 */
public class HierarchicalZBuffer {
    
    private int width;
    private int height;
    private int levels;
    private float[][] zBuffers;
    private final ReadWriteLock lock = new ReentrantReadWriteLock();
    
    // Clock injection for deterministic testing
    private volatile Clock clock = Clock.system();

    // Adaptive sizing support
    private AdaptiveZBufferConfig.DimensionConfig currentConfig;
    private volatile long lastAdaptationTime = 0;
    private static final long ADAPTATION_COOLDOWN_MS = 5000; // 5 seconds between adaptations
    
    // Camera parameters
    private float[] viewMatrix = new float[16];
    private float[] projectionMatrix = new float[16];
    private float[] viewProjectionMatrix = new float[16];

    /** Corners at or behind the eye plane ({@code clip w} not above this) have no screen position. */
    private static final float MIN_CLIP_W = 1e-6f;
    /**
     * An entity is hidden only when its nearest corner is deeper than the occluder by more than this, in viewport
     * depth units: rounding in the float depths must not decide a close call towards "hidden".
     */
    private static final float DEPTH_MARGIN = 1e-5f;
    /**
     * Pixels the inscribed rectangle of an occluder face is pulled in from the face's edges, and an occludee's
     * rectangle is widened, for float rounding. This is the floor: rounding error grows with the size of the
     * coordinates (a face near the near plane reaches 1e4 to 1e5 pixels), so {@link #slackFor} raises it to a multiple
     * of the float spacing at the largest coordinate.
     */
    private static final float EDGE_INSET = 1e-3f;
    /** Screen coordinates beyond this (pixels) are not trusted: the box is neither rendered nor tested as hidden. */
    private static final float MAX_SCREEN_COORD = 1e6f;

    /** The rounding slack, in pixels, for coordinates up to {@code maxAbs}. */
    static float slackFor(float maxAbs) {
        return Math.max(EDGE_INSET, 8f * Math.ulp(maxAbs));
    }
    // The eye in world space, from the view matrix, for choosing the face of an occluder that faces the camera.
    private float eyeX, eyeY, eyeZ;
    // The inset of the face being rasterized.
    private float faceInset = EDGE_INSET;

    // Scratch for renderOccluder, which runs under the write lock: the box's eight projected corners and the quad of
    // the face being rasterized.
    private final float[] cornerX = new float[8], cornerY = new float[8], cornerDepth = new float[8];
    private final float[] quadX = new float[4], quadY = new float[4];
    /**
     * Creates a hierarchical Z-buffer with specified dimensions
     * 
     * @param width Base resolution width
     * @param height Base resolution height
     * @param levels Number of hierarchy levels
     */
    public HierarchicalZBuffer(int width, int height, int levels) {
        this.currentConfig = new AdaptiveZBufferConfig.DimensionConfig(width, height, levels);
        initializeBuffers(currentConfig);
    }
    
    /**
     * Creates a hierarchical Z-buffer with adaptive configuration
     * 
     * @param config Dimension configuration
     */
    public HierarchicalZBuffer(AdaptiveZBufferConfig.DimensionConfig config) {
        this.currentConfig = config;
        initializeBuffers(config);
    }
    
    /**
     * Inject a clock for deterministic testing.
     *
     * @param clock the clock to use; must not be null
     */
    public void setClock(Clock clock) {
        this.clock = java.util.Objects.requireNonNull(clock, "clock cannot be null");
    }

    /**
     * Initialize Z-buffers with given configuration
     */
    private void initializeBuffers(AdaptiveZBufferConfig.DimensionConfig config) {
        this.width = config.width;
        this.height = config.height;
        this.levels = config.levels;
        
        // Allocate buffers for each level
        this.zBuffers = new float[levels][];
        
        int w = width;
        int h = height;
        for (int level = 0; level < levels; level++) {
            zBuffers[level] = new float[w * h];
            // Initialize to far plane
            for (int i = 0; i < w * h; i++) {
                zBuffers[level][i] = 1.0f;
            }
            
            // Halve resolution for next level
            w = Math.max(1, w / 2);
            h = Math.max(1, h / 2);
        }
    }
    
    /**
     * Updates camera matrices.
     *
     * <p>Both matrices are 4x4 in ROW-MAJOR layout ({@code m[row*4+col]}) with
     * GL-style clip semantics: in-frustum geometry projects to clip {@code w > 0}
     * and NDC z in [-1, 1] (near plane → -1, far plane → +1). Column-major (OpenGL
     * memory-layout) matrices must be transposed before being passed in.
     *
     * <p>{@code nearPlane} and {@code farPlane} are not used: the near and far planes are the ones the projection
     * matrix carries (NDC z in [-1, 1]), and the Z-buffer reads them from there.
     */
    public void updateCamera(float[] viewMatrix, float[] projectionMatrix,
                           float nearPlane, float farPlane) {
        lock.writeLock().lock();
        try {
            System.arraycopy(viewMatrix, 0, this.viewMatrix, 0, 16);
            System.arraycopy(projectionMatrix, 0, this.projectionMatrix, 0, 16);
            // Compute view-projection matrix
            multiplyMatrices(projectionMatrix, viewMatrix, viewProjectionMatrix);
            // eye = -R^T t for a view matrix [R | t] (rows 0 to 2): the point the view maps to the origin.
            final float[] v = this.viewMatrix;
            eyeX = -(v[0] * v[3] + v[4] * v[7] + v[8] * v[11]);
            eyeY = -(v[1] * v[3] + v[5] * v[7] + v[9] * v[11]);
            eyeZ = -(v[2] * v[3] + v[6] * v[7] + v[10] * v[11]);
        } finally {
            lock.writeLock().unlock();
        }
    }
    
    /**
     * Clears all Z-buffer levels
     */
    public void clear() {
        lock.writeLock().lock();
        try {
            for (int level = 0; level < levels; level++) {
                for (int i = 0; i < zBuffers[level].length; i++) {
                    zBuffers[level][i] = 1.0f;
                }
            }
        } finally {
            lock.writeLock().unlock();
        }
    }
    
    /**
     * Tests if a bounding volume is provably hidden behind what has been rendered into the buffer.
     *
     * <p>The test is conservative: it answers {@code true} only when every pixel the box can cover holds an
     * occluder depth that is nearer than the box's nearest corner. Any corner at or behind the eye plane
     * ({@code clip w <= 0}), a box whose screen rectangle misses the viewport, and any pixel no occluder covers all
     * answer {@code false} (Luciferase-8znoq.71).
     *
     * @param bounds The bounds to test
     * @return true if the bounds are occluded
     */
    public boolean isOccluded(EntityBounds bounds) {
        lock.readLock().lock();
        try {
            final float minX = bounds.getMinX(), minY = bounds.getMinY(), minZ = bounds.getMinZ();
            final float maxX = bounds.getMaxX(), maxY = bounds.getMaxY(), maxZ = bounds.getMaxZ();
            float loX = Float.MAX_VALUE, loY = Float.MAX_VALUE, nearZ = Float.MAX_VALUE;
            float hiX = -Float.MAX_VALUE, hiY = -Float.MAX_VALUE;
            float maxAbs = 0f;
            for (int i = 0; i < 8; i++) {
                final float x = (i & 1) == 0 ? minX : maxX;
                final float y = (i & 2) == 0 ? minY : maxY;
                final float z = (i & 4) == 0 ? minZ : maxZ;
                final float[] m = viewProjectionMatrix;
                final float w = m[12] * x + m[13] * y + m[14] * z + m[15];
                if (!(w > MIN_CLIP_W)) {
                    return false; // not wholly in front of the eye: cannot be bounded on screen
                }
                final float px = ((m[0] * x + m[1] * y + m[2] * z + m[3]) / w + 1.0f) * 0.5f * width;
                final float py = ((m[4] * x + m[5] * y + m[6] * z + m[7]) / w + 1.0f) * 0.5f * height;
                final float depth = ((m[8] * x + m[9] * y + m[10] * z + m[11]) / w + 1.0f) * 0.5f;
                loX = Math.min(loX, px);
                hiX = Math.max(hiX, px);
                loY = Math.min(loY, py);
                hiY = Math.max(hiY, py);
                nearZ = Math.min(nearZ, depth);
                maxAbs = Math.max(maxAbs, Math.max(Math.abs(px), Math.abs(py)));
            }
            if (!(maxAbs <= MAX_SCREEN_COORD)) {
                return false; // coordinates this large carry no precision: prove nothing
            }
            final float slack = slackFor(maxAbs);
            if (hiX + slack < 0 || hiY + slack < 0 || loX - slack >= width || loY - slack >= height) {
                return false; // outside the viewport: nothing here says it is hidden
            }
            // Every pixel the box can touch, rounded outward and widened by the rounding slack.
            final int pxMin = Math.max(0, (int) Math.floor(loX - slack));
            final int pyMin = Math.max(0, (int) Math.floor(loY - slack));
            final int pxMax = Math.min(width - 1, (int) Math.floor(hiX + slack));
            final int pyMax = Math.min(height - 1, (int) Math.floor(hiY + slack));
            final int level = chooseLevelForRect(pxMax - pxMin + 1, pyMax - pyMin + 1);
            return testOcclusionAtLevel(pxMin, pyMin, pxMax, pyMax, nearZ, level);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Renders a solid box as an occluder.
     *
     * <p>Only what the box is sure to cover is written, with the depth by which it is sure to cover it: for each
     * axis, the one of the two opposite faces that is nearer the camera is projected, and the pixels lying wholly
     * inside that face's screen quadrilateral get the face's <em>deepest</em> corner depth. A pixel inside the face
     * is covered by the box at a depth no greater than that value, so anything nearer than the stored depth is not
     * hidden by it and anything deeper is. The earlier rasterizer wrote the box's nearest corner depth over the
     * whole screen rectangle of the box, which marks the corners of the rectangle (outside the box's silhouette) and
     * the deep part of a slanted face as covered at the nearest depth, and drops entities that can be seen
     * (Luciferase-8znoq.71). A face with a corner at or behind the eye plane, nearer than the near plane or beyond
     * the far plane is skipped.
     *
     * @param bounds The bounds of the occluder
     */
    public void renderOccluder(EntityBounds bounds) {
        lock.writeLock().lock();
        try {
            final float[] m = viewProjectionMatrix;
            final float[] cx = cornerX, cy = cornerY, cz = cornerDepth;
            final float minX = bounds.getMinX(), minY = bounds.getMinY(), minZ = bounds.getMinZ();
            final float maxX = bounds.getMaxX(), maxY = bounds.getMaxY(), maxZ = bounds.getMaxZ();
            float maxAbs = 0f;
            for (int i = 0; i < 8; i++) {
                final float x = (i & 1) == 0 ? minX : maxX;
                final float y = (i & 2) == 0 ? minY : maxY;
                final float z = (i & 4) == 0 ? minZ : maxZ;
                final float w = m[12] * x + m[13] * y + m[14] * z + m[15];
                if (!(w > MIN_CLIP_W)) {
                    // A corner at or behind the eye plane: its projection is not a point of the screen. Faces that
                    // do not use it would still be sound, but a box that reaches the eye plane is the camera's
                    // neighbour, not an occluder worth the care.
                    cx[i] = Float.NaN;
                    continue;
                }
                cx[i] = ((m[0] * x + m[1] * y + m[2] * z + m[3]) / w + 1.0f) * 0.5f * width;
                cy[i] = ((m[4] * x + m[5] * y + m[6] * z + m[7]) / w + 1.0f) * 0.5f * height;
                cz[i] = ((m[8] * x + m[9] * y + m[10] * z + m[11]) / w + 1.0f) * 0.5f;
                maxAbs = Math.max(maxAbs, Math.max(Math.abs(cx[i]), Math.abs(cy[i])));
            }
            if (!(maxAbs <= MAX_SCREEN_COORD)) {
                return; // coordinates this large carry no precision: render nothing
            }
            faceInset = slackFor(maxAbs);
            final float[] lo = { minX, minY, minZ }, hi = { maxX, maxY, maxZ };
            final float[] eye = { eyeX, eyeY, eyeZ };
            int dirtyMinX = Integer.MAX_VALUE, dirtyMinY = Integer.MAX_VALUE;
            int dirtyMaxX = -1, dirtyMaxY = -1;
            for (int axis = 0; axis < 3; axis++) {
                final int b = (axis + 1) % 3, c = (axis + 2) % 3;
                int bestSide = -1;
                float bestDepth = Float.MAX_VALUE;
                // The face turned to the eye covers the most of the silhouette. With the eye between the two face
                // planes neither is turned to it, and the nearer face by mean depth is used; any face of a convex
                // box is sound (a pixel inside a face quad is covered by the box at no more than the face's deepest
                // corner depth), the choice is only about how much gets covered.
                final int facing = eye[axis] < lo[axis] ? 0 : eye[axis] > hi[axis] ? 1 : -1;
                for (int side = 0; side < 2; side++) {
                    if (facing >= 0 && side != facing) {
                        continue;
                    }
                    float sum = 0;
                    boolean usable = true;
                    for (int k = 0; k < 4; k++) {
                        final int corner = faceCorner(axis, b, c, side, k);
                        if (Float.isNaN(cx[corner])) {
                            usable = false;
                            break;
                        }
                        sum += cz[corner];
                    }
                    if (usable && sum < bestDepth) {
                        bestDepth = sum;
                        bestSide = side;
                    }
                }
                if (bestSide < 0) {
                    continue;
                }
                final long dirty = rasterizeFace(axis, b, c, bestSide);
                if (dirty >= 0) {
                    dirtyMinX = Math.min(dirtyMinX, (int) (dirty >>> 48) & 0xFFFF);
                    dirtyMinY = Math.min(dirtyMinY, (int) (dirty >>> 32) & 0xFFFF);
                    dirtyMaxX = Math.max(dirtyMaxX, (int) (dirty >>> 16) & 0xFFFF);
                    dirtyMaxY = Math.max(dirtyMaxY, (int) dirty & 0xFFFF);
                }
            }
            if (dirtyMaxX >= 0) {
                updateHierarchyRegion(dirtyMinX, dirtyMinY, dirtyMaxX, dirtyMaxY);
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** The k-th corner (cyclic order around the face) of the face on {@code side} of {@code axis}. */
    private static int faceCorner(int axis, int b, int c, int side, int k) {
        final int bb = (k == 1 || k == 2) ? 1 : 0;
        final int cc = k >= 2 ? 1 : 0;
        return (side << axis) | (bb << b) | (cc << c);
    }

    /**
     * Writes the face's deepest corner depth into every pixel that lies wholly inside the face's screen quadrilateral.
     *
     * @return the written pixel rectangle packed as {@code minX << 48 | minY << 32 | maxX << 16 | maxY}, or -1 when
     *         nothing was written
     */
    private long rasterizeFace(int axis, int b, int c, int side) {
        final float[] qx = quadX, qy = quadY;
        float depth = -Float.MAX_VALUE, loY = Float.MAX_VALUE, hiY = -Float.MAX_VALUE;
        for (int k = 0; k < 4; k++) {
            final int corner = faceCorner(axis, b, c, side, k);
            qx[k] = cornerX[corner];
            qy[k] = cornerY[corner];
            depth = Math.max(depth, cornerDepth[corner]);
            if (cornerDepth[corner] < 0f) {
                return -1L; // nearer than the near plane: a renderer clips it away, so it hides nothing here
            }
            loY = Math.min(loY, qy[k]);
            hiY = Math.max(hiY, qy[k]);
        }
        if (depth >= 1.0f) {
            return -1L; // reaches the far plane: nothing can be proven behind it
        }
        final int rowMin = Math.max(0, (int) Math.ceil(loY + faceInset));
        final int rowMax = Math.min(height - 1, (int) Math.floor(hiY - faceInset) - 1);
        final float[] base = zBuffers[0];
        int minPx = Integer.MAX_VALUE, maxPx = -1, minPy = Integer.MAX_VALUE, maxPy = -1;
        for (int row = rowMin; row <= rowMax; row++) {
            // The row of pixels spans y in [row, row + 1]; the quad's cross section is convex, so its left edge is
            // convex in y and its right edge concave: the interval common to the whole row is the intersection of
            // the intervals at the row's two ends.
            if (!crossSection(qx, qy, row, 0) || !crossSection(qx, qy, row + 1, 1)) {
                continue;
            }
            final float left = Math.max(sectionLo[0], sectionLo[1]);
            final float right = Math.min(sectionHi[0], sectionHi[1]);
            final int first = Math.max(0, (int) Math.ceil(left + faceInset));
            final int last = Math.min(width - 1, (int) Math.floor(right - faceInset) - 1);
            if (first > last) {
                continue;
            }
            final int rowBase = row * width;
            for (int x = first; x <= last; x++) {
                if (depth < base[rowBase + x]) {
                    base[rowBase + x] = depth;
                }
            }
            minPx = Math.min(minPx, first);
            maxPx = Math.max(maxPx, last);
            minPy = Math.min(minPy, row);
            maxPy = Math.max(maxPy, row);
        }
        if (maxPx < 0) {
            return -1L;
        }
        return ((long) minPx << 48) | ((long) minPy << 32) | ((long) maxPx << 16) | (long) maxPy;
    }

    // The two cross sections of a face's quad computed for one row (the row's top and bottom edges).
    private final float[] sectionLo = new float[2];
    private final float[] sectionHi = new float[2];

    /**
     * The x interval where the horizontal line {@code y} cuts the convex quad, stored in {@code slot} of
     * {@link #sectionLo}/{@link #sectionHi}.
     */
    private boolean crossSection(float[] qx, float[] qy, float y, int slot) {
        float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE;
        for (int k = 0; k < 4; k++) {
            final int n = (k + 1) & 3;
            final float y0 = qy[k], y1 = qy[n];
            if ((y0 <= y && y <= y1) || (y1 <= y && y <= y0)) {
                if (y0 == y1) {
                    lo = Math.min(lo, Math.min(qx[k], qx[n]));
                    hi = Math.max(hi, Math.max(qx[k], qx[n]));
                } else {
                    final float x = qx[k] + (y - y0) * (qx[n] - qx[k]) / (y1 - y0);
                    lo = Math.min(lo, x);
                    hi = Math.max(hi, x);
                }
            }
        }
        if (lo > hi) {
            return false;
        }
        sectionLo[slot] = lo;
        sectionHi[slot] = hi;
        return true;
    }

    /**
     * Builds the whole Z-pyramid from the base level.
     * Acquires writeLock so external callers (e.g. HierarchicalOcclusionCuller.endFrame)
     * are safe; ReentrantReadWriteLock re-entry keeps the renderOccluder→updateHierarchy
     * path safe (renderOccluder already holds writeLock).
     */
    public void updateHierarchy() {
        lock.writeLock().lock();
        try {
            updateHierarchyRegion(0, 0, width - 1, height - 1);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Rebuilds the cells of every coarser level that cover the base-level pixel rectangle (inclusive). A cell holds
     * the deepest (largest) base depth among the base pixels that {@link #levelCoord} maps to it, so a coarse test
     * never claims a pixel is covered by something nearer than it is. Caller must hold writeLock.
     */
    private void updateHierarchyRegion(int x0, int y0, int x1, int y1) {
        final float[] base = zBuffers[0];
        for (int level = 1; level < levels; level++) {
            final int lw = getWidthAtLevel(level);
            final int lh = getHeightAtLevel(level);
            final float[] dst = zBuffers[level];
            final int cellX0 = levelCoord(x0, lw, width), cellX1 = levelCoord(x1, lw, width);
            final int cellY0 = levelCoord(y0, lh, height), cellY1 = levelCoord(y1, lh, height);
            for (int cy = cellY0; cy <= cellY1; cy++) {
                final int srcY0 = firstBaseCoord(cy, lh, height);
                final int srcY1 = firstBaseCoord(cy + 1, lh, height) - 1;
                for (int cx = cellX0; cx <= cellX1; cx++) {
                    final int srcX0 = firstBaseCoord(cx, lw, width);
                    final int srcX1 = firstBaseCoord(cx + 1, lw, width) - 1;
                    float deepest = 0.0f;
                    for (int y = srcY0; y <= srcY1; y++) {
                        final int rowBase = y * width;
                        for (int x = srcX0; x <= srcX1; x++) {
                            deepest = Math.max(deepest, base[rowBase + x]);
                        }
                    }
                    dst[cy * lw + cx] = deepest;
                }
            }
        }
    }

    /** The level cell that base coordinate {@code coord} falls in: {@code coord * levelDim / baseDim}. */
    private static int levelCoord(int coord, int levelDim, int baseDim) {
        return Math.min(levelDim - 1, (int) ((long) coord * levelDim / baseDim));
    }

    /** The first base coordinate that {@link #levelCoord} maps to {@code cell} or beyond. */
    private static int firstBaseCoord(int cell, int levelDim, int baseDim) {
        return (int) (((long) cell * baseDim + levelDim - 1) / levelDim);
    }

    /**
     * Gets buffer width at specified level
     */
    public int getWidthAtLevel(int level) {
        int w = width;
        for (int i = 0; i < level; i++) {
            w = Math.max(1, w / 2);
        }
        return w;
    }
    
    /**
     * Gets buffer height at specified level
     */
    public int getHeightAtLevel(int level) {
        int h = height;
        for (int i = 0; i < level; i++) {
            h = Math.max(1, h / 2);
        }
        return h;
    }
    
    /**
     * Chooses appropriate hierarchy level for a screen rectangle of the given size in base pixels.
     */
    private int chooseLevelForRect(int rectWidth, int rectHeight) {
        final int size = Math.max(rectWidth, rectHeight);

        // Use higher levels for smaller objects
        int level = 0;
        int threshold = Math.min(this.width, this.height) / 4;

        while (level < levels - 1 && size < threshold) {
            level++;
            threshold /= 2;
        }

        return level;
    }

    /**
     * Tests occlusion at the given level: true when every cell the pixel rectangle maps to holds an occluder depth
     * that is nearer than {@code nearZ} by more than {@link #DEPTH_MARGIN}. A cell nothing has been rendered into
     * holds the far-plane depth 1.0 and never occludes.
     *
     * <p>Level coordinates are derived by proportional mapping ({@link #levelCoord}), matching the floor-halving of
     * {@link #getWidthAtLevel}/{@link #getHeightAtLevel} for non-power-of-two base dimensions.
     */
    private boolean testOcclusionAtLevel(int pxMin, int pyMin, int pxMax, int pyMax, float nearZ, int level) {
        final int levelWidth = getWidthAtLevel(level);
        final int levelHeight = getHeightAtLevel(level);
        final float[] buffer = zBuffers[level];
        final int minX = levelCoord(pxMin, levelWidth, width), maxX = levelCoord(pxMax, levelWidth, width);
        final int minY = levelCoord(pyMin, levelHeight, height), maxY = levelCoord(pyMax, levelHeight, height);
        for (int y = minY; y <= maxY; y++) {
            for (int x = minX; x <= maxX; x++) {
                final float stored = buffer[y * levelWidth + x];
                if (stored >= 1.0f || nearZ < stored + DEPTH_MARGIN) {
                    return false; // uncovered, or not provably behind what covers it
                }
            }
        }
        return true;
    }

    /**
     * Matrix multiplication: result = a * b
     */
    private void multiplyMatrices(float[] a, float[] b, float[] result) {
        for (int i = 0; i < 4; i++) {
            for (int j = 0; j < 4; j++) {
                float sum = 0;
                for (int k = 0; k < 4; k++) {
                    sum += a[i * 4 + k] * b[k * 4 + j];
                }
                result[i * 4 + j] = sum;
            }
        }
    }
    
    /**
     * Adapt Z-buffer resolution based on effectiveness and memory pressure
     * 
     * @param effectiveness Current occlusion effectiveness (0.0 - 1.0)
     * @param memoryPressure Current memory pressure (0.0 - 1.0)
     * @return true if buffer was resized
     */
    public boolean adaptResolution(double effectiveness, double memoryPressure) {
        // Fast pre-check outside lock: only reads lastAdaptationTime (not currentConfig)
        long currentTime = clock.currentTimeMillis();
        if (currentTime - lastAdaptationTime < ADAPTATION_COOLDOWN_MS) {
            return false;
        }

        // Acquire write lock; re-read currentConfig under lock to avoid stale-read race
        lock.writeLock().lock();
        try {
            currentTime = clock.currentTimeMillis();
            if (currentTime - lastAdaptationTime < ADAPTATION_COOLDOWN_MS) {
                return false;
            }
            var newConfig = AdaptiveZBufferConfig.adaptForEffectiveness(currentConfig, effectiveness, memoryPressure);
            if (newConfig == null || !AdaptiveZBufferConfig.isChangeWorthwhile(currentConfig, newConfig)) {
                return false;
            }
            initializeBuffers(newConfig);
            this.currentConfig = newConfig;
            lastAdaptationTime = currentTime;
            return true;
        } finally {
            lock.writeLock().unlock();
        }
    }
    
    /**
     * Resize buffers to new configuration
     * 
     * @param newConfig New dimension configuration
     */
    public void resizeBuffers(AdaptiveZBufferConfig.DimensionConfig newConfig) {
        lock.writeLock().lock();
        try {
            this.currentConfig = newConfig;
            initializeBuffers(newConfig);
        } finally {
            lock.writeLock().unlock();
        }
    }
    
    /**
     * Get current configuration
     */
    public AdaptiveZBufferConfig.DimensionConfig getCurrentConfig() {
        return currentConfig;
    }
    
    /**
     * Get current memory usage in bytes
     */
    public long getMemoryUsage() {
        return currentConfig.memoryFootprint;
    }
    
    /**
     * Check if buffer can be downscaled (has room for optimization)
     */
    public boolean canDownscale() {
        return AdaptiveZBufferConfig.canDowngrade(currentConfig);
    }
    
    /**
     * Check if buffer can be upscaled (has room for better quality)
     */
    public boolean canUpscale() {
        return AdaptiveZBufferConfig.canUpgrade(currentConfig);
    }
    
}