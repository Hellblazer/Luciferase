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

import com.hellblazer.luciferase.lucien.internal.GateAccess;
import com.hellblazer.luciferase.lucien.internal.GatedReadWriteLock;
import com.hellblazer.luciferase.lucien.internal.TimingClocks;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.FrameManager;
import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.FrustumIntersection;
import com.hellblazer.luciferase.lucien.FrustumIntersection.VisibilityType;
import com.hellblazer.luciferase.lucien.SpatialIndexCore;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.cull.FrustumCullProvider;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.internal.ObjectPools;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The Dynamic Scene Occlusion Culling (DSOC) feature object for a spatial index (RDR-008 P1).
 *
 * <p>Owns the DSOC state — configuration, {@link FrameManager}, {@link VisibilityStateManager},
 * {@link HierarchicalOcclusionCuller}, camera matrices, and the performance-monitoring counters that drive auto-
 * disable — and the occlusion-aware frustum cull, the public DSOC lifecycle/statistics API, and the entity-update
 * hooks. It orchestrates the occlusion machinery in this package; it does not reimplement it.
 *
 * <p>The owning {@code AbstractSpatialIndex} façade constructs one of these when DSOC is enabled and delegates its
 * public DSOC API and three integration seams (frustum-cull entry, entity-update visibility/TBV, occlusion-aware
 * node creation) to it. Auto-disable methodology (Luciferase-vdv4p): the {@code > 20%} overhead safety valve does
 * <em>not</em> compare the average DSOC frame against the average non-DSOC frame — those are different query
 * populations (active occlusion frames vs cheap skip frames), which biases the ratio. Instead, on 1 in
 * {@code SHADOW_SAMPLE_INTERVAL} DSOC frames it re-runs the standard cull on the <em>same</em> query and times both;
 * the ratio is computed from those paired same-query measurements only.
 *
 * <p>Shared storage and concurrency come from {@link SpatialIndexCore}; the four façade operations
 * the DSOC machinery still needs (frustum traversal order, the subclass frustum-node test, node bounds, cached entity
 * position) arrive through {@link FrustumGeometry}. The standard non-DSOC cull fallback — the path that runs when
 * DSOC's Z-buffer is inactive or auto-disable engages — lives in the P4 cull cluster and arrives through a separate
 * {@link FrustumCullProvider}, keeping the DSOC consumer surface narrow.
 *
 * @param <Key>     the spatial key type
 * @param <ID>      the entity identifier type
 * @param <Content> the entity content type
 * @author hal.hildebrand
 */
public final class DsocController<Key extends SpatialKey<Key>, ID extends EntityID, Content> {

    private static final Logger log = LoggerFactory.getLogger(DsocController.class);

    // Performance-evaluation thresholds (moved verbatim from AbstractSpatialIndex).
    private static final int    MIN_FRAMES_FOR_EVALUATION       = 10;
    private static final double PERFORMANCE_THRESHOLD_MULTIPLIER = 1.2; // 20% overhead tolerance
    private static final int    EVALUATION_INTERVAL             = 50;   // Check every 50 frames
    private static final int    MIN_ENTITIES_FOR_DSOC           = 50;
    // Shadow-baseline sampling: on 1 in SHADOW_SAMPLE_INTERVAL DSOC frames, also run the standard path on the
    // SAME query to build a comparable baseline (Luciferase-vdv4p). 16 keeps the added cost to ~6% of DSOC frames.
    // Latency tradeoff: combined with MIN_FRAMES_FOR_EVALUATION (10 shadow samples), the earliest auto-disable can
    // fire is 10*16 = 160 active DSOC frames (~2.7s at 60fps). Lower SHADOW_SAMPLE_INTERVAL to trade overhead for a
    // faster safety-valve response. Known residual bias (conservative): the DSOC op runs first and warms caches the
    // shadow standard op then benefits from, so the standard time skews low and the ratio skews high — auto-disable
    // can false-positive but never false-negative.
    private static final int    SHADOW_SAMPLE_INTERVAL          = 16;

    private final SpatialIndexCore<Key, ID, Content>     core;
    private final FrustumGeometry<Key, ID, Content>      callback;
    private final FrustumCullProvider<Key, ID, Content>  cullProvider;
    private final DSOCConfiguration                      config;
    private final int                                    bufferWidth;
    private final int                                    bufferHeight;

    private final FrameManager                              frameManager;
    private final VisibilityStateManager<ID>                visibilityManager;
    private final HierarchicalOcclusionCuller<Key, ID, Content> occlusionCuller;

    /**
     * The camera of the index: view and projection matrices read together (one volatile reference, so a cull never
     * sees the view of one {@code updateCamera} and the projection of another).
     */
    private record Camera(float[] view, float[] projection) {
    }

    private volatile Camera currentCamera;

    // Threading contract of an occlusion cull. A cull writes a Z-buffer, the camera matrices it projects through, the
    // scratch of that projection and an occluder count. All of it lives in a frame the cull opens for itself
    // (HierarchicalOcclusionCuller.openFrame): a buffer from a small pool, at most DEFAULT_MAX_FRAMES at once, so
    // occlusion culls run side by side and each sees only its own camera. Nothing else a cull writes is per-cull:
    // statistics are atomic counters, the visibility state is concurrent, and the traversal reads the index under the
    // index's read lock. A cull takes the index's read lock first and then its frame; a thread that holds the write
    // lock (or the read lock) may cull, because every holder of a frame already holds the read lock and so finishes
    // without waiting for anything a waiter holds. Standard culls use no frame.

    // Performance monitoring. AtomicLong (not volatile long ++/+=): concurrent frustumCullVisible calls otherwise
    // lose counts and bias the totals, so the >20% auto-disable safety valve computes wrong averages
    // (Luciferase-z3gvs).
    private final java.util.concurrent.atomic.AtomicLong dsocFrameCount     = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong dsocTotalTime      = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong standardFrameCount = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong standardTotalTime  = new java.util.concurrent.atomic.AtomicLong();

    // Shadow-baseline counters (Luciferase-vdv4p). The dsoc*/standard* counters above mix DIFFERENT query
    // populations — standard* collects cheap skip frames (entities < MIN_ENTITIES_FOR_DSOC, inactive Z-buffer)
    // while dsoc* collects only the expensive active frames — so dsocAvg/standardAvg is not apples-to-apples.
    // These three accumulate, on a sampled fraction of DSOC frames, the DSOC-path time AND the standard-path time
    // measured on the SAME query (same frustum + camera). The auto-disable ratio is computed from these, so it
    // compares comparable populations. shadowSampleCount is the shared denominator for both totals.
    private final java.util.concurrent.atomic.AtomicLong shadowSampleCount       = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong shadowDsocTotalTime     = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong shadowStandardTotalTime = new java.util.concurrent.atomic.AtomicLong();
    private volatile boolean autoDisabled       = false;

