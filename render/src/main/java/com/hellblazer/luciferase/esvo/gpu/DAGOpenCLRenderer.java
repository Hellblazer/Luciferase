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
package com.hellblazer.luciferase.esvo.gpu;

import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.dag.DAGOctreeData;
import com.hellblazer.luciferase.esvo.gpu.beam.BeamKernelSelector;
import com.hellblazer.luciferase.esvo.gpu.beam.BeamOptimizationGate;
import com.hellblazer.luciferase.esvo.gpu.beam.BeamTree;
import com.hellblazer.luciferase.esvo.gpu.beam.BeamTreeBuilder;
import com.hellblazer.luciferase.esvo.gpu.beam.Ray;
import com.hellblazer.luciferase.esvo.gpu.beam.RayCoherenceAnalyzer;
import com.hellblazer.luciferase.esvo.gpu.beam.StreamCActivationDecision;
import com.hellblazer.luciferase.resource.compute.ComputeKernel;
import com.hellblazer.luciferase.resource.compute.opencl.OpenCLKernel;
import com.hellblazer.luciferase.sparse.core.CoordinateSpace;
import com.hellblazer.luciferase.sparse.core.PointerAddressingMode;
import com.hellblazer.luciferase.sparse.gpu.AbstractOpenCLRenderer;
import com.hellblazer.luciferase.sparse.gpu.GPUAutoTuner;
import com.hellblazer.luciferase.sparse.gpu.GPUTuningProfileLoader;
import com.hellblazer.luciferase.sparse.gpu.GPUVendor;
import com.hellblazer.luciferase.sparse.gpu.WorkgroupConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.lwjgl.opencl.CL10.*;
import static org.lwjgl.system.MemoryUtil.*;

/**
 * F3.1: GPU-Accelerated DAG Ray Traversal Renderer
 *
 * Implements ray traversal for Sparse Voxel DAGs using OpenCL.
 * Uses absolute addressing (direct child pointer lookup) for performance.
 *
 * @author hal.hildebrand
 */
public class DAGOpenCLRenderer extends AbstractOpenCLRenderer<ESVONodeUnified, DAGOctreeData> {
    private static final Logger log = LoggerFactory.getLogger(DAGOpenCLRenderer.class);

    // Stream B: GPU Auto-Tuning Infrastructure
    private com.hellblazer.luciferase.sparse.gpu.GPUCapabilities gpuCapabilities;
    private WorkgroupConfig tuningConfig;
    private GPUAutoTuner autoTuner;
    private GPUTuningProfileLoader profileLoader;
    private final String cacheDirectory;

    // Raw cl_mem handles for ByteBuffer upload
    private long clNodeBuffer;
    private long clChildPointersBuffer; // The node indices the children of a node are read from (absolute addressing)
    private long clFarPointersBuffer;   // For a node with the far flag, the entry of the child-pointer buffer where its children begin
    private int nodeCount; // Number of nodes in DAG (for kernel arg2)
    private int overflowedRays;
    private int invalidRays;
    private int uploadedChildPointerCount;
    private int uploadedFarPointerCount;

    // Scene bounds derived from coordinate space (ESVO uses [0,1] normalized coordinates)
    private static final CoordinateSpace COORD_SPACE = CoordinateSpace.UNIT_CUBE;
    private final float[] sceneMin = {COORD_SPACE.getMin(), COORD_SPACE.getMin(), COORD_SPACE.getMin()};
    private final float[] sceneMax = {COORD_SPACE.getMax(), COORD_SPACE.getMax(), COORD_SPACE.getMax()};

    // Phase 4.2.2b: Batch kernel support
    protected OpenCLKernel batchKernel;
    private volatile boolean useBatchKernel = false;
    private volatile int currentRaysPerItem = 1;

    // Phase 4.2.2c: Coherence analysis infrastructure
    private RayCoherenceAnalyzer coherenceAnalyzer;
    private StreamCActivationDecision activationDecision;
    private DAGOctreeData lastDAGData;
    private int coherenceSampleInterval = 10;
    private int framesSinceCoherenceSample = 0;

    // Phase 5a.2: Beam Tree and Kernel Selection
    private BeamKernelSelector beamKernelSelector;
    private BeamTree beamTree;
    private volatile boolean useBeamOptimization = false;

    // Phase 5a.3: Tile-based adaptive execution
    private com.hellblazer.luciferase.render.tile.TileBasedDispatcher tileDispatcher;
    private volatile boolean useTileBasedDispatch = false;

    /**
     * Create a DAG-aware GPU renderer with specified output dimensions
     */
    public DAGOpenCLRenderer(int width, int height) {
        this(width, height, System.getProperty("user.home") + "/.cache/luciferase/gpu-tuning");
    }

    /**
     * Create renderer with custom cache directory (for testing)
     */
    public DAGOpenCLRenderer(int width, int height, String cacheDirectory) {
        super(width, height);
        this.cacheDirectory = cacheDirectory;
        this.profileLoader = new GPUTuningProfileLoader();

        // Phase 5a.3: Check if tile-based dispatch should be enabled
        var enableTileDispatch = System.getProperty("ENABLE_TILE_DISPATCH");
        if ("true".equalsIgnoreCase(enableTileDispatch)) {
            useTileBasedDispatch = true;
            log.info("Tile-based dispatch enabled via ENABLE_TILE_DISPATCH system property");
        }
    }

