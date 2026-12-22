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
package com.hellblazer.luciferase.esvt.gpu;

import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.resource.UnifiedResourceManager;
import com.hellblazer.luciferase.resource.opengl.BufferResource;
import com.hellblazer.luciferase.resource.opengl.ShaderProgramResource;
import com.hellblazer.luciferase.resource.opengl.ShaderResource;
import com.hellblazer.luciferase.resource.opengl.TextureResource;
import org.lwjgl.system.MemoryStack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Matrix4f;
import javax.vecmath.Vector3f;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;

import static org.lwjgl.opengl.GL43.*;
import static org.lwjgl.system.MemoryStack.stackPush;

/**
 * GPU Compute Shader Renderer for ESVT (Efficient Sparse Voxel Tetrahedra)
 *
 * Manages GLSL compute shaders for tetrahedral ray traversal, using the
 * Moller-Trumbore intersection algorithm and entry-face-based child ordering.
 *
 * Key differences from ESVO ComputeShaderRenderer:
 * - Uses raycast_esvt.comp shader instead of raycast.comp
 * - Uses [0,1] coordinate space instead of [1,2]
 * - Tetrahedral subdivision with type propagation
 *
 * @author hal.hildebrand
 */
public final class ESVTComputeRenderer {
    private static final Logger log = LoggerFactory.getLogger(ESVTComputeRenderer.class);

    // Compute shader workgroup size (must match shader)
    public static final int WORKGROUP_SIZE_X = 8;
    public static final int WORKGROUP_SIZE_Y = 8;
    public static final int WORKGROUP_SIZE_Z = 1;

    // Binding points for shader resources (matches raycast_esvt.comp)
    public static final int ESVT_BUFFER_BINDING = 0;
    public static final int OUTPUT_IMAGE_BINDING = 1;
    public static final int CAMERA_UBO_BINDING = 2;
    public static final int RENDER_FLAGS_UBO_BINDING = 3;
    public static final int COARSE_OUTPUT_BINDING = 4;
    public static final int COARSE_INPUT_BINDING = 5;
    public static final int CONTOUR_BUFFER_BINDING = 6;       // wired Luciferase-z9qq4
    public static final int FAR_POINTER_BUFFER_BINDING = 7;

    // Beam optimization constants
    public static final int DEFAULT_COARSE_SIZE = 4;

    // Render flag bits (must match shader)
    private static final int FLAG_COARSE_PASS = 1;
    private static final int FLAG_USE_COARSE_DATA = 2;
    private static final int FLAG_DISTANCE_OUTPUT = 4;
    private static final int FLAG_LOD_STOP = 8;
    private static final int FLAG_RAY_OUTPUT = 16;

    // Resource manager for GPU resources
    private final UnifiedResourceManager resourceManager = UnifiedResourceManager.getInstance();

    // Managed resources
    private ShaderResource raycastComputeShader;
    private ShaderProgramResource raycastProgram;
    private BufferResource cameraUBO;
    private BufferResource renderFlagsUBO;
    private TextureResource outputTexture;
    private TextureResource coarseTexture;
    private int coarseSampler;

    // Far-pointer SSBO (binding 7). Always bound — contains a 4-byte placeholder
    // when no far pointers are present so the shader binding slot is always valid.
    private BufferResource farPointerSSBO;

    // Contour SSBO (binding 6, Luciferase-z9qq4). Always bound — 4-byte placeholder when the build
    // has no contour data, so the shader's ContourBuffer binding slot is always valid.
    private BufferResource contourSSBO;

    // Camera UBO size: 4 matrices (4x4) + 2 vec4 (position+nearPlane, direction+farPlane)
    private static final int CAMERA_UBO_SIZE = 64 * 4 + 16 * 2;

    // RenderFlags UBO size: uint flags + int coarseSize + int frameWidth + int frameHeight (16 bytes aligned)
    private static final int RENDER_FLAGS_UBO_SIZE = 16;

    // Beam optimization state
    private int coarseSize = DEFAULT_COARSE_SIZE;
    private boolean distanceOutput;
    private int rayOutputComponent = -1;
    private int coarseWidth;
    private int coarseHeight;
    private boolean beamOptimizationEnabled = false;
    private boolean lodStopEnabled = false;

    private int frameWidth;
    private int frameHeight;

    private boolean initialized = false;
    private boolean disposed = false;

    /**
     * Create ESVT compute shader renderer with specified output resolution
     *
     * @param frameWidth Output width in pixels
     * @param frameHeight Output height in pixels
     */
    public ESVTComputeRenderer(int frameWidth, int frameHeight) {
        this.frameWidth = frameWidth;
        this.frameHeight = frameHeight;
    }