    /**
     * False, except in a test that measures what the order of the walk changes: the cull then tests every entity of the
     * admitted nodes nearest box first, with no node test.
     */
    boolean nearestBoxFirst;

    private volatile Clock clock = Clock.system();

    // Injectable time source so the auto-disable path is deterministically testable (Luciferase-cvtaa). Defaults to
    // the controller's clock; tests can replace it alone via setNanoTimeSource.
    private volatile java.util.function.LongSupplier nanoTimeSource = () -> clock.nanoTime();

    /** Seed the performance counters for tests (Luciferase-cvtaa); avoids reflection coupling to field names. */
    void setCountersForTest(long dsocFrames, long dsocTimeNanos, long standardFrames, long standardTimeNanos) {
        dsocFrameCount.set(dsocFrames);
        dsocTotalTime.set(dsocTimeNanos);
        standardFrameCount.set(standardFrames);
        standardTotalTime.set(standardTimeNanos);
    }

    /** Seed the shadow-baseline counters for tests (Luciferase-vdv4p) — the apples-to-apples auto-disable inputs. */
    void setShadowCountersForTest(long samples, long shadowDsocTimeNanos, long shadowStandardTimeNanos) {
        shadowSampleCount.set(samples);
        shadowDsocTotalTime.set(shadowDsocTimeNanos);
        shadowStandardTotalTime.set(shadowStandardTimeNanos);
    }

    /**
     * Construct and, when the configuration is enabled, initialize the DSOC machinery and wire entity auto-dynamics.
     * Mirrors the former {@code AbstractSpatialIndex.enableDSOC(config, bufferWidth, bufferHeight)}.
     */
    public DsocController(SpatialIndexCore<Key, ID, Content> core, FrustumGeometry<Key, ID, Content> callback,
                          FrustumCullProvider<Key, ID, Content> cullProvider, DSOCConfiguration config,
                          int bufferWidth, int bufferHeight) {
        this(core, callback, cullProvider, config, bufferWidth, bufferHeight, Clock.system());
    }

    /**
     * As {@link #DsocController(SpatialIndexCore, FrustumGeometry, FrustumCullProvider, DSOCConfiguration, int, int)},
     * with the time source of the cull timing, the frame manager and the occlusion culler.
     */
    public DsocController(SpatialIndexCore<Key, ID, Content> core, FrustumGeometry<Key, ID, Content> callback,
                          FrustumCullProvider<Key, ID, Content> cullProvider, DSOCConfiguration config,
                          int bufferWidth, int bufferHeight, Clock clock) {
        this.clock = TimingClocks.requireTiming(clock);
        this.core = core;
        this.callback = callback;
        this.cullProvider = cullProvider;
        this.config = config;
        this.bufferWidth = bufferWidth;
        this.bufferHeight = bufferHeight;
        if (config.isEnabled()) {
            this.frameManager = new FrameManager(clock);
            this.visibilityManager = new VisibilityStateManager<>(config);
            this.occlusionCuller = new HierarchicalOcclusionCuller<>(bufferWidth, bufferHeight, config);
            occlusionCuller.setClock(clock);
            core.entityManager().setEntityResetListener(this::forgetDeferred);
            if (config.isAutoDynamicsEnabled()) {
                core.entityManager().setAutoDynamicsEnabled(true);
                core.entityManager().setFrameManager(frameManager);
            }
        } else {
            this.frameManager = null;
            this.visibilityManager = null;
            this.occlusionCuller = null;
        }
    }

    /** The configuration this controller was built with. */
    public DSOCConfiguration getConfig() {
        return config;
    }

    /** The Z-buffer width this controller was asked for. */
    public int getBufferWidth() {
        return bufferWidth;
    }

    /** The Z-buffer height this controller was asked for. */
    public int getBufferHeight() {
        return bufferHeight;
    }

    /** Whether DSOC is enabled by configuration and has not been auto-disabled. */
    public boolean isEnabled() {
        return config != null && config.isEnabled() && !autoDisabled;
    }

    /** Store camera matrices for use in the next occlusion frame (validates 4x4 when enabled). */
    public void updateCamera(float[] viewMatrix, float[] projectionMatrix, Point3f cameraPosition) {
        if (!isEnabled()) {
            return;
        }
        if (viewMatrix == null || projectionMatrix == null) {
            throw new NullPointerException("View and projection matrices cannot be null when DSOC is enabled");
        }
        if (viewMatrix.length != 16) {
            throw new IllegalArgumentException("View matrix must be 4x4 (16 elements), got " + viewMatrix.length);
        }
        if (projectionMatrix.length != 16) {
            throw new IllegalArgumentException(
            "Projection matrix must be 4x4 (16 elements), got " + projectionMatrix.length);
        }
        this.currentCamera = new Camera(viewMatrix.clone(), projectionMatrix.clone());
    }

    private static Camera cameraOf(float[] viewMatrix, float[] projectionMatrix) {
        if (viewMatrix == null || projectionMatrix == null) {
            throw new NullPointerException("View and projection matrices cannot be null");
        }
        if (viewMatrix.length != 16) {
            throw new IllegalArgumentException("View matrix must be 4x4 (16 elements), got " + viewMatrix.length);
        }
        if (projectionMatrix.length != 16) {
            throw new IllegalArgumentException(
            "Projection matrix must be 4x4 (16 elements), got " + projectionMatrix.length);
        }
        return new Camera(viewMatrix.clone(), projectionMatrix.clone());
    }

    /** Advance to the next frame, returning the new frame number (0 when DSOC machinery is absent). */
    public long nextFrame() {
        long frame = frameManager != null ? frameManager.incrementFrame() : 0;
        applyExpiredDeferrals(); // a TBV that has run out ends its entity's deferral
        return frame;
    }

    /** The current frame number (0 when DSOC machinery is absent). */
    public long getCurrentFrame() {
        return frameManager != null ? frameManager.getCurrentFrame() : 0;
    }

    /** DSOC statistics map; {@code {dsocEnabled: false}} when disabled. */
    public Map<String, Object> getStatistics() {
        Map<String, Object> stats = new HashMap<>();
        if (isEnabled()) {
            stats.put("dsocEnabled", true);
            stats.put("currentFrame", getCurrentFrame());
            stats.put("dsocFrameCount", dsocFrameCount.get());
            stats.put("standardFrameCount", standardFrameCount.get());
            // Shadow-baseline inputs to the auto-disable decision (Luciferase-vdv4p) — exposed for diagnosis.
            stats.put("shadowSampleCount", shadowSampleCount.get());
            stats.put("shadowDsocTotalTime", shadowDsocTotalTime.get());
            stats.put("shadowStandardTotalTime", shadowStandardTotalTime.get());
            if (occlusionCuller != null) {
                stats.putAll(occlusionCuller.getStatistics());
            }
            // after the culler's: the visibility manager holds the TBVs, and its activeTBVs is the count to report
            if (visibilityManager != null) {
                stats.putAll(visibilityManager.getStatistics());
            }
            stats.put("totalEntities", (long) core.entityManager().getEntityCount());
        } else {
            stats.put("dsocEnabled", false);
        }
        return stats;
    }