    @Override
    protected String getRendererName() {
        return "DAGOpenCLRenderer";
    }

    @Override
    protected String getKernelSource() {
        return DAGKernels.getOpenCLKernel();
    }

    @Override
    protected String getKernelEntryPoint() {
        return "rayTraverseDAG";  // Primary kernel; batch kernel created separately
    }

    /**
     * Phase 4.2.2b + 5a.3: Hook called after main kernel compilation.
     * Initializes batch kernel for coherence-based switching and tile-based dispatcher.
     */
    @Override
    protected void onKernelCompiled() {
        initializeBatchKernel();
        initializeTileDispatcher();
    }

    /**
     * Phase 4.2.2b: Initialize batch kernel after main kernel is compiled.
     * Called from onKernelCompiled() hook.
     */
    protected void initializeBatchKernel() {
        if (kernel == null) {
            throw new IllegalStateException("Main kernel must be initialized first");
        }

        try {
            // Create batch kernel from same source with same build options
            // Both kernels come from the same source file (dag_ray_traversal.cl)
            var kernelSource = getKernelSource();
            var buildOptions = getBuildOptions();

            // Create a new kernel instance for batch processing
            batchKernel = com.hellblazer.luciferase.resource.compute.opencl.OpenCLKernel.create("rayTraverseDAGBatch");
            if (buildOptions != null && !buildOptions.isEmpty()) {
                batchKernel.compile(kernelSource, "rayTraverseDAGBatch", buildOptions);
            } else {
                batchKernel.compile(kernelSource, "rayTraverseDAGBatch");
            }
            log.info("Batch kernel compiled successfully");
        } catch (Exception e) {
            log.warn("Failed to compile batch kernel, batch mode disabled", e);
            batchKernel = null;
            useBatchKernel = false;
        }
    }

    /**
     * Phase 5a.3: Initialize tile-based dispatcher after main kernel compilation.
     * Only initializes if useTileBasedDispatch flag is set.
     * Called from onKernelCompiled() hook.
     */
    protected void initializeTileDispatcher() {
        if (!useTileBasedDispatch) {
            return; // Tile dispatch not enabled
        }

        if (coherenceAnalyzer == null) {
            initializeCoherenceAnalysis(); // Ensure coherence analyzer is available
        }

        try {
            var config = getTileConfiguration();
            if (config == null) {
                log.warn("Cannot create tile configuration, tile dispatch disabled");
                useTileBasedDispatch = false;
                return;
            }

            // Create coherence analyzer adapter for beam.Ray type
            com.hellblazer.luciferase.render.tile.TileBasedDispatcher.CoherenceAnalyzer analyzer =
                (rays, dag) -> {
                    // Convert beam.Ray[] to ESVORay[] for existing analyzer
                    var esvoRays = new com.hellblazer.luciferase.esvo.core.ESVORay[rays.length];
                    for (int i = 0; i < rays.length; i++) {
                        var r = rays[i];
                        esvoRays[i] = new com.hellblazer.luciferase.esvo.core.ESVORay(
                            r.origin().x, r.origin().y, r.origin().z,
                            r.direction().x, r.direction().y, r.direction().z
                        );
                        esvoRays[i].prepareForTraversal();
                    }
                    return coherenceAnalyzer.analyzeCoherence(esvoRays, dag);
                };

            // Create BeamTree factory
            com.hellblazer.luciferase.render.tile.TileBasedDispatcher.BeamTreeFactory factory =
                (rays, rayIndices, dag, coherenceScore) -> {
                    // Extract subset of rays for this tile
                    var tileRays = new Ray[rayIndices.length];
                    for (int i = 0; i < rayIndices.length; i++) {
                        tileRays[i] = rays[rayIndices[i]];
                    }

                    return BeamTreeBuilder.from(tileRays)
                            .withCoherenceThreshold(0.3)
                            .withMaxBatchSize(16)
                            .build();
                };

            // Create dispatcher with 0.7 coherence threshold from Phase 5a.2
            tileDispatcher = new com.hellblazer.luciferase.render.tile.TileBasedDispatcher(
                config, 0.7, analyzer, factory
            );

            log.info("Tile-based dispatcher initialized: {}x{} frame, {}x{} tiles",
                    frameWidth, frameHeight, config.tilesX(), config.tilesY());

        } catch (Exception e) {
            log.warn("Failed to initialize tile dispatcher, tile-based dispatch disabled", e);
            tileDispatcher = null;
            useTileBasedDispatch = false;
        }
    }

    /**
     * Phase 5a.3: Get tile configuration for current frame dimensions.
     * Uses 16x16 pixel tiles as standard configuration.
     *
     * @return tile configuration or null if frame dimensions invalid
     */
    protected com.hellblazer.luciferase.render.tile.TileConfiguration getTileConfiguration() {
        if (frameWidth <= 0 || frameHeight <= 0) {
            return null;
        }
        return com.hellblazer.luciferase.render.tile.TileConfiguration.from(frameWidth, frameHeight, 16);
    }

    /**
     * Phase 4.2.2b: Check if batch kernel is available for dynamic selection.
     * Used for testing and debugging kernel initialization.
     *
     * @return true if batch kernel compiled successfully
     */
    public boolean isBatchKernelAvailable() {
        return batchKernel != null;
    }

