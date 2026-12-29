/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.camera;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.simulation.viz.camera.CameraMap.Machine;
import com.hellblazer.luciferase.simulation.viz.camera.CameraMap.Region;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/** Which machine has what, and which part of a world is asked for. */
class CameraMapTest {

    /** Three cubes in a row, 256 wide: a has the first, b the second, c nothing; the third is missing. */
    private static CameraMap map() {
        byte level = 0;
        while (Constants.lengthAtLevel(level) != 256) {
            level++;
        }
        var regions = new ArrayList<Region>();
        for (byte type = 0; type < 6; type++) {
            regions.add(new Region(new Tet(0, 0, 0, level, type), "a"));
            regions.add(new Region(new Tet(256, 0, 0, level, type), "b"));
        }
        return new CameraMap(List.of(new Machine("a", 3), new Machine("b", 0), new Machine("c", 1)), regions);
    }

    @Test
    void findsTheMachineAndHowFarItIs() {
        for (var map : List.of(map(), CameraMap.read(map().write()))) {
            var random = new Random(7);
            for (int i = 0; i < 500; i++) {
                var at = new Point3f(random.nextFloat() * 768, random.nextFloat() * 256, random.nextFloat() * 256);
                double a = Math.max(0, at.x - 256), b = Math.max(0, Math.max(256 - at.x, at.x - 512));
                assertEquals(a, map.distance("a", at), 1e-3, () -> "a from " + at);
                assertEquals(b, map.distance("b", at), 1e-3, () -> "b from " + at);
                assertEquals(a < b ? "a" : "b", map.nearest(at, 300), () -> "at " + at);
            }
            assertNull(map.nearest(new Point3f(700, 10, 10), 100), "nothing so near");
            assertEquals(Double.POSITIVE_INFINITY, map.distance("c", new Point3f()));
            assertEquals(Double.POSITIVE_INFINITY, map.distance("d", new Point3f()));
        }
    }

    @Test
    void aRunThatIsOverDoesNotSpeak() {
        var map = CameraMap.read(map().write());
        assertFalse(map.speaks("a", 2));
        assertTrue(map.speaks("a", 3));
        assertTrue(map.speaks("a", 4));
        assertTrue(map.speaks("d", 0), "nothing is known against it");
    }

    @Test
    void refusesWhatMakesNoSense() {
        assertThrows(IllegalArgumentException.class, () -> new CameraMap(List.of(new Machine("a", 1), new Machine("a", 2)), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new CameraMap(List.of(), List.of(new Region(new Tet(0, 0, 0, (byte) 0, (byte) 0), "a"))));
    }

    /** All that a viewer sees is in the area, wherever between the grid's points its camera is. */
    @Test
    void anAreaHoldsAllThatItsCamerasSee() {
        var random = new Random(11);
        for (int i = 0; i < 200; i++) {
            var camera = new Point3f(random.nextFloat() * 1000, random.nextFloat() * 1000, random.nextFloat() * 1000);
            var written = CameraArea.around(List.of(new Point3f(5000, 5000, 5000), camera)).write();
            assertEquals(2, written.getInt());
            var area = CameraArea.read(written);
            for (int j = 0; j < 50; j++) {
                double turn = random.nextDouble() * 2 * Math.PI, z = random.nextDouble() * 2 - 1, r = Math.sqrt(1 - z * z);
                var at = new Point3f(camera);
                at.add(new Point3f((float) (r * Math.cos(turn)) * CameraView.REACH, (float) (r * Math.sin(turn)) * CameraView.REACH, (float) z * CameraView.REACH));
                assertTrue(area.contains(at.x, at.y, at.z), at + " from " + camera);
            }
            assertFalse(area.contains(camera.x + 300, camera.y, camera.z));
        }
        assertTrue(CameraArea.around(List.of()).isEmpty());
        assertEquals(CameraArea.around(List.of(new Point3f(1, 1, 1))), CameraArea.around(List.of(new Point3f(2, 0, 3), new Point3f(1, 1, 1))));
    }
}
