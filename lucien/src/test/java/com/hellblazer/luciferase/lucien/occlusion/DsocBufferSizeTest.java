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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * {@code enableDSOC(config, width, height)} used to ignore the size: the Z-buffer was 256 x 256 whatever was asked
 * for. It now has the requested size, limited to the range of the adaptive configurations, with the levels taken from
 * the smaller side (Luciferase-8znoq.71).
 *
 * @author hal.hildebrand
 */
class DsocBufferSizeTest {

    private static AdaptiveZBufferConfig.DimensionConfig activatedWith(int width, int height) throws Exception {
        var scene = new DsocOcclusionScene(DsocOcclusionScene.OCTREE, 60, 4, 20_261_220L);
        scene.index.enableDSOC(scene.config(), width, height);
        scene.index.forceZBufferActivation();
        return DsocOcclusionCorrectnessTest.controllerOf(scene.index).zBufferConfig();
    }

    @Test
    void theRequestedSizeIsTheSizeOfTheBuffer() throws Exception {
        var c = activatedWith(640, 480);
        assertEquals(640, c.width);
        assertEquals(480, c.height);
        assertEquals(4, c.levels, "levels from the smaller side: 480 / 16 = 30, four halvings");
        var wide = activatedWith(1280, 720);
        assertEquals(1280, wide.width);
        assertEquals(720, wide.height);
        assertEquals(5, wide.levels, "720 / 16 = 45, five levels");
    }

    @Test
    void aPredefinedSizeGivesThePredefinedConfiguration() throws Exception {
        assertSame(AdaptiveZBufferConfig.MEDIUM, activatedWith(512, 512));
        assertSame(AdaptiveZBufferConfig.LARGE, activatedWith(1024, 1024));
    }

    @Test
    void theSizeIsLimitedToTheRangeOfTheAdaptiveConfigurations() throws Exception {
        assertSame(AdaptiveZBufferConfig.MINIMAL, activatedWith(100, 60), "below the minimum: 128 x 128");
        assertSame(AdaptiveZBufferConfig.MAXIMUM, activatedWith(4096, 5000), "above the maximum: 2048 x 2048");
    }

    @Test
    void theDefaultSizeIs1024() throws Exception {
        var scene = new DsocOcclusionScene(DsocOcclusionScene.OCTREE, 60, 4, 20_261_220L);
        scene.index.enableDSOC(scene.config());
        scene.index.forceZBufferActivation();
        assertSame(AdaptiveZBufferConfig.LARGE, DsocOcclusionCorrectnessTest.controllerOf(scene.index).zBufferConfig());
    }

    /** Adapting steps from the size the buffer has, not from the nearest predefined configuration. */
    @Test
    void adaptingAStepsBySizeNotByIdentity() {
        var size = AdaptiveZBufferConfig.forSize(640, 480);
        var down = AdaptiveZBufferConfig.adaptForEffectiveness(size, 0.05, 0.9);
        assertEquals(320, down.width);
        assertEquals(240, down.height);
        var up = AdaptiveZBufferConfig.adaptForEffectiveness(size, 0.9, 0.1);
        assertEquals(1280, up.width);
        assertEquals(960, up.height);
        // The ends of the range stay put, and the predefined chain is the one it was.
        assertSame(AdaptiveZBufferConfig.MINIMAL, AdaptiveZBufferConfig.adaptForEffectiveness(
        AdaptiveZBufferConfig.MINIMAL, 0.05, 0.9));
        assertSame(AdaptiveZBufferConfig.MAXIMUM, AdaptiveZBufferConfig.adaptForEffectiveness(
        AdaptiveZBufferConfig.MAXIMUM, 0.9, 0.1));
        assertSame(AdaptiveZBufferConfig.SMALL, AdaptiveZBufferConfig.adaptForEffectiveness(
        AdaptiveZBufferConfig.MEDIUM, 0.05, 0.9));
        assertSame(AdaptiveZBufferConfig.LARGE, AdaptiveZBufferConfig.adaptForEffectiveness(
        AdaptiveZBufferConfig.MEDIUM, 0.9, 0.1));
        // A wide size at the top of the range still has room below it and none above.
        var top = AdaptiveZBufferConfig.forSize(2048, 1000);
        assertEquals(1024, AdaptiveZBufferConfig.adaptForEffectiveness(top, 0.05, 0.9).width);
        assertEquals(false, AdaptiveZBufferConfig.canUpgrade(AdaptiveZBufferConfig.MAXIMUM));
        assertEquals(true, AdaptiveZBufferConfig.canUpgrade(top));
    }
}