    /**
     * Phase 5a.3: Check if tile-based dispatch is enabled.
     * Used for testing and validation.
     *
     * @return true if tile dispatch enabled and dispatcher initialized
     */
    public boolean isTileDispatchEnabled() {
        return useTileBasedDispatch && tileDispatcher != null;
    }

    /**
     * Phase 5a.3: Get the tile-based dispatcher for testing and metrics.
     *
     * @return tile dispatcher or null if not initialized
     */
    public com.hellblazer.luciferase.render.tile.TileBasedDispatcher getTileDispatcher() {
        return tileDispatcher;
    }

    /**
     * Get the main kernel for testing and debugging.
     *
     * @return main ray traversal kernel (never null after initialization)
     */
    public ComputeKernel getKernel() {
        return kernel;
    }

    /**
     * Check if renderer has been initialized and is ready for rendering.
     *
     * @return true if initialize() completed successfully
     */
    public boolean isInitialized() {
        return initialized;
    }

    /**
     * Phase 4.2.2c: Initialize coherence analysis infrastructure.
     * Must be called after DAG data is available.
     */
    protected void initializeCoherenceAnalysis() {
        if (coherenceAnalyzer == null) {
            coherenceAnalyzer = new RayCoherenceAnalyzer();
            activationDecision = new StreamCActivationDecision();
            log.info("Coherence analysis infrastructure initialized");
        }
    }

    /**
     * Phase 4.2.2c + Phase 5a.2: Update coherence analysis and kernel selection if needed.
     * Samples every N frames to avoid overhead.
     *
     * Phase 5a.2 enhancement: Builds BeamTree and uses BeamKernelSelector for intelligent
     * kernel choice based on ray coherence and spatial organization.
     */
    private void updateCoherenceIfNeeded() {
        if (coherenceAnalyzer == null || lastDAGData == null || cpuRayBuffer == null) {
            return;
        }

        framesSinceCoherenceSample++;
        if (framesSinceCoherenceSample < coherenceSampleInterval) {
            return;
        }
        framesSinceCoherenceSample = 0;

        // Convert FloatBuffer to ray arrays for both coherence analysis and beam tree
        // Buffer layout: originX, originY, originZ, directionX, directionY, directionZ, tmin, tmax
        cpuRayBuffer.rewind();
        var esvoRays = new com.hellblazer.luciferase.esvo.core.ESVORay[rayCount];
        var beamRays = new Ray[rayCount];

        for (int i = 0; i < rayCount; i++) {
            float originX = cpuRayBuffer.get();
            float originY = cpuRayBuffer.get();
            float originZ = cpuRayBuffer.get();
            float directionX = cpuRayBuffer.get();
            float directionY = cpuRayBuffer.get();
            float directionZ = cpuRayBuffer.get();
            cpuRayBuffer.get(); // skip tmin
            cpuRayBuffer.get(); // skip tmax

            // Create ESVO ray for legacy coherence analysis
            esvoRays[i] = new com.hellblazer.luciferase.esvo.core.ESVORay(
                originX, originY, originZ,
                directionX, directionY, directionZ
            );
            esvoRays[i].prepareForTraversal();

            // Create beam ray for BeamTree (Phase 5a.2)
            beamRays[i] = new Ray(
                new javax.vecmath.Point3f(originX, originY, originZ),
                new javax.vecmath.Vector3f(directionX, directionY, directionZ)
            );
        }

        // Measure coherence of ray batch (existing infrastructure)
        double coherence = coherenceAnalyzer.analyzeCoherence(esvoRays, lastDAGData);

        // Phase 5a.2: Build BeamTree and use BeamKernelSelector for kernel decision
        try {
            beamTree = BeamTreeBuilder.from(beamRays)
                    .withCoherenceThreshold(0.3)
                    .withMaxBatchSize(currentRaysPerItem > 0 ? currentRaysPerItem : 16)
                    .build();

            if (beamKernelSelector == null) {
                beamKernelSelector = new BeamKernelSelector();
            }

            var kernelChoice = beamKernelSelector.selectKernel(beamTree);
            useBatchKernel = (kernelChoice == BeamKernelSelector.KernelChoice.BATCH);
            useBeamOptimization = useBatchKernel;

            // Calculate optimal rays per item based on coherence
            if (useBatchKernel) {
                currentRaysPerItem = calculateRaysPerItem(coherence);
            } else {
                currentRaysPerItem = 1; // Single-ray mode
            }

            log.debug("Coherence + BeamTree analysis: score={}, kernel={}, raysPerItem={}, beams={}",
                    String.format("%.3f", coherence), useBatchKernel ? "BATCH" : "SINGLE_RAY", currentRaysPerItem,
                    beamTree.getStatistics().totalBeams());

        } catch (Exception e) {
            log.warn("BeamTree construction failed, falling back to threshold-based selection", e);
            // Fallback to simple threshold-based selection
            useBatchKernel = (coherence >= 0.5);
            if (useBatchKernel) {
                currentRaysPerItem = calculateRaysPerItem(coherence);
            } else {
                currentRaysPerItem = 1;
            }
            useBeamOptimization = false;
        }
    }

    /**
     * Phase 5a.2: Get current BeamTree for testing and metrics collection.
     *
     * @return current BeamTree or null if not yet built
     */
    public BeamTree getBeamTree() {
        return beamTree;
    }