    /**
     * Initialize the compute shader renderer
     * Must be called from OpenGL context thread
     */
    public void initialize() {
        if (initialized) {
            return;
        }

        try {
            // Load and compile compute shaders
            compileShaders();

            // Create uniform buffers
            createUniformBuffers();

            // Create output texture
            createOutputTexture();

            initialized = true;
            log.info("Initialized ESVTComputeRenderer: {}x{}", frameWidth, frameHeight);

        } catch (Exception e) {
            dispose();
            throw new RuntimeException("Failed to initialize ESVTComputeRenderer", e);
        }
    }

    /**
     * Upload far-pointer data from an ESVTData instance to the GPU SSBO at binding 7.
     *
     * <p>When {@code data.hasFarPointers()} is false (empty array) a minimal 4-byte
     * placeholder buffer is uploaded so the shader binding slot is always valid — the
     * same convention the OpenCL path uses for its far-pointer cl_mem arg.
     *
     * <p>Must be called from the OpenGL context thread, after {@link #initialize()}.
     *
     * @param data the ESVT data whose far-pointer table to upload
     */
    public void uploadData(ESVTData data) {
        if (!initialized) {
            throw new IllegalStateException("Renderer not initialized");
        }
        if (disposed) {
            throw new IllegalStateException("Renderer has been disposed");
        }

        int[] fps = data.hasFarPointers() ? data.farPointers() : null;
        int byteCount = (fps != null && fps.length > 0) ? fps.length * Integer.BYTES : Integer.BYTES;

        // Recreate the tracked resource when the size changes (Luciferase-z2ysz): the glBufferData
        // below re-orphans the GL allocation at the new size, but the UnifiedResourceManager-tracked
        // BufferResource keeps its original sizeBytes unless recreated, drifting the accounting.
        if (farPointerSSBO == null || farPointerSSBO.getSizeBytes() != byteCount) {
            if (farPointerSSBO != null) {
                farPointerSSBO.close();
            }
            farPointerSSBO = resourceManager.createStorageBuffer(byteCount, "ESVTFarPointerSSBO");
        }

        ByteBuffer buf = ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder());
        if (fps != null && fps.length > 0) {
            for (int fp : fps) {
                buf.putInt(fp);
            }
        } else {
            buf.putInt(0);  // 4-byte placeholder
        }
        buf.flip();

