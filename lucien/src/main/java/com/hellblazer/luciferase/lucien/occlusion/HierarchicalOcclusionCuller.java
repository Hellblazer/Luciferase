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
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.SpatialNodeImpl;
import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.FrustumIntersection;
import com.hellblazer.luciferase.lucien.Plane3D;
import com.hellblazer.luciferase.lucien.entity.Entity;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityID;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Hierarchical occlusion culler that integrates with spatial indices
 * to perform efficient visibility culling using a hierarchical Z-buffer.
 *
 * @author hal.hildebrand
 */
public class HierarchicalOcclusionCuller<Key extends SpatialKey<Key>, ID extends EntityID, Content> {
    
    // Lazily allocated. Safely published through the zBufferActivated volatile: activateZBuffer()
    // writes this.zBuffer BEFORE this.zBufferActivated = true, so any thread that reads
    // zBufferActivated==true (via isZBufferActive()) sees the fully-constructed zBuffer (Luciferase-b3uz3).
    private HierarchicalZBuffer zBuffer; // Now lazy-initialized
    private final DSOCConfiguration config;
    private final OcclusionStatistics statistics;
    private volatile Clock clock = Clock.system();
    // Comparator removed - front-to-back sorting handled in AbstractSpatialIndex
    private final Set<ID> entitiesNeedingUpdate = ConcurrentHashMap.newKeySet();
    
    // Lazy initialization support
    private final int requestedBufferWidth;
    private final int requestedBufferHeight;
    // renderOccluder runs concurrently (DsocController calls it under a READ lock), so occluderCount
    // and the Z-buffer activation must be thread-safe or two threads can both activate the Z-buffer,
    // the second discarding the first buffer's occluders (Luciferase-b3uz3).
    private final AtomicInteger occluderCount = new AtomicInteger(0);
    /** Occluders (visible entities above the minimum volume) a scene must show before the Z-buffer is allocated. */
    static final int MIN_OCCLUDERS_FOR_ACTIVATION = 3;
    private volatile boolean zBufferActivated = false;

    /**
     * Culls that may hold a frame (a Z-buffer of their own) at once. A frame is a whole buffer with its camera
     * matrices and scratch, so the number of frames bounds the memory the culler holds: this many buffers, whatever
     * the number of threads. A cull that finds all of them taken waits for one.
     */
    static final int DEFAULT_MAX_FRAMES = 4;
    private volatile Semaphore frameSlots;
    private final ArrayDeque<HierarchicalZBuffer> idleBuffers = new ArrayDeque<>();
    
    /**
     * Creates a hierarchical occlusion culler with lazy Z-buffer initialization
     * 
     * @param bufferWidth Z-buffer width (used when activated)
     * @param bufferHeight Z-buffer height (used when activated)
     * @param config DSOC configuration
     */
    public HierarchicalOcclusionCuller(int bufferWidth, int bufferHeight, DSOCConfiguration config) {
        this(bufferWidth, bufferHeight, config, DEFAULT_MAX_FRAMES);
    }

    /** As above, with the number of culls that may hold a frame at once (tests). */
    HierarchicalOcclusionCuller(int bufferWidth, int bufferHeight, DSOCConfiguration config, int maxFrames) {
        if (maxFrames < 1) {
            throw new IllegalArgumentException("maxFrames must be at least 1: " + maxFrames);
        }
        this.frameSlots = new Semaphore(maxFrames);
        this.requestedBufferWidth = bufferWidth;
        this.requestedBufferHeight = bufferHeight;
        this.config = config;
        this.statistics = new OcclusionStatistics();
        this.zBuffer = null; // Lazy initialization
        // Front-to-back comparator removed - handled in AbstractSpatialIndex
    }