    /**
     * Phase 5a.2: Get kernel selection metrics.
     *
     * @return selection metrics or null if selector not initialized
     */
    public BeamKernelSelector.SelectionMetrics getBeamKernelMetrics() {
        return beamKernelSelector != null ? beamKernelSelector.getMetrics() : null;
    }

    /**
     * Phase 5a.2: Check if beam optimization is enabled.
     *
     * @return true if BeamTree optimization is active
     */
    public boolean isBeamOptimizationEnabled() {
        return useBeamOptimization;
    }

    /**
     * Phase 4.2.2c: Calculate optimal raysPerItem from coherence score.
     * Linear scaling: 0.5 coherence -> 8 rays/item, 1.0 coherence -> 16 rays/item
     */
    private int calculateRaysPerItem(double coherenceScore) {
        return Math.max(1, Math.min(16, (int) Math.ceil(coherenceScore * 16.0)));
    }

    @Override
    protected boolean hasDataUploaded() {
        return clNodeBuffer != 0;
    }

    @Override
    protected void allocateTypeSpecificBuffers() {
        // Initialize empty buffers
        clNodeBuffer = 0;
        clChildPointersBuffer = 0;
        clFarPointersBuffer = 0;
    }

    @Override
    protected void validateData(DAGOctreeData data) {
        var problem = KernelTreeCheck.problem(data);
        if (problem != null) {
            throw new IllegalArgumentException("The OpenCL kernel cannot walk this DAG: " + problem);
        }
    }

    @Override
    protected void uploadDataBuffers(DAGOctreeData data) {
        // Validate absolute addressing. Defensive: currently unreachable via the type contract —
        // DAGOctreeData.getAddressingMode() defaults to ABSOLUTE and no implementation overrides it
        // (Luciferase-7f77k). Kept to fail loudly if a non-ABSOLUTE DAGOctreeData is ever introduced.
        if (data.getAddressingMode() != PointerAddressingMode.ABSOLUTE) {
            throw new IllegalArgumentException("DAG must use absolute addressing");
        }

        // Release old buffers if exist (re-upload). Untrack + reset to 0 to match the dispose path: the old
        // handle was tracked by createRawBuffer; releasing without untracking would leave a freed handle in
        // trackedRawHandles for dispose() to double-free (Luciferase-qe8p0).
        if (clNodeBuffer != 0) {
            clReleaseMemObject(clNodeBuffer);
            untrackRawHandle(clNodeBuffer);
            clNodeBuffer = 0;
        }
        if (clChildPointersBuffer != 0) {
            clReleaseMemObject(clChildPointersBuffer);
            untrackRawHandle(clChildPointersBuffer);
            clChildPointersBuffer = 0;
        }
        if (clFarPointersBuffer != 0) {
            clReleaseMemObject(clFarPointersBuffer);
            untrackRawHandle(clFarPointersBuffer);
            clFarPointersBuffer = 0;
        }

        // Store node count for kernel arguments (Phase 4.2.2a)
        this.nodeCount = data.nodeCount();

        // Store DAG data for coherence analysis (Phase 4.2.2c)
        this.lastDAGData = data;

        // Convert DAG data to ByteBuffer
        var nodeData = dagToByteBuffer(data);
        try {
            // CL_MEM_COPY_HOST_PTR copies at creation time; safe to free host buffer after.
            clNodeBuffer = createRawBuffer(nodeData, CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR);
        } finally {
            memFree(nodeData);
        }

        // The child-pointer array: the child of a node in a slot is childPointers[childPtr + rank of the slot], so the
        // kernel reads it (it used to be a 1-uint dummy and the kernel took childPtr + octant as the child index,
        // Luciferase-r8jrw). A tree of one node has no entries; OpenCL refuses a buffer of no bytes, so a stub stands in.
        var childPointers = data.getChildPointers();
        uploadedChildPointerCount = childPointers == null ? 0 : childPointers.length;
        clChildPointersBuffer = uploadTable(childPointers);

        // The far table: a node with the far flag holds an index into it, and it holds the entry of the child-pointer
        // array where the children of the node begin (a DAG whose children all begin below entry 16384 has none).
        var farPointers = data.getFarPointers();
        uploadedFarPointerCount = farPointers == null ? 0 : farPointers.length;
        clFarPointersBuffer = uploadTable(farPointers);
    }

    /** A buffer of the ints of {@code table}; OpenCL refuses a buffer of no bytes, so an empty table gets one zero uint. */
    private long uploadTable(int[] table) {
        int entries = table == null ? 0 : table.length;
        var data = memAlloc(Math.max(1, entries) * Integer.BYTES);
        data.order(ByteOrder.nativeOrder());
        try {
            for (int i = 0; i < entries; i++) {
                data.putInt(table[i]);
            }
            while (data.hasRemaining()) {
                data.put((byte) 0);
            }
            data.flip();
            return createRawBuffer(data, CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR);
        } finally {
            memFree(data);
        }
    }

    /**
     * Convert DAGOctreeData to ByteBuffer for GPU upload.
     * Each node is 8 bytes (2 ints: childDescriptor + attributes).
     */
    private ByteBuffer dagToByteBuffer(DAGOctreeData data) {
        int nodeCount = data.nodeCount();
        var buffer = memAlloc(nodeCount * ESVONodeUnified.SIZE_BYTES);
        buffer.order(ByteOrder.nativeOrder());

        // Get all nodes from DAG
        var nodes = data.nodes();

        for (var node : nodes) {
            if (node != null) {
                buffer.putInt(node.getChildDescriptor());
                buffer.putInt(node.getContourDescriptor());
            } else {
                // Empty node
                buffer.putInt(0);
                buffer.putInt(0);
            }
        }

        buffer.flip();
        return buffer;
    }

