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
import javafx.scene.Group;
import javafx.scene.paint.Color;
import javafx.scene.paint.PhongMaterial;
import javafx.scene.shape.Box;
import javafx.scene.shape.DrawMode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for VoxelRenderer. The renderer builds scene-graph nodes and attaches them to no scene, so the tests
 * run on their own thread with no started toolkit and no display.
 *
 * @author hal.hildebrand
 */
class VoxelRendererTest {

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

    private static PhongMaterial material(Box box) {
        return assertInstanceOf(PhongMaterial.class, box.getMaterial());
    }

    private static Color diffuse(Box box) {
        return material(box).getDiffuseColor();
    }

    private static void assertColor(double red, double green, double blue, double opacity, Color actual,
                                    String what) {
        var message = what + ": " + actual;
        assertEquals(red, actual.getRed(), 1e-6, message);
        assertEquals(green, actual.getGreen(), 1e-6, message);
        assertEquals(blue, actual.getBlue(), 1e-6, message);
        assertEquals(opacity, actual.getOpacity(), 1e-6, message);
    }

    private static void assertSize(double size, Box box) {
        assertEquals(size, box.getWidth(), 0.001, "width");
        assertEquals(size, box.getHeight(), 0.001, "height");
        assertEquals(size, box.getDepth(), 0.001, "depth");
    }

    private static void assertCenter(double x, double y, double z, Box box) {
        assertEquals(x, box.getTranslateX(), 0.001, "x");
        assertEquals(y, box.getTranslateY(), 0.001, "y");
        assertEquals(z, box.getTranslateZ(), 0.001, "z");
    }

    @Test
    void testBuilderDefaults() {
        var box = onlyBox(VoxelRenderer.builder().build().render(List.of(OFF_CENTER), 64));

        assertSize(1.0, box);
        assertEquals(DrawMode.FILL, box.getDrawMode(), "render mode");
        assertColor(0.25, 0.5, 0.75, 1.0, diffuse(box), "the position gradient");
        assertColor(1.0, 1.0, 1.0, 0.3, material(box).getSpecularColor(), "the specular highlight");
        assertEquals(16.0, material(box).getSpecularPower(), 0.001, "specular power");
    }

    @Test
    void testBuilderWithCustomSettings() {
        var renderer = VoxelRenderer.builder()
                                    .voxelSize(2.0)
                                    .renderMode(VoxelRenderer.RenderMode.WIREFRAME)
                                    .materialScheme(VoxelRenderer.MaterialScheme.RAINBOW)
                                    .build();

        var box = onlyBox(renderer.render(List.of(OFF_CENTER), 64));

        assertSize(2.0, box);
        assertEquals(DrawMode.LINE, box.getDrawMode(), "render mode");
        assertEquals(Color.hsb(180.0, 0.8, 0.9), diffuse(box), "the rainbow hue of y = 32 of 64");
    }

    @Test
    void testRenderEmptyVoxelList() {
        var result = VoxelRenderer.builder().build().render(new ArrayList<>(), 64);

        assertEquals(0, result.getChildren().size());
    }

    @Test
    void testRenderSingleVoxel() {
        var renderer = VoxelRenderer.builder()
                                    .voxelSize(1.0)
                                    .renderMode(VoxelRenderer.RenderMode.FILLED)
                                    .build();

        var box = onlyBox(renderer.render(List.of(new Point3i(32, 32, 32)), 64));

        assertEquals(1.0, box.getWidth(), 0.001);
        assertEquals(1.0, box.getHeight(), 0.001);
        assertEquals(1.0, box.getDepth(), 0.001);
        assertEquals(DrawMode.FILL, box.getDrawMode());
    }