    /**
     * Injects a clock for deterministic time control (primarily for testing).
     *
     * @param clock the clock to use for frame timing; must support {@code nanoTime()}
     */
    public void setClock(Clock clock) {
        this.clock = clock;
        this.statistics.setClock(clock);
        if (this.zBuffer != null) {
            this.zBuffer.setClock(clock);
        }
        synchronized (idleBuffers) {
            idleBuffers.forEach(b -> b.setClock(clock));
        }
    }

    /**
     * Tests if a node is occluded
     * 
     * @param nodeBounds The bounds of the node
     * @return true if the node is occluded
     */
    public boolean isNodeOccluded(EntityBounds nodeBounds) {
        if (!config.isEnableNodeOcclusion() || !isZBufferActive()) {
            return false;
        }
        statistics.nodesTested.incrementAndGet();
        boolean occluded = zBuffer.isOccluded(nodeBounds);
        if (occluded) {
            statistics.nodesOccluded.incrementAndGet();
        }
        return occluded;
    }
    
    /**
     * Tests if an entity is occluded
     * 
     * @param entityBounds The bounds of the entity
     * @return true if the entity is occluded
     */
    public boolean isEntityOccluded(EntityBounds entityBounds) {
        if (!config.isEnableEntityOcclusion() || !isZBufferActive()) {
            return false;
        }
        statistics.entitiesTested.incrementAndGet();
        boolean occluded = zBuffer.isOccluded(entityBounds);
        if (occluded) {
            statistics.entitiesOccluded.incrementAndGet();
        }
        return occluded;
    }
    
    /**
     * Renders an occluder
     * 
     * @param bounds The bounds to render as an occluder
     */
    public void renderOccluder(EntityBounds bounds) {
        if (bounds.volume() > config.getMinOccluderVolume()) {
            // Held for the count, the activation and the render, so that beginFrame's reset and clear cannot
            // fall between them: an increment lost to the reset, or an occluder rendered into a buffer that
            // has just been cleared for the next frame (Luciferase-kcoc0). The Z-buffer serializes its own
            // renderOccluder calls on its write lock, so callers did not run in parallel here before either.
            // The same monitor makes the activation exactly-once: a second activateZBuffer() would replace
            // this.zBuffer and discard the occluders already rendered into the first (Luciferase-b3uz3).
            synchronized (this) {
                occluderCount.incrementAndGet();

                if (!zBufferActivated && shouldActivateZBuffer()) {
                    activateZBuffer();
                }

                if (isZBufferActive()) {
                    zBuffer.renderOccluder(bounds);
                    statistics.occludersRendered.incrementAndGet();
                }
            }
        }
    }
    
    /**
     * Begin a new frame
     * 
     * @param viewMatrix Camera view matrix
     * @param projectionMatrix Camera projection matrix
     * @param frustum The view frustum
     */
    public void beginFrame(float[] viewMatrix, float[] projectionMatrix, Frustum3D frustum) {
        statistics.beginFrame();

        // The camera update, the clear and the count reset are one step as far as renderOccluder is
        // concerned (Luciferase-kcoc0).
        synchronized (this) {
            // Only update Z-buffer if it's active
            if (isZBufferActive()) {
                zBuffer.updateCamera(viewMatrix, projectionMatrix,
                                   frustum.getNearPlane(), frustum.getFarPlane());
                zBuffer.clear();
            }

            // Reset occluder count for this frame
            occluderCount.set(0);
        }
    }
    
    /** Sets the number of frames that may be open at once; only while none is open (tests). */
    void setMaxFrames(int maxFrames) {
        if (maxFrames < 1) {
            throw new IllegalArgumentException("maxFrames must be at least 1: " + maxFrames);
        }
        frameSlots = new Semaphore(maxFrames);
    }