    @Override
    protected void executeKernel() throws ComputeKernel.KernelExecutionException {
        // Phase 5a.3: Fail loud when tile-based dispatch is requested but the
        // KernelExecutor implementation is not complete. Both the fully-initialized
        // path (tileDispatcher != null) and the partially-initialized path (dispatcher
        // still null after init) must refuse rather than silently fall through to the
        // standard kernel and produce an unexpected result.
        if (useTileBasedDispatch) {
            executeTileBasedDispatch();  // always throws UnsupportedOperationException
            return;
        }

        // Phase 4.2.2a: Fix kernel argument alignment - override to set correct order
        // Kernel expects: nodePool, childPointers, nodeCount, rays, rayCount, results[, raysPerItem for batch], childPointerCount, farPointers, farPointerCount

        // Phase 4.2.2c: Initialize and update coherence analysis
        if (coherenceAnalyzer == null && batchKernel != null) {
            initializeCoherenceAnalysis();
        }
        updateCoherenceIfNeeded();

        // Snapshot volatile flags ONCE so the kernel selection and the arg-dispatch branch
        // see an identical view even if another thread toggles useBatchKernel mid-method.
        final boolean useBatch = this.useBatchKernel;
        final int raysPerItem = this.currentRaysPerItem;

        var activeKernel = useBatch ? batchKernel : kernel;
        if (activeKernel == null) {
            throw new IllegalStateException("Kernel not initialized");
        }

        // Phase 4.2.2a: Set kernel arguments in correct order for dag_ray_traversal.cl
        // Use activeKernel directly (no shared-field mutation) so concurrent executeKernel
        // calls cannot observe each other's kernel choice via the shared 'kernel' field.
        activeKernel.setRawBufferArg(0, clNodeBuffer);                      // arg0: nodePool
        activeKernel.setRawBufferArg(1, clChildPointersBuffer);        // arg1: childPointers (node indices the children are read from)
        activeKernel.setIntArg(2, nodeCount);                               // arg2: nodeCount
        activeKernel.setBufferArg(3, rayBuffer, ComputeKernel.BufferAccess.READ);  // arg3: rays
        activeKernel.setIntArg(4, rayCount);                                // arg4: rayCount

        if (useBatch) {
            // Batch kernel: raysPerItem then results
            activeKernel.setIntArg(5, raysPerItem);            // arg5: raysPerItem
            activeKernel.setBufferArg(6, resultBuffer, ComputeKernel.BufferAccess.WRITE); // arg6: results
            activeKernel.setIntArg(7, uploadedChildPointerCount);   // arg7: entries of the child-pointer table
            activeKernel.setRawBufferArg(8, clFarPointersBuffer);   // arg8: farPointers
            activeKernel.setIntArg(9, uploadedFarPointerCount);     // arg9: entries of the far table

            // Adjust global work size for batch kernel
            int workItems = (rayCount + raysPerItem - 1) / raysPerItem;
            long adjustedGlobal = ((workItems + LOCAL_WORK_SIZE - 1) / LOCAL_WORK_SIZE) * LOCAL_WORK_SIZE;
            activeKernel.execute((int) adjustedGlobal, 1, 1, LOCAL_WORK_SIZE, 1, 1);
        } else {
            // Single-ray kernel
            activeKernel.setBufferArg(5, resultBuffer, ComputeKernel.BufferAccess.WRITE); // arg5: results
            activeKernel.setIntArg(6, uploadedChildPointerCount);   // arg6: entries of the child-pointer table
            activeKernel.setRawBufferArg(7, clFarPointersBuffer);   // arg7: farPointers
            activeKernel.setIntArg(8, uploadedFarPointerCount);     // arg8: entries of the far table

            long adjustedGlobal = ((rayCount + LOCAL_WORK_SIZE - 1) / LOCAL_WORK_SIZE) * LOCAL_WORK_SIZE;
            activeKernel.execute((int) adjustedGlobal, 1, 1, LOCAL_WORK_SIZE, 1, 1);
        }

        activeKernel.finish();
    }

    /**
     * Phase 5a.3: Execute rendering using tile-based adaptive dispatch.
     * Converts CPU ray buffer to Ray[] array, dispatches tiles, and collects results.
     */
    private void executeTileBasedDispatch() throws ComputeKernel.KernelExecutionException {
        // Fail loud: KernelExecutor is not yet implemented. Rather than building rays and
        // discovering the failure deep inside dispatchFrame, reject here so the caller
        // gets a clear error and does NOT observe a silent all-miss frame.
        throw new UnsupportedOperationException(
            "Tile-based dispatch path (-DENABLE_TILE_DISPATCH) is selected but the "
            + "KernelExecutor GPU implementation is not yet complete. "
            + "Unset ENABLE_TILE_DISPATCH to use the standard kernel path.");
    }

