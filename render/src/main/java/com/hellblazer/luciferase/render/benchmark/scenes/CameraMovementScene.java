/*
 * Copyright (C) 2024 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU Affero General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.render.benchmark.scenes;

import com.hellblazer.luciferase.esvo.gpu.beam.Ray;
import com.hellblazer.luciferase.render.benchmark.SceneGenerator;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;

/**
 * Multi-frame scene of a camera that moves: each frame pans the camera by {@link #PAN_DEGREES_PER_FRAME} about the
 * vertical axis and slides it {@link #SLIDE_PER_FRAME} along x, so every frame's rays differ from the one before.
 *
 * <p>The rays of a frame are parallel (one direction for the whole frame), so the coherence of every frame is that of a
 * parallel bundle, near 1.0 (the expected range stays 0.8 to 1.0); what changes from frame to frame is where the rays are
 * and which way they point, which is what a coherence cache sees when the camera moves. {@link #generateRays()} is
 * frame 0.
 */
public class CameraMovementScene extends SceneGenerator {

    private static final int FRAME_COUNT = 10;
    private static final Vector3f BASE_DIRECTION = new Vector3f(0, 0, 1);

    /** The pan of the camera between two frames, about the y axis. */
    public static final float PAN_DEGREES_PER_FRAME = 2.0f;

    /** The slide of the camera between two frames, along x, in the screen space [-1, 1] of the rays. */
    public static final float SLIDE_PER_FRAME = 0.05f;

    /**
     * Create a camera movement scene.
     *
     * @param frameWidth Frame width in pixels
     * @param frameHeight Frame height in pixels
     */
    public CameraMovementScene(int frameWidth, int frameHeight) {
        super(frameWidth, frameHeight);
    }

    @Override
    public Ray[] generateRays() {
        return generateFrame(0);
    }

    /**
     * The rays of frame {@code frame}: the camera has panned {@code frame * PAN_DEGREES_PER_FRAME} degrees about the y axis
     * and slid {@code frame * SLIDE_PER_FRAME} along x from frame 0, which is the plain parallel bundle along +z.
     */
    public Ray[] generateFrame(int frame) {
        double angle = Math.toRadians(frame * PAN_DEGREES_PER_FRAME);
        var direction = new Vector3f((float) Math.sin(angle), 0.0f, (float) Math.cos(angle));
        float slide = frame * SLIDE_PER_FRAME;
        var rays = new Ray[totalRays];
        int index = 0;
        for (int y = 0; y < frameHeight; y++) {
            for (int x = 0; x < frameWidth; x++) {
                var at = createRayAtPixel(x, y, direction);
                var origin = new Point3f(at.origin());
                origin.x += slide;
                rays[index++] = createRay(origin, direction);
            }
        }
        return rays;
    }

    @Override
    public double[] getExpectedCoherenceRange() {
        return new double[]{0.8, 1.0};
    }

    @Override
    public String getDescription() {
        return String.format("CameraMovementScene: %dx%d frame, %d frames, the camera panning %.1f degrees and sliding %.2f per frame",
                             frameWidth, frameHeight, FRAME_COUNT, PAN_DEGREES_PER_FRAME, SLIDE_PER_FRAME);
    }

    /**
     * Get number of frames to render.
     */
    public int getFrameCount() {
        return FRAME_COUNT;
    }

    /**
     * Generate the frames of the camera movement.
     *
     * @return List of ray arrays, one per frame; frame {@code k} is {@link #generateFrame(int) generateFrame(k)}
     */
    public List<Ray[]> generateFrames() {
        var frames = new ArrayList<Ray[]>(FRAME_COUNT);
        for (int frameNum = 0; frameNum < FRAME_COUNT; frameNum++) {
            frames.add(generateFrame(frameNum));
        }
        return frames;
    }
}