    /**
     * Opens a frame for one cull: a Z-buffer of its own (from the idle ones, or a new one when none is idle and fewer
     * than the maximum are out; otherwise the call waits for a frame to be closed), set to this camera and cleared.
     * Culls that hold different frames do not touch each other's buffer, matrices, scratch or occluder count, so
     * they run side by side. Close the frame when the cull ends. Call it only when the Z-buffer is active.
     * <p>
     * The wait for a free frame is outside any lock a frame holder needs: a cull takes the index's read lock before
     * it opens its frame, so every holder of a frame already holds the read lock and finishes without waiting for
     * anything a waiter holds.
     */
    Frame openFrame(float[] viewMatrix, float[] projectionMatrix, Frustum3D frustum) {
        final Semaphore slots = frameSlots;
        long waited = 0L; // a frame that was free costs no wait, and no clock read
        if (!slots.tryAcquire()) {
            long waitStart = clock.nanoTime();
            slots.acquireUninterruptibly();
            waited = clock.nanoTime() - waitStart;
        }
        HierarchicalZBuffer buffer = null;
        try {
            synchronized (idleBuffers) {
                buffer = idleBuffers.poll();
            }
            if (buffer == null) {
                buffer = new HierarchicalZBuffer(zBuffer.getCurrentConfig());
                buffer.setClock(clock);
            }
            buffer.updateCamera(viewMatrix, projectionMatrix, frustum.getNearPlane(), frustum.getFarPlane());
            buffer.clear();
            return new Frame(buffer, slots, waited, clock.nanoTime());
        } catch (RuntimeException | Error e) {
            if (buffer != null) {
                synchronized (idleBuffers) {
                    idleBuffers.push(buffer);
                }
            }
            slots.release();
            throw e;
        }
    }

    /** One cull's Z-buffer state: the buffer, its camera and the occluders rendered into it. Used by one thread. */
    final class Frame implements AutoCloseable {
        private final HierarchicalZBuffer buffer;
        private final Semaphore            slots;
        private final long                waitedNanos;
        private final long                startNanos;
        private boolean                   closed;

        private Frame(HierarchicalZBuffer buffer, Semaphore slots, long waitedNanos, long startNanos) {
            this.buffer = buffer;
            this.slots = slots;
            this.waitedNanos = waitedNanos;
            this.startNanos = startNanos;
        }

        /** Nanoseconds, on the culler's clock, the cull waited for a frame to be free. */
        long waitedNanos() {
            return waitedNanos;
        }

        boolean isNodeOccluded(EntityBounds nodeBounds) {
            if (!config.isEnableNodeOcclusion()) {
                return false;
            }
            statistics.nodesTested.incrementAndGet();
            boolean occluded = buffer.isOccluded(nodeBounds);
            if (occluded) {
                statistics.nodesOccluded.incrementAndGet();
            }
            return occluded;
        }

        boolean isEntityOccluded(EntityBounds entityBounds) {
            if (!config.isEnableEntityOcclusion()) {
                return false;
            }
            statistics.entitiesTested.incrementAndGet();
            boolean occluded = buffer.isOccluded(entityBounds);
            if (occluded) {
                statistics.entitiesOccluded.incrementAndGet();
            }
            return occluded;
        }

        void renderOccluder(EntityBounds bounds) {
            if (bounds.volume() > config.getMinOccluderVolume()) {
                buffer.renderOccluder(bounds);
                statistics.occludersRendered.incrementAndGet();
            }
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            statistics.endFrame(clock.nanoTime() - startNanos);
            synchronized (idleBuffers) {
                idleBuffers.push(buffer);
            }
            slots.release();
        }
    }

    /**
     * End the current frame
     */
    public void endFrame() {
        // The pyramid is current: renderOccluder rebuilds the cells its pixels touch as it writes them.
        statistics.endFrame();
    }
    
    /**
     * Process TBV visibility
     * 
     * @param tbv The temporal bounding volume
     * @param frustum The view frustum
     * @param currentFrame Current frame number
     * @return true if the TBV is visible
     */
    public boolean isTBVVisible(TemporalBoundingVolume<ID> tbv, Frustum3D frustum, long currentFrame) {
        statistics.tbvsTested.incrementAndGet();
        
        EntityBounds tbvBounds = tbv.getBoundsAtFrame((int) currentFrame);
        
        // Frustum test
        if (!frustum.intersects(tbvBounds)) {
            return false;
        }
        
        // Occlusion test (only if Z-buffer is active)
        if (isZBufferActive() && zBuffer.isOccluded(tbvBounds)) {
            statistics.tbvsOccluded.incrementAndGet();
            return false;
        }
        
        statistics.tbvsVisible.incrementAndGet();
        markEntityForUpdate(tbv.getEntityId());
        return true;
    }
    