    /**
     * Phase 5a.3: Execute rendering using tile-based adaptive dispatch.
     * Converts CPU ray buffer to Ray[] array, dispatches tiles, and collects results.
     * NOTE: Currently unreachable — executeTileBasedDispatch() throws UnsupportedOperationException
     * until KernelExecutor is fully implemented.
     */
    @SuppressWarnings("unused")
    private void executeTileBasedDispatchImpl() throws ComputeKernel.KernelExecutionException {
        // Convert cpuRayBuffer to Ray[] array
        cpuRayBuffer.rewind();
        var rays = new Ray[rayCount];
        for (int i = 0; i < rayCount; i++) {
            float originX = cpuRayBuffer.get();
            float originY = cpuRayBuffer.get();
            float originZ = cpuRayBuffer.get();
            float directionX = cpuRayBuffer.get();
            float directionY = cpuRayBuffer.get();
            float directionZ = cpuRayBuffer.get();
            cpuRayBuffer.get(); // skip tmin
            cpuRayBuffer.get(); // skip tmax

            rays[i] = new Ray(
                new javax.vecmath.Point3f(originX, originY, originZ),
                new javax.vecmath.Vector3f(directionX, directionY, directionZ)
            );
        }

        // Execute tile-based dispatch
        tileDispatcher.dispatchFrame(rays, frameWidth, frameHeight, lastDAGData, createKernelExecutor());
    }

    /**
     * Phase 5a.3: KernelExecutor adapter stub — NOT IMPLEMENTED.
     *
     * <p>This method exists to satisfy the {@link com.hellblazer.luciferase.render.tile.KernelExecutor}
     * contract required by {@link com.hellblazer.luciferase.render.tile.TileBasedDispatcher}.
     * GPU tile execution is not yet implemented; every method throws
     * {@link UnsupportedOperationException} so that enabling the tile-dispatch path
     * via {@code -DENABLE_TILE_DISPATCH} fails loudly rather than silently producing
     * an all-miss (zeroed) frame.
     */
    private com.hellblazer.luciferase.render.tile.KernelExecutor createKernelExecutor() {
        return new com.hellblazer.luciferase.render.tile.KernelExecutor() {
            @Override
            public void executeBatch(Ray[] rays, int[] rayIndices, int raysPerItem) {
                throw new UnsupportedOperationException(
                    "Tile-based batch GPU execution is not implemented. "
                    + "Disable -DENABLE_TILE_DISPATCH until KernelExecutor is fully implemented.");
            }

            @Override
            public void executeSingleRay(Ray[] rays, int[] rayIndices) {
                throw new UnsupportedOperationException(
                    "Tile-based single-ray GPU execution is not implemented. "
                    + "Disable -DENABLE_TILE_DISPATCH until KernelExecutor is fully implemented.");
            }

            @Override
            public com.hellblazer.luciferase.render.tile.RayResult getResult(int rayIndex) {
                throw new UnsupportedOperationException(
                    "Tile-based result retrieval is not implemented. "
                    + "Disable -DENABLE_TILE_DISPATCH until KernelExecutor is fully implemented.");
            }
        };
    }

    @Override
    protected void setKernelArguments() {
        // Phase 4.2.2a: Arguments now set in executeKernel() - this hook is unused
        // but must remain for compatibility with AbstractOpenCLRenderer contract
    }

    @Override
    protected void readTypeSpecificResults() {
        // The result of a ray is the hit point and the distance: -1 for a miss, -2 for a ray that ran out of stack, -3 for a ray that met an index the DAG does not have
        int overflowed = 0, invalid = 0;
        for (int i = 0; i < rayCount; i++) {
            float distance = cpuResultBuffer.get(i * RESULT_SIZE_FLOATS + 3);
            if (distance == -2.0f) {
                overflowed++;
            } else if (distance == -3.0f) {
                invalid++;
            }
        }
        overflowedRays = overflowed;
        invalidRays = invalid;
        if (invalid > 0) {
            log.error("{} of {} rays met a child index the DAG does not have; those rays show no hit", invalid, rayCount);
        }
        if (overflowed > 0) {
            log.error("{} of {} rays ran out of traversal stack: the DAG is deeper than MAX_TRAVERSAL_DEPTH; those rays show no hit",
                      overflowed, rayCount);
        }
    }

    /** How many rays of the last frame met a child that is no node or a child-pointer entry the table lacks: 0 for a DAG this renderer accepted. */
    public int invalidRays() {
        return invalidRays;
    }

    /** How many rays of the last frame the kernel gave up on because its stack was too small for the tree. */
    public int overflowedRays() {
        return overflowedRays;
    }

    /**
     * The hit results of the last frame, 4 floats per ray: hit point and distance (-1 for a miss, -2 for a stack overflow, -3 for an index the DAG does not have).
     * <p><b>For testing only.</b>
     */
    public java.nio.FloatBuffer getResultBufferForTesting() {
        cpuResultBuffer.rewind();
        return cpuResultBuffer;
    }

    @Override
    protected int computePixelColor(float hitX, float hitY, float hitZ, float distance, float[] extraData) {
        // Depth-based coloring similar to ESVO
        if (distance < 0.0f || distance > 1000.0f) {
            // Miss: return black with semi-transparent
            return 0x00000080;
        }

        // Normalize distance to [0, 1] range
        float normalizedDist = Math.min(1.0f, distance / 100.0f);

        // Color based on depth: closer = brighter
        float brightness = 1.0f - normalizedDist;
        int colorValue = (int) (brightness * 255);
        colorValue = Math.max(0, Math.min(255, colorValue));

        // Return as RGBA (R, G, B, A)
        return (colorValue << 24) | (colorValue << 16) | (colorValue << 8) | 0xFF;
    }

