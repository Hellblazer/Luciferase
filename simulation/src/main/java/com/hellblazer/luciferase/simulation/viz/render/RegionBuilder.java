package com.hellblazer.luciferase.simulation.viz.render;

import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.OctreeBuilder;
import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.geometry.MortonCurve;
import com.hellblazer.luciferase.geometry.Point3i;
import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.common.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * CPU-based region builder for ESVO/ESVT sparse voxel structures.
 *
 * <p>Converts entity positions into serialized voxel octree/tetree data for streaming to clients.
 * Uses priority-based build queue with backpressure and circuit breaker for failure handling.
 *
 * <p><strong>Architecture (V2):</strong>
 * <ul>
 *   <li>S1: Renamed from GpuESVOBuilder (100% CPU-based, no GPU acceleration)</li>
 *   <li>S2: ConcurrentSkipListSet for O(log n) invisible build eviction</li>
 *   <li>C3: Circuit breaker scaffolding for build failure handling</li>
 * </ul>
 *
 * <p><strong>Priority Queue:</strong> Visible builds execute before invisible builds.
 * Within same visibility, older requests execute first (FIFO per priority).
 *
 * <p><strong>Backpressure (C1):</strong>
 * <ul>
 *   <li>Invisible build when queue full: reject with BuildQueueFullException</li>
 *   <li>Visible build when queue full: evict lowest-priority invisible build (O(log n) via ConcurrentSkipListSet)</li>
 *   <li>Visible build when queue all visible: reject with BuildQueueFullException</li>
 * </ul>
 */
