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
package com.hellblazer.luciferase.portal.esvt.renderer;

import com.hellblazer.luciferase.esvt.gpu.ESVTComputeRenderer;
import com.hellblazer.luciferase.portal.JavaFXTestBase;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The bridge creates the renderer, so it carries the renderer's level-of-detail setting (Luciferase-r8jrw). It needs the
 * JavaFX toolkit (the bridge holds a WritableImage), so CI, which excludes the javafx group, does not run it; it needs no
 * OpenGL context.
 */
class ESVTGPURenderBridgeSettingsTest extends JavaFXTestBase {

    @Test
    void theLevelOfDetailStopIsOffUntilTheBridgeIsToldAndTheRendererFollowsIt() throws Exception {
        try (var bridge = new ESVTGPURenderBridge(8, 8)) {
            var renderer = new ESVTComputeRenderer(8, 8);
            bridge.applyRenderSettings(renderer);
            assertFalse(bridge.isLodStopEnabled(), "off by default");
            assertFalse(renderer.isLodStopEnabled(), "the renderer is off by default");

            bridge.setLodStopEnabled(true);
            assertTrue(bridge.isLodStopEnabled());
            assertFalse(renderer.isLodStopEnabled(), "nothing changes before a frame applies the setting");
            bridge.applyRenderSettings(renderer);
            assertTrue(renderer.isLodStopEnabled(), "the renderer takes the bridge's setting");

            bridge.setLodStopEnabled(false);
            bridge.applyRenderSettings(renderer);
            assertFalse(renderer.isLodStopEnabled(), "and takes it off again");
        }
    }
}