        glBindBuffer(GL_SHADER_STORAGE_BUFFER, farPointerSSBO.getOpenGLId());
        glBufferData(GL_SHADER_STORAGE_BUFFER, buf, GL_STATIC_DRAW);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, FAR_POINTER_BUFFER_BINDING, farPointerSSBO.getOpenGLId());

        log.debug("Uploaded {} far-pointer entries ({} bytes) to SSBO binding {}",
                  fps != null ? fps.length : 0, byteCount, FAR_POINTER_BUFFER_BINDING);

        // Contour data → ContourBuffer SSBO at binding 6 (Luciferase-z9qq4). The contour table size
        // is data-driven (contourCount * 4 bytes), so apply the same z2ysz recreate-on-size-change
        // guard as the far-pointer SSBO; upload a 4-byte placeholder when the build has no contours
        // so the shader's readonly ContourBuffer binding slot is always valid.
        // ESVTBuilder.buildFromVoxels emits contours (Luciferase-r8jrw); build(Tetree) and a contour-free
        // build bind the placeholder. The encoding contract matches the OpenCL path and the CPU
        // ESVTTraversal indexing, and the frame is the tetrahedron's anchor (see ESVTNodeUnified).
        boolean hasContours = data.hasContours();
        int contourBytes = hasContours ? data.contourSizeInBytes() : Integer.BYTES;
        if (contourSSBO == null || contourSSBO.getSizeBytes() != contourBytes) {
            if (contourSSBO != null) {
                contourSSBO.close();
            }
            contourSSBO = resourceManager.createStorageBuffer(contourBytes, "ESVTContourSSBO");
        }
        ByteBuffer contourBuf;
        if (hasContours) {
            contourBuf = data.contoursToByteBuffer();
        } else {
            contourBuf = ByteBuffer.allocateDirect(Integer.BYTES).order(ByteOrder.nativeOrder());
            contourBuf.putInt(0);
            contourBuf.flip();
        }
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, contourSSBO.getOpenGLId());
        glBufferData(GL_SHADER_STORAGE_BUFFER, contourBuf, GL_STATIC_DRAW);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, CONTOUR_BUFFER_BINDING, contourSSBO.getOpenGLId());

        log.debug("Uploaded {} contour entries ({} bytes) to SSBO binding {}",
                  hasContours ? data.contourCount() : 0, contourBytes, CONTOUR_BUFFER_BINDING);
    }

    /**
     * Ensure the contour SSBO is bound at {@link #CONTOUR_BUFFER_BINDING} for a render, creating a
     * 4-byte placeholder if {@code uploadData} has not run yet (Luciferase-z9qq4) — mirrors the
     * far-pointer placeholder so the shader's ContourBuffer slot is always valid.
     */
    private void ensureContourBoundWithPlaceholder() {
        if (contourSSBO == null) {
            contourSSBO = resourceManager.createStorageBuffer(Integer.BYTES, "ESVTContourSSBOPlaceholder");
            ByteBuffer placeholder = ByteBuffer.allocateDirect(Integer.BYTES).order(ByteOrder.nativeOrder());
            placeholder.putInt(0);
            placeholder.flip();
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, contourSSBO.getOpenGLId());
            glBufferData(GL_SHADER_STORAGE_BUFFER, placeholder, GL_STATIC_DRAW);
        }
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, CONTOUR_BUFFER_BINDING, contourSSBO.getOpenGLId());
    }

    /**
     * Render a frame using the ESVT data
     *
     * @param esvtMemory GPU memory containing ESVT node data
     * @param viewMatrix Camera view matrix
     * @param projMatrix Camera projection matrix
     * @param objectToWorld Transform from object to world space
     * @param tetreeToObject Transform from tetree [0,1] to object space
     */
    public void renderFrame(ESVTGPUMemory esvtMemory,
                           Matrix4f viewMatrix, Matrix4f projMatrix,
                           Matrix4f objectToWorld, Matrix4f tetreeToObject) {
        if (!initialized) {
            throw new IllegalStateException("Renderer not initialized");
        }

        if (disposed) {
            throw new IllegalStateException("Renderer has been disposed");
        }

        // Opt in: with the beam flag set this call takes the two-pass path (Luciferase-r8jrw); the default is the plain pass
        if (beamOptimizationEnabled) {
            renderFrameWithBeamOptimization(esvtMemory, viewMatrix, projMatrix, objectToWorld, tetreeToObject);
            return;
        }

        // Bind ESVT data
        esvtMemory.bindToShader(ESVT_BUFFER_BINDING);

        // Bind far-pointer SSBO (binding 7) — if not yet uploaded, bind a minimal placeholder
        // so the shader binding slot is always valid regardless of whether uploadData() was called.
        if (farPointerSSBO == null) {
            farPointerSSBO = resourceManager.createStorageBuffer(Integer.BYTES, "ESVTFarPointerSSBOPlaceholder");
            ByteBuffer placeholder = ByteBuffer.allocateDirect(Integer.BYTES).order(ByteOrder.nativeOrder());
            placeholder.putInt(0);
            placeholder.flip();
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, farPointerSSBO.getOpenGLId());
            glBufferData(GL_SHADER_STORAGE_BUFFER, placeholder, GL_STATIC_DRAW);
        }
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, FAR_POINTER_BUFFER_BINDING, farPointerSSBO.getOpenGLId());

        // Bind contour SSBO (binding 6) — placeholder if uploadData() has not run (Luciferase-z9qq4).
        ensureContourBoundWithPlaceholder();

        // Bind this renderer's uniform blocks: the binding points are global GL state, and another renderer's
        // initialize() or frame leaves its own blocks there (Luciferase-r8jrw)
        bindUniformBuffers();

        // Update camera uniforms
        updateCameraUniforms(viewMatrix, projMatrix, objectToWorld, tetreeToObject);

        // Set render flags (no beam optimization)
        updateRenderFlags((distanceOutput ? FLAG_DISTANCE_OUTPUT : 0) | rayOutputBits());

        // Bind output texture
        glBindImageTexture(OUTPUT_IMAGE_BINDING, outputTexture.getOpenGLId(), 0, false, 0,
                          GL_WRITE_ONLY, GL_RGBA8);

        // Use compute shader program
        glUseProgram(raycastProgram.getOpenGLId());

        // Ensure any prior writes to the ESVT SSBO (e.g. async upload) are
        // visible to the compute shader before it reads them. Without this
        // barrier the dispatch can read stale GPU memory.
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);

        // Dispatch compute shader
        int groupsX = (frameWidth + WORKGROUP_SIZE_X - 1) / WORKGROUP_SIZE_X;
        int groupsY = (frameHeight + WORKGROUP_SIZE_Y - 1) / WORKGROUP_SIZE_Y;

        glDispatchCompute(groupsX, groupsY, WORKGROUP_SIZE_Z);

        // Ensure all image writes are visible to subsequent samplers / readback.
        glMemoryBarrier(GL_SHADER_IMAGE_ACCESS_BARRIER_BIT);

        // Check for errors
        int error = glGetError();
        if (error != GL_NO_ERROR) {
            throw new RuntimeException(String.format("OpenGL error during rendering: 0x%X", error));
        }
    }

    /**
     * Render a frame with default identity transforms (for testing)
     *
     * @param esvtMemory GPU memory containing ESVT node data
     * @param cameraPosition Camera position in world space
     * @param lookAt Point the camera is looking at
     * @param fovDegrees Field of view in degrees
     */
    public void renderFrame(ESVTGPUMemory esvtMemory,
                           Vector3f cameraPosition, Vector3f lookAt, float fovDegrees) {
        // Create view matrix (look-at)
        var viewMatrix = createLookAtMatrix(cameraPosition, lookAt, new Vector3f(0, 1, 0));

        // Create projection matrix
        float aspect = (float) frameWidth / frameHeight;
        var projMatrix = createPerspectiveMatrix(fovDegrees, aspect, 0.1f, 100.0f);

        // Identity transforms for object and tetree
        var objectToWorld = new Matrix4f();
        objectToWorld.setIdentity();

        var tetreeToObject = new Matrix4f();
        tetreeToObject.setIdentity();

        renderFrame(esvtMemory, viewMatrix, projMatrix, objectToWorld, tetreeToObject);
    }

    /**
     * Render a frame using beam optimization (two-pass rendering).
     * First pass renders at coarse resolution to gather t-min values,
     * second pass uses coarse data to skip empty space.
     * <p>The second pass starts each ray where the coarse rays around it say the first surface is, less a margin (see
     * {@code getBeamStart} in {@code raycast_esvt.comp}). It is not a bound: a surface thinner than the gap between two
     * coarse rays can be skipped, and the ray then hits what is behind it.
     *
     * @param esvtMemory GPU memory containing ESVT node data
     * @param viewMatrix Camera view matrix
     * @param projMatrix Camera projection matrix
     * @param objectToWorld Transform from object to world space
     * @param tetreeToObject Transform from tetree [0,1] to object space
     */
    public void renderFrameWithBeamOptimization(ESVTGPUMemory esvtMemory,
                                                 Matrix4f viewMatrix, Matrix4f projMatrix,
                                                 Matrix4f objectToWorld, Matrix4f tetreeToObject) {
        if (!initialized) {
            throw new IllegalStateException("Renderer not initialized");
        }

        if (disposed) {
            throw new IllegalStateException("Renderer has been disposed");
        }

        // Bind ESVT data
        esvtMemory.bindToShader(ESVT_BUFFER_BINDING);

        // Bind far-pointer SSBO (binding 7) — always required by the shader
        if (farPointerSSBO == null) {
            farPointerSSBO = resourceManager.createStorageBuffer(Integer.BYTES, "ESVTFarPointerSSBOPlaceholder");
            ByteBuffer placeholder = ByteBuffer.allocateDirect(Integer.BYTES).order(ByteOrder.nativeOrder());
            placeholder.putInt(0);
            placeholder.flip();
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, farPointerSSBO.getOpenGLId());
            glBufferData(GL_SHADER_STORAGE_BUFFER, placeholder, GL_STATIC_DRAW);
        }
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, FAR_POINTER_BUFFER_BINDING, farPointerSSBO.getOpenGLId());

        // Bind contour SSBO (binding 6) — placeholder if uploadData() has not run (Luciferase-z9qq4).
        ensureContourBoundWithPlaceholder();

        // Bind this renderer's uniform blocks: the binding points are global GL state, and another renderer's
        // initialize() or frame leaves its own blocks there (Luciferase-r8jrw)
        bindUniformBuffers();

        // Update camera uniforms
        updateCameraUniforms(viewMatrix, projMatrix, objectToWorld, tetreeToObject);

        // Use compute shader program
        glUseProgram(raycastProgram.getOpenGLId());

        // =====================================================================
        // PASS 1: Coarse pass - render at reduced resolution, store t-min
        // =====================================================================
        updateRenderFlags(FLAG_COARSE_PASS);

        // Bind coarse texture for output
        glBindImageTexture(COARSE_OUTPUT_BINDING, coarseTexture.getOpenGLId(), 0, false, 0,
                          GL_WRITE_ONLY, GL_R32F);

        // Bind the output image for this pass too: the shader declares it, and a renderer whose first call is a beam frame
        // has nothing bound at its unit, which Mesa's llvmpipe answers with a coarse pass that writes nothing
        glBindImageTexture(OUTPUT_IMAGE_BINDING, outputTexture.getOpenGLId(), 0, false, 0,
                          GL_WRITE_ONLY, GL_RGBA8);

        // Ensure any prior writes to the ESVT SSBO are visible before the
        // coarse pass reads from it.
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);

        // Dispatch at coarse resolution
        int coarseGroupsX = (coarseWidth + WORKGROUP_SIZE_X - 1) / WORKGROUP_SIZE_X;
        int coarseGroupsY = (coarseHeight + WORKGROUP_SIZE_Y - 1) / WORKGROUP_SIZE_Y;

        glDispatchCompute(coarseGroupsX, coarseGroupsY, WORKGROUP_SIZE_Z);

        // Ensure coarse pass writes are complete
        glMemoryBarrier(GL_SHADER_IMAGE_ACCESS_BARRIER_BIT | GL_TEXTURE_FETCH_BARRIER_BIT);

        // =====================================================================
        // PASS 2: Fine pass - full resolution with beam optimization
        // =====================================================================
        updateRenderFlags(FLAG_USE_COARSE_DATA | (distanceOutput ? FLAG_DISTANCE_OUTPUT : 0));

        // Bind coarse texture for reading (as sampler)
        glActiveTexture(GL_TEXTURE0 + COARSE_INPUT_BINDING);
        glBindTexture(GL_TEXTURE_2D, coarseTexture.getOpenGLId());
        glBindSampler(COARSE_INPUT_BINDING, coarseSampler);

        // Bind output texture for writing
        glBindImageTexture(OUTPUT_IMAGE_BINDING, outputTexture.getOpenGLId(), 0, false, 0,
                          GL_WRITE_ONLY, GL_RGBA8);

        // Dispatch at full resolution
        int fineGroupsX = (frameWidth + WORKGROUP_SIZE_X - 1) / WORKGROUP_SIZE_X;
        int fineGroupsY = (frameHeight + WORKGROUP_SIZE_Y - 1) / WORKGROUP_SIZE_Y;

        glDispatchCompute(fineGroupsX, fineGroupsY, WORKGROUP_SIZE_Z);

        // Ensure fine pass writes are complete
        glMemoryBarrier(GL_SHADER_IMAGE_ACCESS_BARRIER_BIT);

        // Reset render flags
        updateRenderFlags(0);

        // Check for errors
        int error = glGetError();
        if (error != GL_NO_ERROR) {
            throw new RuntimeException(String.format("OpenGL error during beam-optimized rendering: 0x%X", error));
        }
    }

    /**
     * The output texture of the frames after this call holds, for each pixel, the distance of the hit along its ray as the
     * four bytes of a float (little endian, 0xFFFFFFFF for a miss), where it would hold the colour: the tests compare the
     * distances of the beam path with those of the plain path.
     * <p><b>For testing only.</b>
     */
    public void setDistanceOutputForTesting(boolean enabled) {
        this.distanceOutput = enabled;
    }

    /**
     * The output texture of the plain frames after this call holds, for each pixel, one component of the ray the shader
     * builds for it, in tetree space, as the four bytes of a float (little endian): 0 to 2 the origin (on the near plane),
     * 3 to 5 the unit direction. A negative component turns it off. The tests compare the shader's rays with rays built in
     * double precision.
     * <p><b>For testing only.</b>
     */
    public void setRayOutputForTesting(int component) {
        if (component > 5) {
            throw new IllegalArgumentException("a ray has six components: " + component);
        }
        this.rayOutputComponent = component;
    }

    private int rayOutputBits() {
        return rayOutputComponent < 0 ? 0 : FLAG_RAY_OUTPUT | (rayOutputComponent << 8);
    }

    /**
     * The OpenGL id of the coarse pass's texture (R32F, {@link #getCoarseWidthForTesting()} by
     * {@link #getCoarseHeightForTesting()}): the first-hit distance of the ray through the middle of each block of
     * {@link #getCoarseSize()} pixels, 1e30 for a miss.
     * <p><b>For testing only.</b>
     */
    public int getCoarseTextureIdForTesting() {
        return coarseTexture.getOpenGLId();
    }

    /** <b>For testing only.</b> */
    public int getCoarseWidthForTesting() {
        return coarseWidth;
    }

    /** <b>For testing only.</b> */
    public int getCoarseHeightForTesting() {
        return coarseHeight;
    }

    /**
     * Level of detail: with the stop on, a node smaller than the footprint of the pixel where the ray meets it is drawn
     * as a leaf, with no contour and no clip, instead of being descended into (Luciferase-r8jrw). The footprint at a
     * distance from the camera is that distance times the angle between the ray of the pixel and the rays of its right and
     * lower neighbours (the larger), measured in the projection in use, so the field of view, the resolution and the camera
     * distance all enter; a perspective projection is assumed (an orthographic one gets no stop).
     * <p>Off by default, and the default costs time: with it off the shader descends to every leaf, as the CPU reader and
     * the OpenCL kernel do (neither has a stop), which on Mesa llvmpipe (software, the development laptop, the sphere mesh
     * tree, median of 15 frames) took 1.3 ms for a 32 pixel frame against 0.4 ms for the always-on stop it replaces,
     * 3.7 against 1.3 ms at 64 pixels, and 51.6 against 64.5 ms at 256 pixels. No hardware GPU was measured. Turning it on
     * gives a stop with the correct footprint, and saves visits only where nodes are smaller than a pixel.
     * <p>What the stop costs in the picture: a drawn node is drawn at the entry of the ray into it, so a hit is never
     * farther than the full traversal's, and is nearer where the ray passes beside the node's surface and the full
     * traversal finds a surface behind it (the depth of that difference is not bounded by the footprint). The ray passes
     * within the node's diagonal of the surface inside it, at most 1.73 footprints (the footprint is at least the node's
     * edge), so a pixel the stop lights that the full traversal misses has a true hit within 3 pixels. A stopped region
     * carries the face normal of the tetrahedron, not the contour normal.
     *
     * @param enabled true to draw nodes smaller than a pixel as leaves
     */
    public void setLodStopEnabled(boolean enabled) {
        this.lodStopEnabled = enabled;
    }

    /** True when the level-of-detail stop is on; off by default. */
    public boolean isLodStopEnabled() {
        return lodStopEnabled;
    }

    /**
     * Enable or disable beam optimization for subsequent render calls: while it is enabled, {@code renderFrame} takes the
     * two-pass path of {@link #renderFrameWithBeamOptimization}, which is an approximation (see there). Off by default.
     *
     * @param enabled true to enable beam optimization
     */
    public void setBeamOptimizationEnabled(boolean enabled) {
        this.beamOptimizationEnabled = enabled;
    }

    /**
     * Check if beam optimization is enabled
     */
    public boolean isBeamOptimizationEnabled() {
        return beamOptimizationEnabled;
    }

    /**
     * Set the coarse size for beam optimization
     *
     * @param size Resolution divisor (e.g., 4 means 1/4 resolution for coarse pass)
     */
    public void setCoarseSize(int size) {
        if (size < 1 || size > 16) {
            throw new IllegalArgumentException("Coarse size must be between 1 and 16");
        }
        if (this.coarseSize != size) {
            this.coarseSize = size;
            if (initialized) {
                // Recreate coarse texture with new size
                if (coarseTexture != null) {
                    coarseTexture.close();
                }
                if (coarseSampler != 0) {
                    glDeleteSamplers(coarseSampler);
                }
                createCoarseTexture();
            }
        }
    }

    /**
     * Get the current coarse size
     */
    public int getCoarseSize() {
        return coarseSize;
    }

    /**
     * Get the output texture ID for display or further processing
     */
    public int getOutputTexture() {
        return outputTexture != null ? outputTexture.getOpenGLId() : 0;
    }

    /**
     * Get frame width
     */
    public int getFrameWidth() {
        return frameWidth;
    }

    /**
     * Get frame height
     */
    public int getFrameHeight() {
        return frameHeight;
    }

    /**
     * Resize the output resolution
     */
    public void resize(int newWidth, int newHeight) {
        if (newWidth == frameWidth && newHeight == frameHeight) {
            return;
        }

        this.frameWidth = newWidth;
        this.frameHeight = newHeight;

        if (initialized) {
            // Null each handle as soon as it's closed. If a later close()
            // throws (driver error, lost context) the surviving handle won't
            // be re-closed by a subsequent dispose() — the prior code left
            // both references intact through the close sequence, so a
            // resize-time exception would leak a double-close on the next
            // dispose() and crash the GL driver.
            if (outputTexture != null) {
                var t = outputTexture;
                outputTexture = null;
                t.close();
            }
            if (coarseTexture != null) {
                var t = coarseTexture;
                coarseTexture = null;
                t.close();
            }
            if (coarseSampler != 0) {
                int s = coarseSampler;
                coarseSampler = 0;
                glDeleteSamplers(s);
            }
            try {
                createOutputTexture();
            } catch (RuntimeException re) {
                // The old textures are already freed; createOutputTexture
                // failed (driver OOM, lost context, etc.) so the renderer
                // is no longer usable. Flip initialized to false so
                // renderFrame fails fast at its initialized check instead
                // of NPE-ing on the null output/coarse textures. The
                // caller is expected to react to the rethrown exception
                // (e.g. re-init at a smaller resolution or surface the
                // error).
                initialized = false;
                log.error("ESVTComputeRenderer.resize: createOutputTexture failed at {}x{}; renderer marked uninitialized",
                          frameWidth, frameHeight, re);
                throw re;
            }

            log.info("Resized ESVTComputeRenderer: {}x{}", frameWidth, frameHeight);
        }
    }

    /**
     * Check if renderer is initialized
     */
    public boolean isInitialized() {
        return initialized;
    }

    /**
     * Check if renderer is disposed
     */
    public boolean isDisposed() {
        return disposed;
    }

    /**
     * Dispose all GPU resources
     */
    public void dispose() {
        if (disposed) {
            return;
        }

        try {
            if (raycastProgram != null) {
                raycastProgram.close();
                raycastProgram = null;
            }

            if (raycastComputeShader != null) {
                raycastComputeShader.close();
                raycastComputeShader = null;
            }

            if (cameraUBO != null) {
                cameraUBO.close();
                cameraUBO = null;
            }

            if (renderFlagsUBO != null) {
                renderFlagsUBO.close();
                renderFlagsUBO = null;
            }

            if (outputTexture != null) {
                outputTexture.close();
                outputTexture = null;
            }

            if (coarseTexture != null) {
                coarseTexture.close();
                coarseTexture = null;
            }

            if (coarseSampler != 0) {
                glDeleteSamplers(coarseSampler);
                coarseSampler = 0;
            }

            if (farPointerSSBO != null) {
                farPointerSSBO.close();
                farPointerSSBO = null;
            }

            if (contourSSBO != null) {
                contourSSBO.close();
                contourSSBO = null;
            }
        } catch (Exception e) {
            log.error("Error disposing GPU resources", e);
        }

        disposed = true;
        initialized = false;

        log.info("Disposed ESVTComputeRenderer");
    }

    // === Private Implementation Methods ===

    private void compileShaders() throws IOException {
        // Load ESVT raycast compute shader source
        String shaderSource = loadShaderSource("raycast_esvt.comp");

        // Create and compile compute shader
        raycastComputeShader = resourceManager.createComputeShader(shaderSource, "ESVTRaycastCompute");

        // Create shader program
        raycastProgram = resourceManager.createShaderProgram(
            "ESVTRaycastProgram",
            raycastComputeShader
        );

        log.info("Compiled ESVT compute shaders successfully");
    }

    private String loadShaderSource(String filename) throws IOException {
        try (InputStream is = getClass().getResourceAsStream("/shaders/" + filename)) {
            if (is == null) {
                throw new IOException("Shader file not found: " + filename);
            }
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** Bind the camera block (binding 2) and the render-flags block (binding 3) of this renderer. */
    private void bindUniformBuffers() {
        glBindBufferBase(GL_UNIFORM_BUFFER, CAMERA_UBO_BINDING, cameraUBO.getOpenGLId());
        glBindBufferBase(GL_UNIFORM_BUFFER, RENDER_FLAGS_UBO_BINDING, renderFlagsUBO.getOpenGLId());
    }

    private void createUniformBuffers() {
        cameraUBO = resourceManager.createUniformBuffer(CAMERA_UBO_SIZE, "ESVTCameraUBO");
        glBindBufferBase(GL_UNIFORM_BUFFER, CAMERA_UBO_BINDING, cameraUBO.getOpenGLId());

        renderFlagsUBO = resourceManager.createUniformBuffer(RENDER_FLAGS_UBO_SIZE, "ESVTRenderFlagsUBO");
        glBindBufferBase(GL_UNIFORM_BUFFER, RENDER_FLAGS_UBO_BINDING, renderFlagsUBO.getOpenGLId());
    }

    private void createOutputTexture() {
        outputTexture = resourceManager.createTexture2D(frameWidth, frameHeight, GL_RGBA8, "ESVTOutputTexture");

        // Create coarse texture for beam optimization
        createCoarseTexture();
    }

    private void createCoarseTexture() {
        // Calculate coarse dimensions (add 1 to ensure coverage at boundaries)
        coarseWidth = (frameWidth + coarseSize - 1) / coarseSize + 1;
        coarseHeight = (frameHeight + coarseSize - 1) / coarseSize + 1;

        // Create R32F texture for storing t-min values
        coarseTexture = resourceManager.createTexture2D(coarseWidth, coarseHeight, GL_R32F, "ESVTCoarseTexture");

        // Create sampler for coarse texture (nearest filtering for exact pixel access)
        coarseSampler = glGenSamplers();
        glSamplerParameteri(coarseSampler, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glSamplerParameteri(coarseSampler, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glSamplerParameteri(coarseSampler, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glSamplerParameteri(coarseSampler, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);

        log.debug("Created coarse texture: {}x{} (from {}x{} with coarseSize={})",
                 coarseWidth, coarseHeight, frameWidth, frameHeight, coarseSize);
    }

    private void updateRenderFlags(int flags) {
        try (MemoryStack stack = stackPush()) {
            var buffer = stack.mallocInt(4);
            buffer.put(flags | (lodStopEnabled ? FLAG_LOD_STOP : 0));
            buffer.put(coarseSize);
            buffer.put(frameWidth);
            buffer.put(frameHeight);
            buffer.flip();

            glBindBuffer(GL_UNIFORM_BUFFER, renderFlagsUBO.getOpenGLId());
            glBufferSubData(GL_UNIFORM_BUFFER, 0, buffer);
        }
    }

    private void updateCameraUniforms(Matrix4f viewMatrix, Matrix4f projMatrix,
                                      Matrix4f objectToWorld, Matrix4f tetreeToObject) {
        try (MemoryStack stack = stackPush()) {
            FloatBuffer buffer = stack.mallocFloat(CAMERA_UBO_SIZE / 4);

            // Pack matrices into buffer (row-major order)
            putMatrixInBuffer(viewMatrix, buffer);
            putMatrixInBuffer(projMatrix, buffer);
            putMatrixInBuffer(objectToWorld, buffer);
            putMatrixInBuffer(tetreeToObject, buffer);

            // Add camera position and direction
            var cameraPos = extractCameraPosition(viewMatrix);
            var cameraDir = extractCameraDirection(viewMatrix);

            buffer.put(cameraPos.x).put(cameraPos.y).put(cameraPos.z).put(0.1f);  // nearPlane
            buffer.put(cameraDir.x).put(cameraDir.y).put(cameraDir.z).put(100.0f); // farPlane

            buffer.flip();

            // Update uniform buffer
            glBindBuffer(GL_UNIFORM_BUFFER, cameraUBO.getOpenGLId());
            glBufferSubData(GL_UNIFORM_BUFFER, 0, buffer);
        }
    }

    private Vector3f extractCameraPosition(Matrix4f viewMatrix) {
        var invView = new Matrix4f();
        invView.invert(viewMatrix);
        return new Vector3f(invView.m03, invView.m13, invView.m23);
    }

    private Vector3f extractCameraDirection(Matrix4f viewMatrix) {
        return new Vector3f(-viewMatrix.m02, -viewMatrix.m12, -viewMatrix.m22);
    }

    /**
     * Writes a matrix the way a std140 {@code mat4} reads it: column by column. The vecmath matrix is indexed by row
     * ({@code m03} is row 0, column 3, where a translation sits), so writing it row by row, as this method once did,
     * gave the shader the transpose, and the shader's {@code inverse(proj * view)} unprojected every pixel to the
     * wrong ray (Luciferase-r8jrw).
     */
    private void putMatrixInBuffer(Matrix4f matrix, FloatBuffer buffer) {
        buffer.put(matrix.m00).put(matrix.m10).put(matrix.m20).put(matrix.m30);
        buffer.put(matrix.m01).put(matrix.m11).put(matrix.m21).put(matrix.m31);
        buffer.put(matrix.m02).put(matrix.m12).put(matrix.m22).put(matrix.m32);
        buffer.put(matrix.m03).put(matrix.m13).put(matrix.m23).put(matrix.m33);
    }

    private Matrix4f createLookAtMatrix(Vector3f eye, Vector3f target, Vector3f up) {
        var forward = new Vector3f();
        forward.sub(target, eye);
        forward.normalize();

        var right = new Vector3f();
        right.cross(forward, up);
        right.normalize();

        var newUp = new Vector3f();
        newUp.cross(right, forward);

        var matrix = new Matrix4f();
        matrix.m00 = right.x;
        matrix.m01 = right.y;
        matrix.m02 = right.z;
        matrix.m03 = -right.dot(eye);
        matrix.m10 = newUp.x;
        matrix.m11 = newUp.y;
        matrix.m12 = newUp.z;
        matrix.m13 = -newUp.dot(eye);
        matrix.m20 = -forward.x;
        matrix.m21 = -forward.y;
        matrix.m22 = -forward.z;
        matrix.m23 = forward.dot(eye);
        matrix.m30 = 0;
        matrix.m31 = 0;
        matrix.m32 = 0;
        matrix.m33 = 1;

        return matrix;
    }

    private Matrix4f createPerspectiveMatrix(float fovDegrees, float aspect, float near, float far) {
        float fovRad = (float) Math.toRadians(fovDegrees);
        float f = 1.0f / (float) Math.tan(fovRad / 2.0f);

        var matrix = new Matrix4f();
        matrix.m00 = f / aspect;
        matrix.m11 = f;
        matrix.m22 = (far + near) / (near - far);
        matrix.m23 = (2 * far * near) / (near - far);
        matrix.m32 = -1;
        matrix.m33 = 0;

        return matrix;
    }
}