    /** Entities flagged by the occlusion culler as needing position updates. */
    public Set<ID> getEntitiesNeedingUpdate() {
        return occlusionCuller != null ? occlusionCuller.getEntitiesNeedingUpdate() : new HashSet<>();
    }

    /** Reset the occlusion culler's statistics. */
    public void resetStatistics() {
        if (occlusionCuller != null) {
            occlusionCuller.resetStatistics();
        }
    }

    /**
     * Inject a clock for deterministic time (Luciferase-7wzml.144, mt7hi): it times the culls compared by the
     * auto-disable ratio, the frame manager and the occlusion culler.
     *
     * @param clock clock supplying {@code nanoTime()} for the measurements
     * @throws IllegalArgumentException if the clock has no {@code nanoTime()}; nothing changes
     */
    public synchronized void setClock(Clock clock) {
        this.clock = TimingClocks.requireTiming(clock);
        if (frameManager != null) {
            frameManager.setClock(clock);
        }
        if (occlusionCuller != null) {
            occlusionCuller.setClock(clock);
        }
    }

    /** The Z-buffer's current dimensions, or null while it is not allocated (tests). */
    AdaptiveZBufferConfig.DimensionConfig zBufferConfig() {
        var zBuffer = occlusionCuller != null ? occlusionCuller.getZBuffer() : null;
        return zBuffer != null ? zBuffer.getCurrentConfig() : null;
    }

    /** The number of moves that have been deferred and not yet applied (tests and diagnostics). */
    int deferredMoveCount() {
        return deferredMoves.size();
    }

    /** Called where a cull borrows its working collections; a test sets one that throws. */
    private volatile Runnable borrowHook = () -> { };

    void setBorrowHookForTest(Runnable hook) {
        borrowHook = hook != null ? hook : () -> { };
    }

    /** Z-buffer frames that can be opened now without waiting (tests). */
    int availableFrames() {
        return occlusionCuller.availableFrames();
    }

    /** Sets how many occlusion culls may hold a Z-buffer frame at once (tests; none may be running). */
    void setMaxFrames(int maxFrames) {
        if (occlusionCuller != null) {
            occlusionCuller.setMaxFrames(maxFrames);
        }
    }

    /** Force the Z-buffer active (test hook). */
    public void forceZBufferActivation() {
        if (occlusionCuller != null) {
            occlusionCuller.forceActivate();
        }
    }

    // ---- Entity-update integration seams -------------------------------------------------------------------------

    /**
     * A move the index has not applied: where the entity is stored now, and where it is going, with the level to
     * apply it at, and how many times the position had been written when it was deferred: a later write overtakes the
     * move. The box it will occupy there is the entity's current box translated by the difference, worked out
     * when it is needed (a bounds or collision-shape change while the move is pending counts).
     */
    private record DeferredMove(Point3f stored, long version, Point3f position, byte level) {
    }

    /** Applies a pending move to the index, under the index's write lock, without deferring it again. */
    @FunctionalInterface
    public interface MoveApplier<ID> {
        void apply(ID entityId, Point3f position, byte level);
    }

    // Moves of hidden entities that tryDeferUpdate accepted and the index has not applied. The index still holds each
    // entity at the position recorded as `stored`; the DSOC cull tests these entities at `position`.
    private final Map<ID, DeferredMove> deferredMoves = new java.util.concurrent.ConcurrentHashMap<>();
    // Entities whose deferral the cull found to be over (visible at the destination, TBV expired or too poor): their
    // moves are applied after the cull, outside its read lock.
    private final Set<ID> endedDeferrals = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile MoveApplier<ID> moveApplier;
    private volatile boolean drainedWhileDisabled;
    private final ThreadLocal<Boolean> applyingMove = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /** Install the function that applies a pending move (the index's own update path). */
    public void setMoveApplier(MoveApplier<ID> applier) {
        this.moveApplier = applier;
    }

    /**
     * Defers a move of an entity that is hidden behind a still-valid temporal bounding volume, and returns
     * {@code true} so the caller skips the relocation. Otherwise returns {@code false} and the move is applied.
     * <p>
     * While a move is deferred the index holds the entity at its old position, and every query but the DSOC cull
     * ({@code getEntityPosition}, k-NN, range, ray, collision) sees it there. The DSOC cull takes the entity out of
     * the node walk and tests it at the new position, frustum and Z-buffer. The deferral ends, and the move is applied
     * under the index's write lock, when the entity is visible at the new position, when its TBV expires or its quality
     * falls below the refresh threshold (checked at {@code nextFrame()} and in the cull), when DSOC is switched off or
     * replaced, when a cull takes the standard path, and on the entity's next update. A pending move is dropped when
     * the entity is removed, inserted again or its position is written by anything else, and when the index is cleared.
     * <p>
     * The entity's dynamics (velocity and acceleration, when auto-dynamics is on and the entity has them) take the
     * position at the time of this call, as an applied update would give it, so a deferral does not turn into one step
     * from the stored position to the destination over the whole deferral. Applying the move later gives them nothing
     * more. Every deferred call is a sample, including the ones whose destination a later call replaces. The sample is
     * taken here, under the write lock, on the entity manager's clock.
     */
    public boolean tryDeferUpdate(ID entityId, Point3f newPosition, byte level) {
        if (!isEnabled() || visibilityManager == null || applyingMove.get()) {
            return false;
        }
        long currentFrame = getCurrentFrame();
        var state = visibilityManager.getState(entityId);
        if (state != VisibilityStateManager.VisibilityState.HIDDEN_WITH_TBV) {
            return false;
        }
        var tbv = visibilityManager.getTBV(entityId);
        if (tbv == null || !tbv.isValid((int) currentFrame)
            || tbv.getQuality((int) currentFrame) < config.getTbvRefreshThreshold()) {
            return false;
        }
        var entity = core.entityManager().getEntity(entityId);
        if (entity == null) {
            return false;
        }
        deferredMoves.put(entityId, new DeferredMove(new Point3f(entity.getPosition()), entity.positionVersion(),
                                                     new Point3f(newPosition), level));
        core.entityManager().recordDynamicsSample(entityId, newPosition);
        // A move is pending again, so a cull with DSOC off must drain once more (the shared configuration can be
        // switched back on and off by its owner).
        drainedWhileDisabled = false;
        endedDeferrals.remove(entityId);
        return true; // deferred: skip the normal update
    }