public class RegionBuilder implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(RegionBuilder.class);

    private final PriorityBlockingQueue<QueuedBuild> buildQueue;
    private final ConcurrentSkipListSet<QueuedBuild> invisibleBuilds; // S2: O(log n) eviction
    private final AtomicLong buildSequence = new AtomicLong();
    private final ConcurrentHashMap<RegionId, CircuitBreakerState> circuitBreakers; // C3
    private final ExecutorService buildPool;
    private final AtomicInteger queueSize;
    private final Object admissionLock = new Object(); // C1: serializes queue admission (check-evict-offer)
    private final AtomicInteger totalBuilds;
    private final AtomicInteger failedBuilds;
    private final AtomicLong totalBuildTimeNs;
    private final int maxQueueDepth;
    private final int maxDepth;
    private final int gridResolution;
    private final long circuitBreakerTimeoutMs;
    private final int circuitBreakerFailureThreshold;
    private volatile Clock clock;
    private volatile boolean closed;

    /**
     * Create RegionBuilder with specified pool size and queue depth.
     *
     * @param buildPoolSize Number of builder threads (renamed from gpuPoolSize - S1)
     * @param maxQueueDepth Maximum build queue depth
     * @param maxDepth Maximum octree/tetree depth
     * @param gridResolution Voxel grid resolution (e.g., 64 for 64³ grid)
     */
    public RegionBuilder(int buildPoolSize, int maxQueueDepth, int maxDepth, int gridResolution) {
        this(buildPoolSize, maxQueueDepth, maxDepth, gridResolution, 60_000L, 3);
    }

    /**
     * Create RegionBuilder with BuildConfig.
     *
     * @param buildConfig Build configuration
     */
    public RegionBuilder(BuildConfig buildConfig) {
        this(
            buildConfig.buildPoolSize(),
            buildConfig.maxQueueDepth(),
            buildConfig.maxBuildDepth(),
            buildConfig.gridResolution(),
            buildConfig.circuitBreakerTimeoutMs(),
            buildConfig.circuitBreakerFailureThreshold()
        );
    }

    /**
     * Create RegionBuilder with full configuration.
     *
     * <p><strong>Thread Pool Sizing:</strong>
     * <ul>
     *   <li>Recommended: 2-8 threads (balance between parallelism and overhead)</li>
     *   <li>Minimum: 1 thread (enforced)</li>
     *   <li>Warning issued if exceeds available CPU cores</li>
     * </ul>
     *
     * @param buildPoolSize Number of builder threads (recommended: 2-8)
     * @param maxQueueDepth Maximum build queue depth
     * @param maxDepth Maximum octree/tetree depth
     * @param gridResolution Voxel grid resolution
     * @param circuitBreakerTimeoutMs Circuit breaker timeout in milliseconds
     * @param circuitBreakerFailureThreshold Number of consecutive failures before circuit opens
     * @throws IllegalArgumentException if buildPoolSize < 1
     */
    public RegionBuilder(int buildPoolSize, int maxQueueDepth, int maxDepth, int gridResolution,
                         long circuitBreakerTimeoutMs, int circuitBreakerFailureThreshold) {
        this(buildPoolSize, maxQueueDepth, maxDepth, gridResolution, circuitBreakerTimeoutMs,
             circuitBreakerFailureThreshold, null);
    }

    /**
     * Create RegionBuilder that runs its builds on the given executor, for tests that need to hold the
     * builds queued so the queue depth does not depend on how fast a worker thread starts
     * (Luciferase-8znoq.88). The builder shuts the executor down in {@link #close()}.
     *
     * @param buildPoolOverride executor that runs the builds, or null for the default fixed thread pool
     */
    RegionBuilder(int buildPoolSize, int maxQueueDepth, int maxDepth, int gridResolution,
                  long circuitBreakerTimeoutMs, int circuitBreakerFailureThreshold,
                  ExecutorService buildPoolOverride) {
        // Validate thread pool size
        if (buildPoolSize < 1) {
            throw new IllegalArgumentException("buildPoolSize must be >= 1, got: " + buildPoolSize);
        }

        int availableProcessors = Runtime.getRuntime().availableProcessors();
        if (buildPoolSize > availableProcessors) {
            log.warn("buildPoolSize ({}) exceeds available processors ({}). Recommended range: 2-8 threads",
                     buildPoolSize, availableProcessors);
        }

        this.buildQueue = new PriorityBlockingQueue<>(maxQueueDepth);
        this.invisibleBuilds = new ConcurrentSkipListSet<>(); // S2
        this.circuitBreakers = new ConcurrentHashMap<>(); // C3
        this.queueSize = new AtomicInteger(0);
        this.totalBuilds = new AtomicInteger(0);
        this.failedBuilds = new AtomicInteger(0);
        this.totalBuildTimeNs = new AtomicLong(0);
        this.maxQueueDepth = maxQueueDepth;
        this.maxDepth = maxDepth;
        this.gridResolution = gridResolution;
        this.circuitBreakerTimeoutMs = circuitBreakerTimeoutMs;
        this.circuitBreakerFailureThreshold = circuitBreakerFailureThreshold;
        this.clock = Clock.system();
        this.closed = false;

        // S1: Fixed thread pool with daemon threads named "region-builder-*"
        this.buildPool = buildPoolOverride != null ? buildPoolOverride : Executors.newFixedThreadPool(buildPoolSize, r -> {
            var thread = new Thread(r);
            thread.setDaemon(true);
            thread.setName("region-builder-" + thread.threadId());
            return thread;
        });

        log.info("RegionBuilder created: buildPoolSize={}, maxQueueDepth={}, maxDepth={}, gridResolution={}, " +
                "circuitBreakerTimeoutMs={}, circuitBreakerFailureThreshold={}",
                buildPoolSize, maxQueueDepth, maxDepth, gridResolution,
                circuitBreakerTimeoutMs, circuitBreakerFailureThreshold);
    }

    /**
     * Set the clock for deterministic testing.
     */
    public void setClock(Clock clock) {
        this.clock = clock;
    }

    /**
     * Convert entity positions to voxel coordinates.
     *
     * <p>Algorithm:
     * <ol>
     *   <li>Normalize positions to [0, 1] coordinate space</li>
     *   <li>Quantize to grid resolution (e.g., 64³)</li>
     *   <li>Clamp to valid range [0, gridResolution-1]</li>
     * </ol>
     *
     * @param positions Entity positions in world space
     * @param bounds Region spatial bounds
     * @return Voxel coordinates
     */
    public List<Point3i> positionsToVoxels(List<Point3f> positions, RegionBounds bounds) {
        var voxels = new ArrayList<Point3i>(positions.size());

        for (var pos : positions) {
            // Normalize to [0, 1] coordinate space
            float nx = (pos.x - bounds.minX()) / (bounds.maxX() - bounds.minX());
            float ny = (pos.y - bounds.minY()) / (bounds.maxY() - bounds.minY());
            float nz = (pos.z - bounds.minZ()) / (bounds.maxZ() - bounds.minZ());

            // Quantize to grid
            int x = (int) (nx * gridResolution);
            int y = (int) (ny * gridResolution);
            int z = (int) (nz * gridResolution);

            // Clamp to valid range
            x = Math.max(0, Math.min(gridResolution - 1, x));
            y = Math.max(0, Math.min(gridResolution - 1, y));
            z = Math.max(0, Math.min(gridResolution - 1, z));

            voxels.add(new Point3i(x, y, z));
        }

        return voxels;
    }

    /**
     * Submit a build request with C1 backpressure.
     *
     * @param request Build request
     * @return CompletableFuture with built region
     * @throws BuildQueueFullException if queue is full and cannot accept request; the returned future also
     *         fails with it when an invisible build is evicted to make room for a visible one
     * @throws CircuitBreakerOpenException if circuit breaker is open for this region
     */
    public CompletableFuture<BuiltRegion> build(BuildRequest request)
            throws BuildQueueFullException, CircuitBreakerOpenException {

        if (closed) {
            throw new IllegalStateException("RegionBuilder is closed");
        }

        // C3: Check circuit breaker
        var breaker = circuitBreakers.get(request.regionId());
        if (breaker != null && breaker.isOpen(clock.currentTimeMillis(),
                                               circuitBreakerTimeoutMs,
                                               circuitBreakerFailureThreshold)) {
            throw new CircuitBreakerOpenException(
                    "Circuit breaker open for region " + request.regionId());
        }

        // C1: Backpressure admission. The check (queueSize >= maxQueueDepth), the optional
        // eviction, and the offer+increment must be atomic relative to each other, otherwise
        // N concurrent callers can all observe queueSize < maxQueueDepth and all enqueue,
        // overshooting maxQueueDepth (Luciferase-0frcy.39). The worker's decrement keeps
        // queueSize as a fast non-blocking stat; only admission is serialized here.
        var ticket = new QueuedBuild(request, buildSequence.incrementAndGet());
        synchronized (admissionLock) {
            if (queueSize.get() >= maxQueueDepth) {
                if (request.visible()) {
                    // Visible build when full: evict lowest-priority invisible build
                    if (!evictLowestPriority()) {
                        // No invisible builds to evict - queue is all visible
                        throw new BuildQueueFullException(
                                "Build queue full with all visible builds");
                    }
                } else {
                    // Invisible build when full: reject
                    throw new BuildQueueFullException(
                            "Build queue full, rejecting invisible build");
                }
            }

            // Add to queue (still under the admission lock so the check-then-act is atomic)
            buildQueue.offer(ticket);
            queueSize.incrementAndGet();

            // Track invisible builds for O(log n) eviction (S2)
            if (!request.visible()) {
                invisibleBuilds.add(ticket);
            }
        }

        // The worker claims the ticket before it builds; an eviction claims it first and the worker then
        // does nothing, so an evicted build leaves the queue count once (Luciferase-8znoq.94).
        try {
            buildPool.submit(() -> {
                if (!ticket.state.compareAndSet(QueuedBuild.QUEUED, QueuedBuild.RUNNING)) {
                    return; // evicted: the evictor already counted it out and failed its future
                }
                try {
                    var claimed = afterClaimHook;
                    if (claimed != null) {
                        claimed.run();
                    }
                    var result = doBuild(request);
                    ticket.future.complete(result);
                } catch (Throwable t) {
                    // An Error (NoClassDefFoundError, OutOfMemoryError) must still settle the future: its
                    // callers' pending marks clear only when it completes. The pool submit() wraps the task in a
                    // FutureTask that is never read, so an Error rethrown here would vanish: log it instead.
                    if (t instanceof Error) {
                        log.error("Build for region {} failed with an Error", request.regionId(), t);
                    }
                    ticket.future.completeExceptionally(t);
                } finally {
                    queueSize.decrementAndGet();
                    buildQueue.remove(ticket);
                    if (!request.visible()) {
                        invisibleBuilds.remove(ticket);
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            // The pool shut down between the closed check and here: take the ticket back out.
            if (ticket.state.compareAndSet(QueuedBuild.QUEUED, QueuedBuild.EVICTED)) {
                queueSize.decrementAndGet();
                buildQueue.remove(ticket);
                invisibleBuilds.remove(ticket);
            }
            throw new IllegalStateException("RegionBuilder is closed", e);
        }

        return ticket.future;
    }

    /**
     * Evict lowest-priority invisible build (S2: O(log n) via ConcurrentSkipListSet).
     *
     * <p>An evicted build never runs: it leaves the queue count here, once, and its future fails with a
     * {@link BuildQueueFullException} so the caller can ask again. A build a worker has already started is
     * not evictable and is skipped (Luciferase-8znoq.94).
     *
     * @return true if a build was evicted, false if no invisible builds exist
     */
    private boolean evictLowestPriority() {
        QueuedBuild evicted;
        // S2: O(log n) eviction using ConcurrentSkipListSet.pollFirst()
        while ((evicted = invisibleBuilds.pollFirst()) != null) {
            if (!evicted.state.compareAndSet(QueuedBuild.QUEUED, QueuedBuild.EVICTED)) {
                continue; // a worker started it first
            }
            buildQueue.remove(evicted);
            queueSize.decrementAndGet();
            evicted.future.completeExceptionally(new BuildQueueFullException(
                    "Build for region " + evicted.request.regionId() + " evicted for a visible build"));
            log.debug("Evicted invisible build for region {} (oldest invisible)",
                    evicted.request.regionId());
            return true;
        }
        return false;
    }

    /**
     * Build region from request, dispatching to ESVO or ESVT builder.
     *
     * @param request Build request
     * @return Built region with serialized data
     */
    private BuiltRegion doBuild(BuildRequest request) throws IOException {
        long startNs = clock.nanoTime();
        totalBuilds.incrementAndGet();

        try {
            // Convert positions to voxels
            var voxels = positionsToVoxels(request.positions(), request.bounds());

            // Dispatch to appropriate builder
            byte[] serialized;
            if (request.type() == BuildType.ESVO) {
                serialized = buildAndSerializeESVO(voxels);
            } else {
                serialized = buildAndSerializeESVT(voxels);
            }

            // Compress if large enough
            byte[] data = SerializationUtils.compress(serialized);
            boolean compressed = SerializationUtils.isCompressed(data);

            long buildTimeNs = clock.nanoTime() - startNs;
            totalBuildTimeNs.addAndGet(buildTimeNs);

            // C3: Clear circuit breaker on success
            circuitBreakers.remove(request.regionId());

            log.debug("Built {} region {} in {}ms ({}compressed, {} bytes)",
                    request.type(), request.regionId(),
                    buildTimeNs / 1_000_000.0,
                    compressed ? "" : "un",
                    data.length);

            return new BuiltRegion(
                    request.regionId(),
                    request.lodLevel(),
                    request.type(),
                    data,
                    compressed,
                    buildTimeNs,
                    clock.currentTimeMillis(),
                    0L  // buildVersion: set by AdaptiveRegionManager after state.buildVersion().incrementAndGet()
            );

        } catch (Exception e) {
            failedBuilds.incrementAndGet();

            // C3: Update circuit breaker
            var breaker = circuitBreakers.computeIfAbsent(
                    request.regionId(),
                    k -> new CircuitBreakerState()
            );
            breaker.recordFailure(clock.currentTimeMillis());

            log.error("Build failed for region {}: {}", request.regionId(), e.getMessage());
            throw e;
        }
    }

    /**
     * Build and serialize ESVO octree.
     */
    private byte[] buildAndSerializeESVO(List<Point3i> voxels) throws IOException {
        if (voxels.isEmpty()) {
            // A region that emptied is built as an empty octree so its clients drop what they show
            // (Luciferase-7qreh); no need to run the builder, which would log a warning for it.
            return SerializationUtils.serializeESVO(new com.hellblazer.luciferase.esvo.core.ESVOOctreeData(1024));
        }
        // Use try-with-resources for OctreeBuilder
        try (var builder = new OctreeBuilder(maxDepth)) {
            var octreeData = builder.buildFromVoxels(voxels, maxDepth);
            return SerializationUtils.serializeESVO(octreeData);
        }
    }

    /**
     * Build and serialize ESVT tetree.
     */
    private byte[] buildAndSerializeESVT(List<Point3i> voxels) {
        // ESVTBuilder: instantiate per-build (not AutoCloseable)
        var builder = new ESVTBuilder();
        var esvtData = builder.buildFromVoxels(voxels, maxDepth, gridResolution);
        return SerializationUtils.serializeESVT(esvtData);
    }

    /**
     * Get current queue depth.
     */
    public int getQueueDepth() {
        return queueSize.get();
    }

    /**
     * Get maximum queue depth configuration.
     */
    public int getMaxQueueDepth() {
        return maxQueueDepth;
    }

    /**
     * Get total builds processed.
     */
    public int getTotalBuilds() {
        return totalBuilds.get();
    }

    /**
     * Get failed builds count.
     */
    public int getFailedBuilds() {
        return failedBuilds.get();
    }

    /**
     * Get average build time in nanoseconds.
     *
     * @return Average build time, or 0 if no builds completed
     */
    public long getAverageBuildTimeNs() {
        int builds = totalBuilds.get();
        long totalTime = totalBuildTimeNs.get();
        return builds > 0 ? totalTime / builds : 0;
    }

    // ===== Legacy methods for Day 2 tests =====

    /**
     * Build ESVO octree from voxel positions (Day 2 testing only).
     *
     * @param voxels Voxel coordinates
     * @return ESVO octree data
     */
    ESVOOctreeData buildESVO(List<Point3i> voxels) {
        try (var builder = new OctreeBuilder(maxDepth)) {
            return builder.buildFromVoxels(voxels, maxDepth);
        }
    }

    /**
     * Build ESVT tetree from voxel positions (Day 2 testing only).
     *
     * @param voxels Voxel coordinates
     * @return ESVT tetree data
     */
    ESVTData buildESVT(List<Point3i> voxels) {
        var builder = new ESVTBuilder();
        return builder.buildFromVoxels(voxels, maxDepth, gridResolution);
    }

    /**
     * Fail every build the pool dropped without running (shutdownNow after a timeout, or a task that never
     * started), so no caller waits on a future that will never complete. A build a worker is running is left to
     * the worker.
     */
    private void failQueuedBuilds() {
        QueuedBuild queued;
        while ((queued = buildQueue.poll()) != null) {
            if (queued.state.compareAndSet(QueuedBuild.QUEUED, QueuedBuild.EVICTED)) {
                queueSize.decrementAndGet();
                invisibleBuilds.remove(queued);
                queued.future.completeExceptionally(new IllegalStateException(
                        "RegionBuilder closed before the build for region " + queued.request.regionId() + " ran"));
            }
        }
    }

    /**
     * Test seam: runs in the worker after it has claimed a build (QUEUED to RUNNING) and before it builds. A hook
     * that blocks keeps the build RUNNING, so an eviction can be tried against it; one that throws drives the
     * worker's failure handling. Null in production.
     */
    volatile Runnable afterClaimHook;

    /** Builds still held in the priority queue, finished ones removed (test seam for the queue-leak check). */
    int queuedTicketCount() {
        return buildQueue.size();
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            buildPool.shutdown();
            try {
                if (!buildPool.awaitTermination(5, TimeUnit.SECONDS)) {
                    buildPool.shutdownNow();
                }
            } catch (InterruptedException e) {
                buildPool.shutdownNow();
                Thread.currentThread().interrupt();
            }
            failQueuedBuilds();
            log.info("RegionBuilder closed");
        }
    }

    // ===== New-architecture SpatialKey<?> API =====

    /**
     * New-architecture build request keyed on SpatialKey<?>.
     * <p>
     * Note: {@link Priority} and {@link #compareTo} are scaffolded for the BuildQueue priority queue
     * (Task 6.1). Currently {@link #buildKeyed} submits directly to {@code buildPool}; priority
     * ordering will be wired in Task 6.1.
     */
    public record KeyedBuildRequest(
            SpatialKey<?> key,
            Priority priority,
            long timestamp
    ) implements Comparable<KeyedBuildRequest> {
        public enum Priority { VISIBLE, RECENTLY_VISIBLE, BACKFILL }

        @Override
        public int compareTo(KeyedBuildRequest other) {
            int pc = priority.compareTo(other.priority);
            if (pc != 0) return pc;
            return Long.compare(timestamp, other.timestamp);
        }
    }

    /**
     * Result of a KeyedBuildRequest.
     */
    public record BuiltKeyedRegion(
            SpatialKey<?> key,
            BuildType type,
            byte[] serializedData,
            long buildVersion
    ) {}

    /**
     * Build a region for a SpatialKey<?>, fetching positions from the facade at call time.
     * This is the new-architecture entry point. Positions are fetched HERE (not at queue time)
     * to avoid TOCTOU: the build uses the world state as of when the build actually executes.
     *
     * @throws IllegalStateException if the builder has been closed
     * @throws java.util.concurrent.ExecutionException wrapping IOException if serialization fails
     */
    public CompletableFuture<BuiltKeyedRegion> buildKeyed(
            SpatialKey<?> key, SpatialIndexFacade facade, long buildVersion) {
        if (closed) {
            throw new IllegalStateException("RegionBuilder is closed");
        }
        var future = new CompletableFuture<BuiltKeyedRegion>();
        buildPool.submit(() -> {
            // counted as doBuild() counts its own, so the metrics cover both entry points
            long startNs = clock.nanoTime();
            totalBuilds.incrementAndGet();
            try {
                var positions = facade.positionsAt(key);
                var type = key instanceof TetreeKey ? BuildType.ESVT : BuildType.ESVO;
                var data = doBuildFromPositions(key, positions, type);
                totalBuildTimeNs.addAndGet(clock.nanoTime() - startNs);
                future.complete(new BuiltKeyedRegion(key, type, data, buildVersion));
            } catch (Exception e) {
                failedBuilds.incrementAndGet();
                future.completeExceptionally(e);
            }
        });
        return future;
    }

    /**
     * Derive cell bounds from a SpatialKey<?> for use in voxel conversion.
     */
    private static RegionBounds boundsFromKey(SpatialKey<?> key) {
        return switch (key) {
            case MortonKey mk -> {
                var coords = MortonCurve.decode(mk.getMortonCode());
                var size = (float) Constants.lengthAtLevel(mk.getLevel());
                yield new RegionBounds(coords[0], coords[1], coords[2],
                                       coords[0] + size, coords[1] + size, coords[2] + size);
            }
            case TetreeKey<?> tk -> {
                var verts = Tet.tetrahedron(tk).coordinates();
                float minX = verts[0].x, maxX = verts[0].x;
                float minY = verts[0].y, maxY = verts[0].y;
                float minZ = verts[0].z, maxZ = verts[0].z;
                for (var v : verts) {
                    if (v.x < minX) minX = v.x;
                    if (v.x > maxX) maxX = v.x;
                    if (v.y < minY) minY = v.y;
                    if (v.y > maxY) maxY = v.y;
                    if (v.z < minZ) minZ = v.z;
                    if (v.z > maxZ) maxZ = v.z;
                }
                // Avoid zero-size bounds (degenerate tet): add epsilon
                if (maxX == minX) maxX = minX + 1;
                if (maxY == minY) maxY = minY + 1;
                if (maxZ == minZ) maxZ = minZ + 1;
                yield new RegionBounds(minX, minY, minZ, maxX, maxY, maxZ);
            }
            default -> throw new IllegalArgumentException("Unknown key type: " + key.getClass());
        };
    }

    /**
     * Build serialized voxel data from positions within a SpatialKey<?> cell.
     */
    private byte[] doBuildFromPositions(SpatialKey<?> key, List<Point3f> positions, BuildType type) throws IOException {
        var bounds = boundsFromKey(key);
        var voxels = positionsToVoxels(positions, bounds);
        if (type == BuildType.ESVO) {
            return buildAndSerializeESVO(voxels);
        } else {
            return buildAndSerializeESVT(voxels);
        }
    }

    /**
     * One admitted build: the request, a submission sequence that breaks ties between requests with equal
     * priority and timestamp (two invisible builds scheduled in the same millisecond must both stay
     * evictable), the future its caller holds, and who claimed it, the worker or an eviction.
     */
    private static final class QueuedBuild implements Comparable<QueuedBuild> {
        static final int QUEUED = 0;
        static final int RUNNING = 1;
        static final int EVICTED = 2;

        final BuildRequest request;
        final long sequence;
        final CompletableFuture<BuiltRegion> future = new CompletableFuture<>();
        final AtomicInteger state = new AtomicInteger(QUEUED);

        QueuedBuild(BuildRequest request, long sequence) {
            this.request = request;
            this.sequence = sequence;
        }

        @Override
        public int compareTo(QueuedBuild other) {
            int c = request.compareTo(other.request);
            return c != 0 ? c : Long.compare(sequence, other.sequence);
        }
    }

    // ===== Inner Records and Exceptions =====

    /**
     * Build request with priority ordering.
     *
     * <p>Priority: Visible builds execute before invisible builds.
     * Within same visibility, older requests execute first (FIFO).
     */
    public record BuildRequest(
            RegionId regionId,
            List<Point3f> positions,
            RegionBounds bounds,
            int lodLevel,
            boolean visible,
            BuildType type,
            long timestamp
    ) implements Comparable<BuildRequest> {

        /**
         * Compact constructor with defensive copy to prevent external mutation.
         */
        public BuildRequest {
            positions = List.copyOf(positions);
        }

        @Override
        public int compareTo(BuildRequest other) {
            // Visible builds have priority over invisible
            if (this.visible != other.visible) {
                return this.visible ? -1 : 1;
            }
            // Within same visibility, older requests first (FIFO)
            return Long.compare(this.timestamp, other.timestamp);
        }
    }

    /**
     * Built region with serialized data and metadata.
     */
    public record BuiltRegion(
            RegionId regionId,
            int lodLevel,
            BuildType type,
            byte[] serializedData,
            boolean compressed,
            long buildTimeNs,
            long timestamp,
            long buildVersion
    ) {
        /**
         * Estimate memory size of this built region.
         *
         * @return Estimated size in bytes (serialized data + overhead)
         */
        public long estimatedSizeBytes() {
            // Serialized data + 80 bytes overhead for record fields
            return serializedData.length + 80L;
        }
    }

    /**
     * Build type (ESVO octree or ESVT tetree).
     */
    public enum BuildType {
        ESVO,
        ESVT
    }

    /**
     * Exception thrown when build queue is full and cannot accept new builds.
     */
    public static class BuildQueueFullException extends Exception {
        public BuildQueueFullException(String message) {
            super(message);
        }
    }

    /**
     * Exception thrown when circuit breaker is open for a region.
     */
    public static class CircuitBreakerOpenException extends Exception {
        public CircuitBreakerOpenException(String message) {
            super(message);
        }
    }

    /**
     * Circuit breaker state for tracking build failures (C3 implementation).
     *
     * <p>After configured consecutive failures, block retries for configured timeout.
     * <p>Thread-safe: Uses AtomicInteger and AtomicLong to ensure visibility and
     * atomicity of concurrent updates from multiple build worker threads.
     */
    static class CircuitBreakerState {
        private final AtomicInteger consecutiveFailures;
        private final AtomicLong lastFailureTime;

        CircuitBreakerState() {
            this.consecutiveFailures = new AtomicInteger(0);
            this.lastFailureTime = new AtomicLong(0);
        }

        /**
         * Record a build failure.
         * <p>Thread-safe: Atomic increment and update operations.
         */
        void recordFailure(long currentTimeMs) {
            consecutiveFailures.incrementAndGet();
            lastFailureTime.set(currentTimeMs);
        }

        /**
         * Check if circuit breaker is open (blocking retries).
         *
         * @param currentTimeMs Current time in milliseconds
         * @param timeoutMs Circuit breaker timeout
         * @param failureThreshold Consecutive failures before opening
         * @return true if circuit breaker is open
         */
        boolean isOpen(long currentTimeMs, long timeoutMs, int failureThreshold) {
            if (consecutiveFailures.get() >= failureThreshold) {
                long timeSinceFailure = currentTimeMs - lastFailureTime.get();
                return timeSinceFailure < timeoutMs;
            }
            return false;
        }

        /**
         * Get consecutive failure count.
         * <p>Thread-safe: Atomic read operation.
         */
        int getConsecutiveFailures() {
            return consecutiveFailures.get();
        }
    }
}