    /**
     * Increment entity visible count
     */
    public void incrementEntitiesVisible() {
        statistics.entitiesVisible.incrementAndGet();
    }
    
    /**
     * Increment frustum culled count
     */
    public void incrementFrustumCulled() {
        statistics.entitiesFrustumCulled.incrementAndGet();
    }
    
    
    /**
     * Gets occlusion statistics
     */
    public Map<String, Object> getStatistics() {
        return statistics.getSnapshot();
    }
    
    /**
     * Resets statistics
     */
    public void resetStatistics() {
        statistics.reset();
    }
    
    // Removed collectFrustumNodes - now using helper methods from AbstractSpatialIndex
    
    // Methods requiring internal access removed - handled in AbstractSpatialIndex
    
    
    
    
    
    
    /**
     * Marks entity for position update
     */
    void markEntityForUpdate(ID entityId) {
        entitiesNeedingUpdate.add(entityId);
    }
    
    /** The entity is gone (removed, replaced or the index cleared): it no longer needs an update. */
    void forgetEntity(ID entityId) {
        entitiesNeedingUpdate.remove(entityId);
    }

    void forgetAllEntities() {
        entitiesNeedingUpdate.clear();
    }

    /**
     * Get entities that need position updates
     * 
     * @return Set of entity IDs needing updates
     */
    public Set<ID> getEntitiesNeedingUpdate() {
        Set<ID> result = new HashSet<>(entitiesNeedingUpdate);
        entitiesNeedingUpdate.clear();
        return result;
    }
    
    
    /**
     * Check if Z-buffer should be activated based on current conditions
     */
    private boolean shouldActivateZBuffer() {
        return occluderCount.get() >= MIN_OCCLUDERS_FOR_ACTIVATION;
    }
    
    /**
     * Activate the Z-buffer with adaptive sizing
     */
    private void activateZBuffer() {
        if (zBufferActivated) {
            return;
        }
        
        // The size the caller asked for (enableDSOC's width and height), limited to what the adaptive
        // configuration supports; adaptResolution may still move it later (Luciferase-8znoq.71).
        var optimalConfig = AdaptiveZBufferConfig.forSize(requestedBufferWidth, requestedBufferHeight);
        
        this.zBuffer = new HierarchicalZBuffer(optimalConfig);
        this.zBuffer.setClock(this.clock);
        synchronized (idleBuffers) {
            idleBuffers.push(this.zBuffer); // the first frame uses the buffer the culler was activated with
        }
        this.zBufferActivated = true;
        
        statistics.zBufferActivations.incrementAndGet();
    }
    
    /**
     * Check if Z-buffer is active and ready for use
     */
    private boolean isZBufferActive() {
        return zBufferActivated && zBuffer != null;
    }
    
    /**
     * Get Z-buffer activation status for external monitoring
     */
    public boolean isActivated() {
        return zBufferActivated;
    }
    
    /**
     * Get current memory usage of Z-buffer
     */
    public long getMemoryUsage() {
        return isZBufferActive() ? zBuffer.getMemoryUsage() : 0;
    }
    
    /**
     * Force Z-buffer activation (for testing or manual control)
     */
    public void forceActivate() {
        // Same exactly-once activation guard as renderOccluder (Luciferase-b3uz3): another activation
        // path must not race renderOccluder and double-allocate the Z-buffer.
        if (!zBufferActivated) {
            synchronized (this) {
                if (!zBufferActivated) {
                    activateZBuffer();
                }
            }
        }
    }