    /** The pending move of {@code entityId} if it is still about the entity the index holds, else null (and dropped). */
    private DeferredMove pendingFor(ID entityId) {
        var move = deferredMoves.get(entityId);
        if (move == null) {
            return null;
        }
        var entity = core.entityManager().getEntity(entityId);
        if (entity == null || entity.positionVersion() != move.version() || !entity.getPosition().equals(
        move.stored())) {
            deferredMoves.remove(entityId, move); // the entity was removed, replaced or moved since
            endedDeferrals.remove(entityId);
            return null;
        }
        return move;
    }

    /**
     * The entity was created, replaced or removed: a move deferred for it as it was is void, and so is everything DSOC
     * holds for it (its visibility state, its TBV, a flag that it needs an update). An id that is only removed would
     * otherwise stay in those maps for as long as the index lives.
     */
    private void forgetDeferred(ID entityId) {
        if (!deferredMoves.isEmpty()) {
            deferredMoves.remove(entityId);
            endedDeferrals.remove(entityId);
        }
        if (visibilityManager != null) {
            visibilityManager.clearEntity(entityId);
        }
        if (occlusionCuller != null) {
            occlusionCuller.forgetEntity(entityId);
        }
    }

    /**
     * What puts back everything DSOC holds for {@code entityId} now, which a write of the entity drops: its deferred
     * move, the hidden state and TBV that hold the deferral, and the flag that it needs an update. For a write that is
     * undone: run it once the entity is where it is now. Both are done under the index's write lock.
     */
    public Runnable snapshot(ID entityId) {
        if (visibilityManager == null) {
            return () -> {
            }; // configured off: nothing is held
        }
        var move = pendingFor(entityId);
        var ended = endedDeferrals.contains(entityId);
        var visibility = visibilityManager.snapshot(entityId);
        var flag = occlusionCuller.snapshotEntity(entityId);
        return () -> {
            visibility.run();
            flag.run();
            var entity = core.entityManager().getEntity(entityId);
            if (move == null || entity == null) {
                return;
            }
            // Writing the position back counted as a write: the move is about the entity as it is now
            deferredMoves.put(entityId, new DeferredMove(move.stored(), entity.positionVersion(), move.position(),
                                                         move.level()));
            if (ended) {
                endedDeferrals.add(entityId);
            }
            drainedWhileDisabled = false;
        };
    }

    /** The index was cleared: nothing is pending, and DSOC holds nothing for any entity. */
    public void forgetAllDeferred() {
        deferredMoves.clear();
        endedDeferrals.clear();
        if (visibilityManager != null) {
            visibilityManager.clear();
        }
        if (occlusionCuller != null) {
            occlusionCuller.forgetAllEntities();
        }
    }

    private static final GateAccess GATES = GateAccess.forLibrary(java.lang.invoke.MethodHandles.lookup());