    @Test
    void testRenderMultipleVoxels() {
        var voxels = List.of(new Point3i(30, 31, 32), new Point3i(32, 33, 34), new Point3i(34, 35, 36));

        var boxes = boxes(VoxelRenderer.builder().build().render(voxels, 64));

        // each box centers on its own voxel: voxel - 64 / 2 + 1 / 2
        assertEquals(3, boxes.size());
        assertCenter(-1.5, -0.5, 0.5, boxes.get(0));
        assertCenter(0.5, 1.5, 2.5, boxes.get(1));
        assertCenter(2.5, 3.5, 4.5, boxes.get(2));
    }

    @Test
    void testRenderBatched() {
        var voxels = List.of(new Point3i(30, 31, 32), new Point3i(34, 35, 36));

        var boxes = boxes(VoxelRenderer.builder().build().renderBatched(voxels, 64));

        assertEquals(2, boxes.size());
        assertCenter(-1.5, -0.5, 0.5, boxes.get(0));
        assertCenter(2.5, 3.5, 4.5, boxes.get(1));
    }

    @Test
    void testPointsRenderMode() {
        var renderer = VoxelRenderer.builder().renderMode(VoxelRenderer.RenderMode.POINTS).build();

        var box = onlyBox(renderer.render(List.of(OFF_CENTER), 64));

        assertEquals(DrawMode.LINE, box.getDrawMode());
        assertEquals(0.3, box.getScaleX(), 0.001);
        assertEquals(0.3, box.getScaleY(), 0.001);
        assertEquals(0.3, box.getScaleZ(), 0.001);
    }

    @Test
    void testWireframeRenderMode() {
        var renderer = VoxelRenderer.builder().renderMode(VoxelRenderer.RenderMode.WIREFRAME).build();

        var box = onlyBox(renderer.render(List.of(new Point3i(32, 32, 32)), 64));

        assertEquals(DrawMode.LINE, box.getDrawMode());
    }

    @Test
    void testAllMaterialSchemes() {
        for (var scheme : VoxelRenderer.MaterialScheme.values()) {
            var renderer = VoxelRenderer.builder().materialScheme(scheme).baseColor(Color.ORANGE).build();

            var color = diffuse(onlyBox(renderer.render(List.of(OFF_CENTER), 64)));

            // the colors of the voxel (16, 32, 48) of a grid of 64
            var expected = switch (scheme) {
                case SOLID -> Color.ORANGE;
                case POSITION_GRADIENT -> new Color(0.25, 0.5, 0.75, 1.0);
                // t = distance from the center / half diagonal = 0.408248; (t, 0.5 - 0.3 t, 1 - t)
                case RADIAL_GRADIENT -> new Color(0.4082482905, 0.3775255129, 0.5917517095, 1.0);
                // the hash of the three coordinates, its low three bytes desaturated to 0.6
                case PROCEDURAL -> new Color(0.5950326797, 0.4326797386, 0.6115032680, 1.0);
                case RAINBOW -> Color.hsb(180.0, 0.8, 0.9);
            };
            assertColor(expected.getRed(), expected.getGreen(), expected.getBlue(), expected.getOpacity(), color,
                        scheme.name());
        }
    }

    @Test
    void testVoxelPositioning() {
        var renderer = VoxelRenderer.builder().voxelSize(2.0).build();
        var voxel = List.of(new Point3i(10, 20, 30));

        // a box centers on voxel * 2 - resolution * 2 / 2 + 1
        assertCenter(-43.0, -23.0, -3.0, onlyBox(renderer.render(voxel, 64)));

        var coarser = onlyBox(renderer.render(voxel, 40));
        assertCenter(-19.0, 1.0, 21.0, coarser);
        assertColor(0.25, 0.5, 0.75, 1.0, diffuse(coarser), "the position gradient of a grid of 40");
    }

    @Test
    void testLargeVoxelCount() {
        var voxels = new ArrayList<Point3i>();
        for (int i = 0; i < 10; i++) {
            for (int j = 0; j < 10; j++) {
                voxels.add(new Point3i(30 + i, 30 + j, 32));
            }
        }

        var result = VoxelRenderer.builder().build().render(voxels, 64);

        assertEquals(100, boxes(result).size());
    }
}