    /** Test-only (Luciferase-qe8p0): tracked raw cl_mem handle count, for double-free regression assertions. */
    int trackedRawHandleCountForTest() {
        return trackedRawHandleCount();
    }

    @Override
    protected void disposeTypeSpecificBuffers() {
        // These buffers are allocated via createRawBuffer (uploadDataBuffers), which TRACKS them in the
        // base class's trackedRawHandles. Releasing here without untrackRawHandle leaves the handle tracked,
        // so dispose()'s defensive release loop frees it AGAIN — a double-free that aborts the native OpenCL
        // driver (Luciferase-qe8p0: exit 133 on init+upload+dispose). Untrack immediately after release.
        if (clNodeBuffer != 0) {
            clReleaseMemObject(clNodeBuffer);
            untrackRawHandle(clNodeBuffer);
            clNodeBuffer = 0;
        }

        // Phase 4.2.2a: Release the child-pointer and far-pointer buffers
        if (clChildPointersBuffer != 0) {
            clReleaseMemObject(clChildPointersBuffer);
            untrackRawHandle(clChildPointersBuffer);
            clChildPointersBuffer = 0;
        }
        if (clFarPointersBuffer != 0) {
            clReleaseMemObject(clFarPointersBuffer);
            untrackRawHandle(clFarPointersBuffer);
            clFarPointersBuffer = 0;
        }

        // Phase 4.2.2b: Dispose batch kernel
        if (batchKernel != null) {
            try {
                batchKernel.close();
            } catch (Exception e) {
                log.error("Error closing batch kernel", e);
            }
            batchKernel = null;
        }
    }

    /**
     * Build OpenCL options for DAG traversal kernel.
     *
     * Returns preprocessor defines and compiler flags optimized for DAG absolute addressing:
     * - DAG_TRAVERSAL=1 (enables DAG-specific code paths in kernel)
     * - ABSOLUTE_ADDRESSING=1 (uses childPtr directly without parent offset)
     * - MAX_DEPTH=maxDepth (configures stack depth)
     * - Workgroup size from tuning config if available
     * - Vendor-specific compiler flags (e.g., -D__CUDA_ARCH__ for NVIDIA)
     *
     * @return OpenCL build options string for DAG-optimized kernel
     */
    public String buildOptionsForDAGTraversal() {
        var options = new StringBuilder();

        // DAG-specific defines
        options.append("-DDAG_TRAVERSAL=1 ");
        options.append("-DABSOLUTE_ADDRESSING=1 ");
        options.append("-DMAX_DEPTH=").append(maxDepth).append(" ");

        // Add workgroup size from tuning config if available
        if (tuningConfig != null) {
            options.append("-DWORKGROUP_SIZE=").append(tuningConfig.workgroupSize()).append(" ");
        }

        // Add vendor-specific compiler flags
        if (gpuCapabilities != null) {
            switch (gpuCapabilities.vendor()) {
                case NVIDIA:
                    options.append("-D__CUDA_ARCH__=700 ");
                    options.append("-cl-mad-enable ");
                    break;
                case AMD:
                    options.append("-D__GCN__ ");
                    options.append("-cl-fast-relaxed-math ");
                    break;
                case INTEL:
                    options.append("-cl-fast-relaxed-math ");
                    break;
                default:
                    break;
            }
        }

        return options.toString().trim();
    }

    @Override
    protected String getBuildOptions() {
        return buildOptionsForDAGTraversal();
    }

    /**
     * Stream B Phase 8: Optimize renderer for detected GPU device
     *
     * Called during initialization to:
     * 1. Detect GPU capabilities from the real OpenCL device
     * 2. Load or generate optimal tuning configuration
     * 3. Log tuning metrics
     * 4. Recompile kernel with GPU-optimized build options
     */
    public void optimizeForDevice() {
        gpuCapabilities = detectGPUCapabilities();
        if (gpuCapabilities.vendor() != GPUVendor.UNKNOWN) {
            log.info("Detected GPU: {} {}", gpuCapabilities.vendor().getDisplayName(), gpuCapabilities.model());
        } else {
            log.info("No GPU device detected or OpenCL unavailable; using generic fallback tuning");
        }

        // Try to load cached configuration first
        autoTuner = new GPUAutoTuner(gpuCapabilities, cacheDirectory);
        var cachedConfig = autoTuner.loadFromCache();

        if (cachedConfig.isPresent()) {
            tuningConfig = cachedConfig.get();
            log.info("Loaded tuning from cache: {}", tuningConfig.notes());
        } else {
            // Try to load from predefined profiles
            var profileConfig = profileLoader.loadProfileForDevice(gpuCapabilities);

            if (profileConfig.isPresent()) {
                tuningConfig = profileConfig.get();
                log.info("Loaded tuning from profile: {}", tuningConfig.notes());

                // Cache the profile for future use
                autoTuner.cacheConfiguration(tuningConfig);
            } else {
                // Generate configuration using occupancy calculator
                tuningConfig = autoTuner.selectOptimalConfigFromProfiles();
                log.info("Auto-tuned configuration: {}", tuningConfig.notes());

                // Cache for future use
                autoTuner.cacheConfiguration(tuningConfig);
            }
        }

        // Log tuning metrics for monitoring
        logTuningMetrics();

        // NOTE: Kernel recompilation with build options would happen here
        // Example: recompileKernelWithParameters(tuningConfig);
        // Requires gpu-support framework enhancement
    }