    private final java.util.concurrent.atomic.AtomicBoolean unknownLockLogged = new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Take the write lock to apply deferred moves, after {@link #mayTakeWriteLock}. The wait for it may outlast the
     * tree of the index, which then takes no writes.
     *
     * @return false, holding nothing, when the index takes none any more
     */
    private boolean lockForMoves() {
        if (core.lock() instanceof GatedReadWriteLock gated) {
            return gated.lockWriteUnlessRefused();
        }
        core.lock().writeLock().lock();
        return true;
    }

    /**
     * Whether this thread can take the index's write lock: it cannot while it holds the read lock (a read lock cannot
     * be upgraded, the thread would wait for itself) or once the index's tree has left its forest, and it is not known
     * to be able to when the lock is not a
     * {@link java.util.concurrent.locks.ReentrantReadWriteLock}, whose hold count says so.
     */
    private boolean mayTakeWriteLock() {
        // An index that takes no writes, its tree gone or split, is culled as it stands
        var gate = GATES.gate(core.lock());
        if (gate != null && gate.refusal() != null) {
            return false;
        }
        if (core.lock() instanceof java.util.concurrent.locks.ReentrantReadWriteLock rw) {
            return rw.getReadHoldCount() == 0;
        }
        if (unknownLockLogged.compareAndSet(false, true)) {
            log.warn("The index lock is not a ReentrantReadWriteLock: deferred moves are not applied from the cull"
                     + " (they are applied by the entity's next update)");
        }
        return false;
    }

    /**
     * Applies the pending moves of {@code ids} to the index, under the write lock the index's update takes, held from
     * the check that the move is still the entity's to the end of the update: no other update can run between them,
     * so a newer move cannot be overtaken by an older one and its pending entry cannot be removed by this apply. A
     * thread that holds the index's read lock cannot do this: the moves stay pending for the next call.
     */
    private void applyPending(java.util.Collection<ID> ids) {
        if (moveApplier == null || ids.isEmpty() || !mayTakeWriteLock()) {
            return;
        }
        var write = core.lock().writeLock();
        if (!lockForMoves()) {
            return;
        }
        try {
            applyLocked(new ArrayList<>(ids));
        } finally {
            write.unlock();
        }
    }

    /** The body of {@link #applyPending}: the caller holds the write lock. */
    private void applyLocked(java.util.Collection<ID> ids) {
        var applier = moveApplier;
        for (var id : ids) {
            var entity = core.entityManager().getEntity(id);
            if (entity == null) {
                pendingFor(id); // drops the move of a removed entity
                endedDeferrals.remove(id);
                continue;
            }
            // A direct write holds no index lock, but it writes the position synchronized on the entity: holding that
            // from the check to the end of the apply makes a newer write come after the move, not under it
            synchronized (entity) {
                applyOne(applier, id);
            }
        }
    }

    /** Applies the pending move of one entity, if it is still the entity's: the caller holds the entity's monitor. */
    private void applyOne(MoveApplier<ID> applier, ID id) {
        var move = pendingFor(id);
        if (move == null) {
            endedDeferrals.remove(id);
            return;
        }
        applyingMove.set(Boolean.TRUE);
        try {
            applier.apply(id, move.position(), move.level());
        } catch (RuntimeException e) {
            log.warn("Could not apply the deferred move of {}: {}", id, e.toString());
        } finally {
            applyingMove.set(Boolean.FALSE);
            deferredMoves.remove(id, move); // markVisibleOnUpdate removed it on success; drop it on failure too
            endedDeferrals.remove(id);
        }
    }

    /**
     * Applies every pending move (DSOC off, replaced, or the standard cull is about to run). It does nothing on a
     * thread that holds the index's read lock.
     */
    public void applyAllDeferred() {
        if (moveApplier == null || !mayTakeWriteLock()) {
            return;
        }
        var write = core.lock().writeLock();
        if (!lockForMoves()) {
            return;
        }
        try {
            if (!deferredMoves.isEmpty()) {
                applyLocked(new ArrayList<>(deferredMoves.keySet()));
            }
            // Once DSOC is off no update defers again (tryDeferUpdate checks it under this lock), so an empty map
            // seen here under the lock stays empty and the cull need not take the lock again.
            if (!isEnabled() && deferredMoves.isEmpty()) {
                drainedWhileDisabled = true;
            }
        } finally {
            write.unlock();
        }
    }

    /**
     * The cull's check before a standard-path cull while DSOC is still on: an unlocked look at the map first, since a
     * move deferred just after it is an update that ran after the cull began, and the other triggers apply it.
     */
    private void applyDeferredIfAny() {
        if (!deferredMoves.isEmpty()) {
            applyAllDeferred();
        }
    }

    /** Applies the pending moves whose temporal bounding volume is no longer valid or no longer good enough. */
    private void applyExpiredDeferrals() {
        if (moveApplier == null || visibilityManager == null || deferredMoves.isEmpty() || !mayTakeWriteLock()) {
            return;
        }
        var write = core.lock().writeLock();
        if (!lockForMoves()) {
            return;
        }
        try {
            var ids = new ArrayList<ID>();
            for (var id : deferredMoves.keySet()) {
                if (!deferralHolds(id)) {
                    ids.add(id);
                }
            }
            applyLocked(ids);
        } finally {
            write.unlock();
        }
    }

    /** Whether the entity is still hidden behind a valid TBV of enough quality. */
    private boolean deferralHolds(ID entityId) {
        if (visibilityManager.getState(entityId) != VisibilityStateManager.VisibilityState.HIDDEN_WITH_TBV) {
            return false;
        }
        var tbv = visibilityManager.getTBV(entityId);
        int frame = (int) getCurrentFrame();
        return tbv != null && tbv.isValid(frame) && tbv.getQuality(frame) >= config.getTbvRefreshThreshold();
    }

    /** Mark the entity visible in the current frame after a relocation (no-op when disabled). */
    public void markVisibleOnUpdate(ID entityId) {
        deferredMoves.remove(entityId); // the index now holds the entity where it is
        endedDeferrals.remove(entityId);
        if (isEnabled() && visibilityManager != null) {
            visibilityManager.updateVisibility(entityId, true, (int) getCurrentFrame());
        }
    }

    // ---- Frustum cull entry seam ---------------------------------------------------------------------------------

    /**
     * The DSOC-aware frustum-cull entry point. Evaluates auto-disable, decides whether DSOC is worthwhile this frame,
     * and measures whichever path runs. Mirrors the DSOC decision block formerly inlined in {@code frustumCullVisible}.
     */
    public List<FrustumIntersection<ID, Content>> frustumCullVisible(Frustum3D frustum, Point3f cameraPosition) {
        return frustumCullVisible(frustum, cameraPosition, currentCamera);
    }

    /**
     * The same cull with the camera of this call: {@code viewMatrix} and {@code projectionMatrix} (row-major, as
     * {@link #updateCamera}) describe the camera {@code frustum} was made from. Threads that cull different cameras at
     * once use this form: the camera set by {@link #updateCamera} is one per index, so a thread that sets it and
     * then culls can be overtaken by another that sets its own. This form leaves the index's camera alone and takes
     * its own Z-buffer frame. Without DSOC enabled it is the standard cull and the matrices are not read.
     */
    public List<FrustumIntersection<ID, Content>> frustumCullVisible(Frustum3D frustum, Point3f cameraPosition,
                                                                     float[] viewMatrix, float[] projectionMatrix) {
        // As updateCamera and the two-argument cull: with DSOC off the matrices are not read, so they are not checked.
        return frustumCullVisible(frustum, cameraPosition,
                                  isEnabled() ? cameraOf(viewMatrix, projectionMatrix) : null);
    }

    private List<FrustumIntersection<ID, Content>> frustumCullVisible(Frustum3D frustum, Point3f cameraPosition,
                                                                      Camera camera) {
        // Auto-disable evaluation
        if (isEnabled() && shouldEvaluatePerformance()) {
            if (shouldAutoDisableDSOC()) {
                log.warn("Auto-disabling DSOC due to performance degradation: {}x overhead", getOverheadMultiplier());
                autoDisabled = true;
            }
        }
        if (!isEnabled() && !drainedWhileDisabled) {
            applyAllDeferred(); // DSOC is off: the index must hold every entity where it is
        }

        // Use DSOC only when still enabled and hierarchical occlusion is configured and worthwhile
        if (isEnabled() && config.isEnableHierarchicalOcclusion()) {
            if (shouldSkipDSOC(camera)) {
                applyDeferredIfAny(); // the standard cull reads the index: it must hold the entities where they are
                var standard = measureAndExecute(() -> cullProvider.frustumCullVisibleStandard(frustum, cameraPosition),
                                                 false);
                activateZBufferIfOccludersVisible(standard, camera);
                return standard;
            }
            var waited = new long[1];
            var result = measureDsocFrame(() -> frustumCullVisibleWithDSOC(frustum, cameraPosition, camera, waited),
                                          waited,
                                          () -> cullProvider.frustumCullVisibleStandard(frustum, cameraPosition));
            applyPending(endedDeferrals); // outside the cull's read lock
            return result;
        }

        // Standard path, still measured so the perf comparison stays meaningful
        applyDeferredIfAny();
        return measureAndExecute(() -> cullProvider.frustumCullVisibleStandard(frustum, cameraPosition), false);
    }

    /**
     * The only way DSOC turns itself on (Luciferase-8znoq.71). The Z-buffer is allocated lazily, "when 3 or more
     * occluders are present" (the design in {@code DSOC_CURRENT_STATUS.md}), but the code that counted occluders ran
     * only inside the occlusion path, and that path returns the standard cull until the Z-buffer is active, so with
     * {@code enableDSOC} alone nothing ever activated it.
     * <p>
     * The standard cull that just ran lists the visible entities. When at least
     * {@link HierarchicalOcclusionCuller#MIN_OCCLUDERS_FOR_ACTIVATION} of them have explicit bounds with a volume
     * above {@link DSOCConfiguration#getMinOccluderVolume()}, the scene has occluders and the Z-buffer is allocated,
     * so the next frame takes the occlusion path. Entities with no explicit bounds are never counted (their box is
     * the 0.1 box the cull makes up). The scan stops at the third occluder and runs only while the Z-buffer is
     * inactive and the index holds enough entities for DSOC to run at all. The auto-disable safety valve is
     * unchanged: it measures the occlusion path against the standard cull on the same query and switches DSOC off
     * when it costs more than 20% extra.
     */
    private void activateZBufferIfOccludersVisible(List<FrustumIntersection<ID, Content>> visible, Camera camera) {
        if (occlusionCuller == null || occlusionCuller.isActivated() || camera == null
            || core.entityManager().getEntityCount() < MIN_ENTITIES_FOR_DSOC) {
            return;
        }
        int occluders = 0;
        final float minVolume = config.getMinOccluderVolume();
        for (var intersection : visible) {
            var bounds = intersection.bounds();
            if (bounds != null && bounds.volume() > minVolume
                && ++occluders >= HierarchicalOcclusionCuller.MIN_OCCLUDERS_FOR_ACTIVATION) {
                log.debug("Activating the DSOC Z-buffer: {} occluders in the visible set", occluders);
                occlusionCuller.forceActivate();
                return;
            }
        }
    }

    /**
     * Perform frustum culling with occlusion testing.
     * <p>
     * Every node of the frustum walk gets a test volume that covers every entity filed in it (the union of their
     * bounds, a point for an entity without bounds, computed from the entities' current bounds on each cull, so it
     * has no cache to invalidate). A node whose test volume is behind what the Z-buffer holds is skipped with its
     * entities. A node is never rendered as an occluder: a node is not solid, and neither its cell nor the union of its
     * entities' bounds is covered by what is in it. Entities with a deferred move ({@link #tryDeferUpdate}) are
     * taken out of the node walk and tested at the position they are going to.
     * <p>
     * Without camera matrices (no {@code updateCamera} call yet) the Z-buffer cannot project anything, and the
     * standard cull runs.
     */
    List<FrustumIntersection<ID, Content>> frustumCullVisibleWithDSOC(Frustum3D frustum, Point3f cameraPosition) {
        return frustumCullVisibleWithDSOC(frustum, cameraPosition, currentCamera);
    }

    /** {@link #frustumCullVisibleWithDSOC(Frustum3D, Point3f)} with the camera of the call; takes the cull lock. */
    List<FrustumIntersection<ID, Content>> frustumCullVisibleWithDSOC(Frustum3D frustum, Point3f cameraPosition,
                                                                      float[] viewMatrix, float[] projectionMatrix) {
        return frustumCullVisibleWithDSOC(frustum, cameraPosition, cameraOf(viewMatrix, projectionMatrix));
    }

    private List<FrustumIntersection<ID, Content>> frustumCullVisibleWithDSOC(Frustum3D frustum,
                                                                              Point3f cameraPosition, Camera camera) {
        return frustumCullVisibleWithDSOC(frustum, cameraPosition, camera, new long[1]);
    }

    /** {@code waited[0]} receives the nanoseconds the cull spent waiting for a free frame. */
    private List<FrustumIntersection<ID, Content>> frustumCullVisibleWithDSOC(Frustum3D frustum,
                                                                              Point3f cameraPosition, Camera camera,
                                                                              long[] waited) {
        if (occlusionCuller == null) {
            throw new IllegalStateException("DSOC not enabled");
        }
        // Early exit if Z-buffer is not activated (no occluders) or there is no camera to project with.
        if (!occlusionCuller.isActivated() || camera == null) {
            return cullProvider.frustumCullVisibleStandard(frustum, cameraPosition);
        }
        return cullOnBuffer(frustum, cameraPosition, camera, waited);
    }

    private List<FrustumIntersection<ID, Content>> cullOnBuffer(Frustum3D frustum, Point3f cameraPosition,
                                                                Camera camera, long[] waited) {
        core.lock().readLock().lock(); // first: see the threading contract above
        // Everything the cull holds is released in this one finally, whatever fails and wherever: the working
        // collections are borrowed before the frame is opened, and the frame is closed whether or not the collections
        // were borrowed. A frame that is not closed is a slot lost for good (DsocFramePoolTest).
        ArrayList<FrustumIntersection<ID, Content>> intersections = null;
        HashSet<ID> visitedEntities = null;
        HierarchicalOcclusionCuller<Key, ID, Content>.Frame frame = null;
        try {
            try {
                borrowHook.run();
                intersections = ObjectPools.borrowArrayList();
                borrowHook.run();
                visitedEntities = ObjectPools.borrowHashSet();
                frame = occlusionCuller.openFrame(camera.view(), camera.projection(), frustum, nanoTimeSource);
                waited[0] = frame.waitedNanos(); // timed on nanoTimeSource, which measureDsocFrame times the cull on

                var frustumNodes = callback.getFrustumAdmittedNodes(frustum, cameraPosition).collect(Collectors.toList());
                final boolean anyDeferred = !deferredMoves.isEmpty();
                // Per-node scratch: the entities of the node that are tested individually, with what was read for
                // the node's test volume.
                var ids = new ArrayList<ID>();
                var explicitBounds = new ArrayList<EntityBounds>();
                var positions = new ArrayList<Point3f>();

                var away = core.entityManager().entitiesAwayFromNodes();
                var toOrder = nearestBoxFirst ? new ArrayList<ID>() : null;
                for (var node : frustumNodes) {
                    ids.clear();
                    explicitBounds.clear();
                    positions.clear();
                    float loX = Float.MAX_VALUE, loY = Float.MAX_VALUE, loZ = Float.MAX_VALUE;
                    float hiX = -Float.MAX_VALUE, hiY = -Float.MAX_VALUE, hiZ = -Float.MAX_VALUE;
                    for (ID entityId : node.getEntityIds()) {
                        if (anyDeferred && pendingFor(entityId) != null) {
                            continue; // tested at its new position below
                        }
                        if (away.contains(entityId)) {
                            continue; // moved by a direct write: tested on its own below
                        }
                        var entityPos = callback.getCachedEntityPosition(entityId);
                        if (entityPos == null) {
                            continue;
                        }
                        var bounds = core.entityManager().getEntityBounds(entityId);
                        ids.add(entityId);
                        explicitBounds.add(bounds);
                        positions.add(entityPos);
                        if (bounds != null) {
                            loX = Math.min(loX, bounds.getMinX());
                            loY = Math.min(loY, bounds.getMinY());
                            loZ = Math.min(loZ, bounds.getMinZ());
                            hiX = Math.max(hiX, bounds.getMaxX());
                            hiY = Math.max(hiY, bounds.getMaxY());
                            hiZ = Math.max(hiZ, bounds.getMaxZ());
                        } else {
                            loX = Math.min(loX, entityPos.x);
                            loY = Math.min(loY, entityPos.y);
                            loZ = Math.min(loZ, entityPos.z);
                            hiX = Math.max(hiX, entityPos.x);
                            hiY = Math.max(hiY, entityPos.y);
                            hiZ = Math.max(hiZ, entityPos.z);
                        }
                    }
                    if (ids.isEmpty()) {
                        continue;
                    }
                    if (toOrder != null) {
                        toOrder.addAll(ids);
                        continue;
                    }

                    var testVolume = new EntityBounds(new Point3f(loX, loY, loZ), new Point3f(hiX, hiY, hiZ));
                    if (frame.isNodeOccluded(testVolume)) {
                        if (node instanceof OcclusionAwareSpatialNode) {
                            ((OcclusionAwareSpatialNode<ID>) node).markOccluded(getCurrentFrame());
                        }
                        for (int i = 0; i < ids.size(); i++) {
                            markHidden(ids.get(i), positions.get(i));
                        }
                        continue;
                    }

                    if (node instanceof OcclusionAwareSpatialNode) {
                        ((OcclusionAwareSpatialNode<ID>) node).markVisible(getCurrentFrame());
                    }

                    for (int i = 0; i < ids.size(); i++) {
                        var entityId = ids.get(i);
                        if (!visitedEntities.add(entityId)) {
                            continue;
                        }
                        var entity = core.entityManager().getEntity(entityId);
                        if (entity == null) {
                            continue; // removed since the node was read
                        }
                        testEntity(frame, entityId, entity.getContent(), positions.get(i), explicitBounds.get(i),
                                   frustum, cameraPosition, intersections);
                    }
                }

                if (toOrder != null) {
                    testNearestBoxFirst(frame, toOrder, frustum, cameraPosition, intersections, visitedEntities);
                }

                // Entities a direct write moved are not in the nodes around their positions
                for (ID entityId : away) {
                    if (anyDeferred && pendingFor(entityId) != null) {
                        continue;
                    }
                    var entityPos = callback.getCachedEntityPosition(entityId);
                    var entity = core.entityManager().getEntity(entityId); // null once removed
                    if (entityPos != null && entity != null && visitedEntities.add(entityId)) {
                        testEntity(frame, entityId, entity.getContent(), entityPos,
                                   core.entityManager().getEntityBounds(entityId), frustum, cameraPosition,
                                   intersections);
                    }
                }

                if (anyDeferred) {
                    testDeferredMoves(frame, frustum, cameraPosition, intersections, visitedEntities);
                }

                intersections.sort(Comparator.comparingDouble(FrustumIntersection::distanceFromCamera));
                return new ArrayList<>(intersections);
            } finally {
                if (frame != null) {
                    frame.close();
                }
                if (visitedEntities != null) {
                    ObjectPools.returnHashSet(visitedEntities);
                }
                if (intersections != null) {
                    ObjectPools.returnArrayList(intersections);
                }
            }
        } finally {
            core.lock().readLock().unlock();
        }
    }

    /** See {@link #nearestBoxFirst}. */
    private void testNearestBoxFirst(HierarchicalOcclusionCuller<Key, ID, Content>.Frame frame, List<ID> ids,
                                     Frustum3D frustum, Point3f cameraPosition,
                                     List<FrustumIntersection<ID, Content>> out, Set<ID> visited) {
        ids.sort(Comparator.comparingDouble(id -> {
            var box = core.entityManager().getEntityBounds(id);
            if (box == null) {
                var position = callback.getCachedEntityPosition(id);
                if (position == null) {
                    return Double.MAX_VALUE; // removed since its node was read
                }
                box = EntityBounds.point(position);
            }
            var dx = cameraPosition.x - Math.max(box.getMinX(), Math.min(cameraPosition.x, box.getMaxX()));
            var dy = cameraPosition.y - Math.max(box.getMinY(), Math.min(cameraPosition.y, box.getMaxY()));
            var dz = cameraPosition.z - Math.max(box.getMinZ(), Math.min(cameraPosition.z, box.getMaxZ()));
            return dx * dx + dy * dy + dz * dz;
        }));
        for (var id : ids) {
            var entity = core.entityManager().getEntity(id);
            if (entity != null && visited.add(id)) {
                testEntity(frame, id, entity.getContent(), callback.getCachedEntityPosition(id),
                           core.entityManager().getEntityBounds(id), frustum, cameraPosition, out);
            }
        }
    }

    /**
     * Test one entity at {@code position} with {@code explicit} bounds (null: a point, as the standard cull does),
     * add it to {@code out} when it is visible, and record what was found. Returns true when it was visible.
     */
    private boolean testEntity(HierarchicalOcclusionCuller<Key, ID, Content>.Frame frame, ID entityId, Content content, Point3f position, EntityBounds explicit, Frustum3D frustum,
                               Point3f cameraPosition, List<FrustumIntersection<ID, Content>> out) {
        // The standard cull's own verdict and record for this entity, so the two paths return the same thing.
        var hit = cullProvider.frustumIntersectionOf(frustum, cameraPosition, entityId, content, position, explicit);
        if (hit == null || !hit.isVisible()) {
            occlusionCuller.incrementFrustumCulled();
            if (visibilityManager != null) {
                visibilityManager.updateVisibility(entityId, false, (int) getCurrentFrame());
            }
            return false;
        }
        if (frame.isEntityOccluded(explicit != null ? explicit : EntityBounds.point(position))) {
            markHidden(entityId, position);
            return false;
        }
        out.add(hit);
        occlusionCuller.incrementEntitiesVisible();
        if (visibilityManager != null) {
            visibilityManager.updateVisibility(entityId, true, (int) getCurrentFrame());
        }
        if (explicit != null && config.isRenderEntitiesAsOccluders()) {
            frame.renderOccluder(explicit);
        }
        return true;
    }

    /**
     * The entities whose move was deferred are tested at the position they are going to, not the one the index holds.
     * A visible one is returned, flagged for an update, and marked visible, which ends its deferral at its next
     * update. A pending move of an entity that is gone is dropped.
     */
    private void testDeferredMoves(HierarchicalOcclusionCuller<Key, ID, Content>.Frame frame, Frustum3D frustum, Point3f cameraPosition,
                                   List<FrustumIntersection<ID, Content>> out, Set<ID> visited) {
        for (var id : new ArrayList<>(deferredMoves.keySet())) {
            var move = pendingFor(id);
            if (move == null) {
                continue;
            }
            // pendingFor has established that the entity is held; its content may be null
            var content = core.entityManager().getEntityContent(id);
            if (!visited.add(id)) {
                continue;
            }
            var current = core.entityManager().getEntityBounds(id);
            EntityBounds bounds = null;
            if (current != null) {
                float dx = move.position().x - move.stored().x, dy = move.position().y - move.stored().y,
                dz = move.position().z - move.stored().z;
                bounds = new EntityBounds(new Point3f(current.getMinX() + dx, current.getMinY() + dy,
                                                      current.getMinZ() + dz),
                                          new Point3f(current.getMaxX() + dx, current.getMaxY() + dy,
                                                      current.getMaxZ() + dz));
            }
            boolean visible = testEntity(frame, id, content, move.position(), bounds, frustum, cameraPosition, out);
            if (visible) {
                occlusionCuller.markEntityForUpdate(id);
            }
            // Visible at its destination, or no longer hidden behind a good TBV: the deferral is over and the move is
            // applied once the cull has released its read lock.
            if (visible || !deferralHolds(id)) {
                endedDeferrals.add(id);
            }
        }
    }

    /**
     * An entity found hidden. When it was visible until now and has dynamics, it gets a temporal bounding volume,
     * which is what allows a later move of it to be deferred ({@link #tryDeferUpdate}); otherwise only the state
     * changes. A TBV needs a velocity above the configured threshold unless {@code alwaysCreateTbv} is set.
     */
    private void markHidden(ID entityId, Point3f position) {
        if (visibilityManager == null) {
            return;
        }
        long frame = getCurrentFrame();
        var state = visibilityManager.getState(entityId);
        if (state == VisibilityStateManager.VisibilityState.VISIBLE) {
            var dynamics = core.entityManager().getOrCreateDynamics(entityId);
            if (visibilityManager.createTBV(entityId, dynamics, EntityBounds.point(position), frame) != null) {
                return;
            }
        }
        visibilityManager.updateVisibility(entityId, false, (int) frame);
    }

    // ---- Performance monitoring ----------------------------------------------------------------------------------

    private List<FrustumIntersection<ID, Content>> measureAndExecute(
    Supplier<List<FrustumIntersection<ID, Content>>> operation, boolean isDSOC) {
        long startTime = nanoTimeSource.getAsLong();
        try {
            return operation.get();
        } finally {
            long duration = nanoTimeSource.getAsLong() - startTime;
            if (isDSOC) {
                dsocFrameCount.incrementAndGet();
                dsocTotalTime.addAndGet(duration);
            } else {
                standardFrameCount.incrementAndGet();
                standardTotalTime.addAndGet(duration);
            }
        }
    }

    /**
     * Run the authoritative DSOC cull and, on a sampled fraction of frames (Luciferase-vdv4p), also run the standard
     * cull on the SAME query purely to time it. The shadow standard run's result is discarded — the DSOC result is
     * authoritative — but its duration, paired with the DSOC duration for the same frame, feeds the shadow-baseline
     * counters so the auto-disable ratio compares comparable query populations instead of the biased
     * expensive-DSOC-vs-cheap-skip mix.
     */
    private List<FrustumIntersection<ID, Content>> measureDsocFrame(
    Supplier<List<FrustumIntersection<ID, Content>>> dsocOp, long[] waited,
    Supplier<List<FrustumIntersection<ID, Content>>> shadowStandardOp) {
        // Deterministic sampling on the pre-increment frame index — no RNG (CLAUDE.md determinism mandate).
        boolean sample = dsocFrameCount.get() % SHADOW_SAMPLE_INTERVAL == 0;

        long startTime = nanoTimeSource.getAsLong();
        long dsocDuration;
        try {
            return dsocOp.get();
        } finally {
            // Waiting for a free frame is queueing, not the cost of the occlusion path: it must not count against it.
            dsocDuration = Math.max(0, nanoTimeSource.getAsLong() - startTime - waited[0]);
            dsocFrameCount.incrementAndGet();
            dsocTotalTime.addAndGet(dsocDuration);
            if (sample) {
                // try/CATCH, not try/finally: this runs inside the outer finally, so an exception escaping here would
                // abandon the pending DSOC return and propagate to the caller. Swallow it — the shadow run is a
                // best-effort measurement; a failed sample is simply skipped (the sample floor still protects).
                long shadowStart = nanoTimeSource.getAsLong();
                try {
                    shadowStandardOp.get(); // measurement only — result discarded
                    long shadowStandardDuration = nanoTimeSource.getAsLong() - shadowStart;
                    // Pair the two same-query durations under one denominator (shadowSampleCount).
                    shadowDsocTotalTime.addAndGet(dsocDuration);
                    shadowStandardTotalTime.addAndGet(shadowStandardDuration);
                    shadowSampleCount.incrementAndGet();
                } catch (RuntimeException e) {
                    log.debug("Shadow standard-baseline measurement failed; sample skipped", e);
                }
            }
        }
    }

    /** Inject a deterministic time source for tests (Luciferase-cvtaa). */
    void setNanoTimeSource(java.util.function.LongSupplier source) {
        this.nanoTimeSource = java.util.Objects.requireNonNull(source, "nanoTimeSource");
    }

    private boolean shouldEvaluatePerformance() {
        // Cheap throttle on how often we *attempt* an evaluation; it is deliberately decoupled from the decision
        // gate. The effective gate is the shadow-sample floor in shouldAutoDisableDSOC — an attempt with fewer than
        // MIN_FRAMES_FOR_EVALUATION shadow samples is a no-op (e.g. a pure-skip workload never disables, correctly).
        return (dsocFrameCount.get() + standardFrameCount.get()) % EVALUATION_INTERVAL == 0;
    }

    private boolean shouldAutoDisableDSOC() {
        // Apples-to-apples comparison (Luciferase-vdv4p): both totals are measured on the SAME sampled DSOC frames,
        // sharing the shadowSampleCount denominator, so this is the DSOC marginal cost vs the standard cost of the
        // identical query — not the old biased expensive-DSOC-vs-cheap-skip mix. The sample floor gives warmup-spike
        // protection (a transient early spike cannot trip auto-disable before enough comparable samples accrue).
        long samples = shadowSampleCount.get();
        if (samples < MIN_FRAMES_FOR_EVALUATION) {
            return false;
        }
        double dsocAvgTime = (double) shadowDsocTotalTime.get() / samples;
        double standardAvgTime = (double) shadowStandardTotalTime.get() / samples;
        return dsocAvgTime > PERFORMANCE_THRESHOLD_MULTIPLIER * standardAvgTime;
    }

    private double getOverheadMultiplier() {
        long samples = shadowSampleCount.get();
        if (samples == 0) {
            return 1.0;
        }
        long standardTotal = shadowStandardTotalTime.get();
        if (standardTotal == 0) {
            return 1.0;
        }
        // Equivalent to (dsocTotal/samples)/(standardTotal/samples); the shared denominator cancels.
        return (double) shadowDsocTotalTime.get() / standardTotal;
    }

    private boolean shouldSkipDSOC(Camera camera) {
        if (core.entityManager().getEntityCount() < MIN_ENTITIES_FOR_DSOC) {
            return true;
        }
        if (occlusionCuller != null && !occlusionCuller.isActivated()) {
            return true;
        }
        if (camera == null) {
            return true; // no camera yet: the Z-buffer has nothing to project with
        }
        // Use the shadow-baseline overhead (Luciferase-vdv4p); only meaningful once a few comparable samples exist.
        return shadowSampleCount.get() >= 5 && getOverheadMultiplier() > PERFORMANCE_THRESHOLD_MULTIPLIER * 2;
    }
}
