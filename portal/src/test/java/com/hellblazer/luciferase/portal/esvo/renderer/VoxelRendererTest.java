/*
 * Copyright (c) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.portal.esvo.renderer;

import com.hellblazer.luciferase.geometry.Point3i;
import com.hellblazer.luciferase.portal.JavaFXTestBase;
import javafx.scene.Group;
import javafx.scene.paint.Color;
import javafx.scene.paint.PhongMaterial;
import javafx.scene.shape.Box;
import javafx.scene.shape.DrawMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for VoxelRenderer.
 *
 * @author hal.hildebrand
 */
@DisabledIfEnvironmentVariable(named = "CI", matches = "true",
        disabledReason = "maven.yml excludes the javafx tag from portal; weekly-javafx.yml runs it")
class VoxelRendererTest extends JavaFXTestBase {

    /** Off the grid's center and different on each axis, so each material scheme colors it differently. */
    private static final Point3i OFF_CENTER = new Point3i(16, 32, 48);

    private static List<Box> boxes(Group group) {
        return group.getChildren().stream().map(node -> assertInstanceOf(Box.class, node)).toList();
    }

    private static Box onlyBox(Group group) {
        var boxes = boxes(group);
        assertEquals(1, boxes.size());
        return boxes.getFirst();
    }

    private static Color diffuse(Box box) {
        return assertInstanceOf(PhongMaterial.class, box.getMaterial()).getDiffuseColor();
    }

    @Test
    void testBuilderDefaults() throws Exception {
        runOnFxThreadAndWait(() -> {
            var box = onlyBox(VoxelRenderer.builder().build().render(List.of(OFF_CENTER), 64));

            assertEquals(1.0, box.getWidth(), 0.001, "voxel size");
            assertEquals(DrawMode.FILL, box.getDrawMode(), "render mode");
            assertEquals(new Color(0.25, 0.5, 0.75, 1.0), diffuse(box), "the position gradient");
        });
    }

    @Test
    void testBuilderWithCustomSettings() throws Exception {
        runOnFxThreadAndWait(() -> {
            var renderer = VoxelRenderer.builder()
                                        .voxelSize(2.0)
                                        .renderMode(VoxelRenderer.RenderMode.WIREFRAME)
                                        .materialScheme(VoxelRenderer.MaterialScheme.RAINBOW)
                                        .build();

            var box = onlyBox(renderer.render(List.of(OFF_CENTER), 64));

            assertEquals(2.0, box.getWidth(), 0.001, "voxel size");
            assertEquals(DrawMode.LINE, box.getDrawMode(), "render mode");
            assertEquals(Color.hsb(180.0, 0.8, 0.9), diffuse(box), "the rainbow hue of y = 32 of 64");
        });
    }

    @Test
    void testRenderEmptyVoxelList() throws Exception {
        runOnFxThreadAndWait(() -> {
            var result = VoxelRenderer.builder().build().render(new ArrayList<>(), 64);

            assertEquals(0, result.getChildren().size());
        });
    }

    @Test
    void testRenderSingleVoxel() throws Exception {
        runOnFxThreadAndWait(() -> {
            var renderer = VoxelRenderer.builder()
                                        .voxelSize(1.0)
                                        .renderMode(VoxelRenderer.RenderMode.FILLED)
                                        .build();

            var box = onlyBox(renderer.render(List.of(new Point3i(32, 32, 32)), 64));

            assertEquals(1.0, box.getWidth(), 0.001);
            assertEquals(1.0, box.getHeight(), 0.001);
            assertEquals(1.0, box.getDepth(), 0.001);
            assertEquals(DrawMode.FILL, box.getDrawMode());
        });
    }

    @Test
    void testRenderMultipleVoxels() throws Exception {
        runOnFxThreadAndWait(() -> {
            var voxels = List.of(new Point3i(30, 30, 30), new Point3i(32, 32, 32), new Point3i(34, 34, 34));

            var result = VoxelRenderer.builder().build().render(voxels, 64);

            assertEquals(3, boxes(result).size());
        });
    }

    @Test
    void testWireframeRenderMode() throws Exception {
        runOnFxThreadAndWait(() -> {
            var renderer = VoxelRenderer.builder().renderMode(VoxelRenderer.RenderMode.WIREFRAME).build();

            var box = onlyBox(renderer.render(List.of(new Point3i(32, 32, 32)), 64));

            assertEquals(DrawMode.LINE, box.getDrawMode());
        });
    }

    @Test
    void testAllMaterialSchemes() throws Exception {
        runOnFxThreadAndWait(() -> {
            var colors = new HashSet<Color>();
            for (var scheme : VoxelRenderer.MaterialScheme.values()) {
                var renderer = VoxelRenderer.builder().materialScheme(scheme).baseColor(Color.ORANGE).build();

                var color = diffuse(onlyBox(renderer.render(List.of(OFF_CENTER), 64)));

                colors.add(color);
                if (scheme == VoxelRenderer.MaterialScheme.SOLID) {
                    assertEquals(Color.ORANGE, color, "SOLID is the base color");
                }
            }
            assertEquals(VoxelRenderer.MaterialScheme.values().length, colors.size(),
                         "Each scheme colors the voxel its own way: " + colors);
        });
    }

    @Test
    void testVoxelPositioning() throws Exception {
        runOnFxThreadAndWait(() -> {
            var renderer = VoxelRenderer.builder().voxelSize(2.0).build();

            var box = onlyBox(renderer.render(List.of(new Point3i(10, 20, 30)), 64));

            // centerOffset = (64 * 2.0) / 2.0 = 64.0, and the box centers on voxel * 2.0 - 64.0 + 1.0
            assertEquals(-43.0, box.getTranslateX(), 0.001);
            assertEquals(-23.0, box.getTranslateY(), 0.001);
            assertEquals(-3.0, box.getTranslateZ(), 0.001);
        });
    }

    @Test
    void testLargeVoxelCount() throws Exception {
        runOnFxThreadAndWait(() -> {
            var voxels = new ArrayList<Point3i>();
            for (int i = 0; i < 10; i++) {
                for (int j = 0; j < 10; j++) {
                    voxels.add(new Point3i(30 + i, 30 + j, 32));
                }
            }

            var result = VoxelRenderer.builder().build().render(voxels, 64);

            assertEquals(100, boxes(result).size());
        });
    }
}
