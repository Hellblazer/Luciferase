// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.inspect;

import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InspectionRaysTest {

    @Test
    void aGrazingRayLiesInADyadicGridPlaneThroughoutItsLength() {
        var rays = InspectionRays.grazing(5, 2000);
        assertArrayEquals(rays, InspectionRays.grazing(5, 2000));
        int diagonal = 0;
        var planeAxes = new int[3];
        for (int i = 0; i < 2000; i++) {
            int at = i * 6;
            int flat = -1;
            int zero = 0;
            for (int axis = 0; axis < 3; axis++) {
                if (rays[at + 3 + axis] == 0f) {
                    zero++;
                    float scaled = rays[at + axis] * 64;
                    if (scaled == Math.rint(scaled) && scaled > 0 && scaled < 64) {
                        flat = axis;
                    }
                }
            }
            assertTrue(flat >= 0, "ray " + i + " is in no grid plane of the cube");
            planeAxes[flat]++;
            float length = 0;
            for (int axis = 0; axis < 3; axis++) {
                length += rays[at + 3 + axis] * rays[at + 3 + axis];
                float scaled = rays[at + axis] * 64;
                assertEquals(Math.rint(scaled), scaled, "an origin off the grid rounds differently in the two readers");
            }
            assertEquals(1f, length, 1e-6f);
            diagonal += zero == 1 ? 1 : 0;
        }
        assertTrue(diagonal > 500 && diagonal < 1500, "diagonal and axis rays: " + diagonal);
        assertTrue(planeAxes[0] > 200 && planeAxes[1] > 200 && planeAxes[2] > 200);
    }

    @Test
    void aUnitDirectionIsTakenBitForBitSoThatAReportedRayReplays() {
        var rays = InspectionRays.seeded(3, 5000);
        for (int i = 0; i < 5000; i++) {
            int at = i * 6;
            var again = InspectionRays.of(new Point3f(rays[at], rays[at + 1], rays[at + 2]),
                                          new Vector3f(rays[at + 3], rays[at + 4], rays[at + 5]));
            for (int j = 0; j < 6; j++) {
                assertEquals(rays[at + j], again[j], "ray " + i);
            }
        }
        var longer = InspectionRays.of(new Point3f(), new Vector3f(0, 3, 4));
        assertEquals(0.6f, longer[4]);
        assertEquals(0.8f, longer[5]);
    }
}