    /**
     * Detect GPU capabilities from the real OpenCL device via GPUVendorDetector.
     *
     * Queries CL_DEVICE_VENDOR, CL_DEVICE_NAME, CL_DEVICE_MAX_COMPUTE_UNITS,
     * CL_DEVICE_LOCAL_MEM_SIZE, and CL_DEVICE_MAX_WORK_GROUP_SIZE.
     * If no device is available (headless / no-GPU environment) returns an
     * honest generic fallback with UNKNOWN vendor — never a hardcoded NVIDIA stub.
     *
     * <p><b>Device selection (Luciferase-ie6v8):</b> when this renderer's {@link #context} is
     * initialized, capabilities are queried for the renderer's <em>actual</em> device
     * ({@code context.getDevice()} — the {@code cl_device_id} its {@code OpenCLContext} selected and
     * runs kernels on) via {@link GPUVendorDetector#getCapabilitiesForDevice(long)}, so tuning
     * matches the real device on multi-GPU / multi-platform hosts rather than
     * {@link GPUVendorDetector#getInstance()}'s global first-GPU scan. Before the context is
     * initialized (e.g. {@code optimizeForDevice()} called pre-{@code initialize()}) it falls back to
     * the global scan (correct on a single-GPU host, but best-effort on multi-GPU — it may not match
     * the device this renderer will run on; detect AFTER initialize() for device-accurate tuning),
     * and to the honest UNKNOWN generic fallback when no device is present — never a hardcoded NVIDIA
     * stub.
     */
    private com.hellblazer.luciferase.sparse.gpu.GPUCapabilities detectGPUCapabilities() {
        // Prefer this renderer's actual device over the global first-GPU scan (Luciferase-ie6v8).
        var detected = GPUCapabilities.none();
        if (context != null && context.isInitialized()) {
            try {
                detected = GPUVendorDetector.getInstance().getCapabilitiesForDevice(context.getDevice());
            } catch (IllegalStateException e) {
                // isInitialized() does not assert device != 0; getDevice() throws if the context is
                // only partially initialized. Treat as "no device" and fall through to the scan.
                log.debug("Context device unavailable despite isInitialized(); falling back to scan: {}",
                          e.getMessage());
            }
        }
        if (!detected.isValid()) {
            // No initialized context/device for this renderer yet (e.g. optimizeForDevice() called
            // before initialize()). Fall back to the global first-GPU scan: correct on a single-GPU
            // host, but best-effort on multi-GPU — it may not match the device this renderer will
            // run on. Callers needing device-accurate tuning must detect AFTER initialize().
            detected = GPUVendorDetector.getInstance().getCapabilities();
        }
        if (detected.isValid()) {
            // Map esvo.gpu.GPUVendor to sparse.gpu.GPUVendor via the vendor string.
            var sparseVendor = GPUVendor.fromVendorString(detected.vendorString());
            // wavefrontSize: use vendor preferred (NVIDIA=32, AMD=64, INTEL=32, APPLE=32, UNKNOWN=32).
            int wavefrontSize = sparseVendor.getTypicalWavefrontSize();
            // localMemoryBytes: cap at Integer.MAX_VALUE for the int field (in practice always < 2 GB).
            int localMemBytes = (int) Math.min(detected.localMemorySize(), Integer.MAX_VALUE);
            // maxRegisters: not directly exposed by OpenCL; use a reasonable vendor default.
            int maxRegisters = 65536;
            return new com.hellblazer.luciferase.sparse.gpu.GPUCapabilities(
                detected.computeUnits(),
                localMemBytes,
                maxRegisters,
                sparseVendor,
                detected.deviceName(),
                wavefrontSize
            );
        }
        // No device available — return honest generic fallback, not a fake NVIDIA stub.
        return new com.hellblazer.luciferase.sparse.gpu.GPUCapabilities(
            0,                   // computeUnits: unknown
            0,                   // localMemoryBytes: unknown
            0,                   // maxRegisters: unknown
            GPUVendor.UNKNOWN,
            "Unknown",
            32                   // wavefrontSize: safe default
        );
    }

    /**
     * Log tuning metrics for monitoring and debugging
     */
    private void logTuningMetrics() {
        if (tuningConfig == null) {
            log.warn("No tuning configuration available");
            return;
        }

        log.info("GPU Workgroup Tuning Metrics:");
        log.info("  Workgroup Size: {}", tuningConfig.workgroupSize());
        log.info("  Max Traversal Depth: {}", tuningConfig.maxTraversalDepth());
        log.info("  Expected Occupancy: {}%", String.format("%.1f", tuningConfig.expectedOccupancy() * 100));
        log.info("  Expected Throughput: {} rays/μs", String.format("%.2f", tuningConfig.expectedThroughput()));
        log.info("  LDS Usage: {} bytes", tuningConfig.calculateLdsUsage());
    }

    /**
     * Get current tuning configuration (for testing)
     */
    public WorkgroupConfig getTuningConfig() {
        return tuningConfig;
    }

    /**
     * Get GPU capabilities (for testing)
     */
    public com.hellblazer.luciferase.sparse.gpu.GPUCapabilities getGPUCapabilities() {
        return gpuCapabilities;
    }
}