    /**
     * Package-private accessor for the Z-buffer, used in tests to verify clock injection.
     */
    HierarchicalZBuffer getZBuffer() {
        return zBuffer;
    }
    
    /**
     * Occlusion statistics tracking
     */
    private static class OcclusionStatistics {
        final AtomicLong frameCount = new AtomicLong();
        final AtomicLong nodesTested = new AtomicLong();
        final AtomicLong nodesOccluded = new AtomicLong();
        final AtomicLong entitiesTested = new AtomicLong();
        final AtomicLong entitiesFrustumCulled = new AtomicLong();
        final AtomicLong entitiesOccluded = new AtomicLong();
        final AtomicLong entitiesVisible = new AtomicLong();
        final AtomicLong tbvsTested = new AtomicLong();
        final AtomicLong tbvsOccluded = new AtomicLong();
        final AtomicLong tbvsVisible = new AtomicLong();
        final AtomicLong tbvsExpired = new AtomicLong();
        final AtomicLong occludersRendered = new AtomicLong();
        final AtomicLong zBufferActivations = new AtomicLong();
        final AtomicLong deferredUpdates = new AtomicLong();
        final AtomicLong tbvUpdates = new AtomicLong();
        final AtomicLong activeTBVs = new AtomicLong();
        
        private volatile long frameStartTime;
        private final AtomicLong totalFrameTime = new AtomicLong();
        private volatile Clock clock = Clock.system();

        void setClock(Clock clock) {
            this.clock = clock;
        }

        void beginFrame() {
            frameStartTime = clock.nanoTime();
        }

        void endFrame() {
            endFrame(clock.nanoTime() - frameStartTime);
        }

        void endFrame(long frameTime) {
            totalFrameTime.addAndGet(frameTime);
            frameCount.incrementAndGet();
        }
        
        void reset() {
            frameCount.set(0);
            nodesTested.set(0);
            nodesOccluded.set(0);
            entitiesTested.set(0);
            entitiesFrustumCulled.set(0);
            entitiesOccluded.set(0);
            entitiesVisible.set(0);
            tbvsTested.set(0);
            tbvsOccluded.set(0);
            tbvsVisible.set(0);
            tbvsExpired.set(0);
            occludersRendered.set(0);
            totalFrameTime.set(0);
            deferredUpdates.set(0);
            tbvUpdates.set(0);
            activeTBVs.set(0);
        }
        
        Map<String, Object> getSnapshot() {
            Map<String, Object> stats = new HashMap<>();
            long frames = frameCount.get();
            
            stats.put("frameCount", frames);
            stats.put("nodesTested", nodesTested.get());
            stats.put("nodesOccluded", nodesOccluded.get());
            stats.put("entitiesTested", entitiesTested.get());
            stats.put("entitiesFrustumCulled", entitiesFrustumCulled.get());
            stats.put("entitiesOccluded", entitiesOccluded.get());
            stats.put("entitiesVisible", entitiesVisible.get());
            stats.put("tbvsTested", tbvsTested.get());
            stats.put("tbvsOccluded", tbvsOccluded.get());
            stats.put("tbvsVisible", tbvsVisible.get());
            stats.put("tbvsExpired", tbvsExpired.get());
            stats.put("occludersRendered", occludersRendered.get());
            stats.put("deferredUpdates", deferredUpdates.get());
            stats.put("tbvUpdates", tbvUpdates.get());
            stats.put("activeTBVs", activeTBVs.get());
            
            if (frames > 0) {
                stats.put("avgFrameTimeMs", totalFrameTime.get() / frames / 1_000_000.0);
                stats.put("nodeOcclusionRate", (double) nodesOccluded.get() / nodesTested.get());
                stats.put("entityOcclusionRate", (double) entitiesOccluded.get() / entitiesTested.get());
                stats.put("tbvHitRate", (double) tbvsVisible.get() / tbvsTested.get());
            }
            
            return stats;
        }
    }
}