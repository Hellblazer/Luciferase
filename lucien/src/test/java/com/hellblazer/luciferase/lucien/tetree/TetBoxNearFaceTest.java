// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.VolumeBounds;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The box test of a tetrahedron where a coordinate is large and another has a fraction, so that their difference does
 * not fit a float: boxes a few hundredths from a face, against separating axes in {@code double}.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class TetBoxNearFaceTest {

    private static final byte LEVEL = 17;
    private static final int  H     = Constants.lengthAtLevel(LEVEL);

    @Test
    void aBoxTwoHundredthsFromASlantedFaceMissesIt() {
        var tet = new Tet(700_000, 0, 0, LEVEL, (byte) 1);
        // x - y is at most 699999.98 in the box and at least 700000 in the tetrahedron
        assertFalse(tet.intersects12DOP(699_999f, 0.02f, 0f, 700_000f, 1f, 0.01f));
        assertFalse(Tet.intersects12DOPStatic(700_000, 0, 0, LEVEL, 1, 699_999f, 0.02f, 0f, 700_000f, 1f, 0.01f));
        assertTrue(tet.intersects12DOP(699_999f, 0f, 0f, 700_000f, 1f, 0.01f), "touching at the vertex");
    }

    @Test
    void boxesNearFacesFarFromTheOrigin() {
        var random = new Random(0x5eed);
        int[] anchors = { 0, 700_000, 1_400_000 };
        float[] offsets = { -1, -0.02f, 0, 0.02f, 1, H / 2f, H - 0.02f, H, H + 0.02f };
        var wrong = new ArrayList<String>();
        var meeting = 0;
        var apart = 0;
        for (var i = 0; i < 200_000; i++) {
            var anchor = new int[3];
            var low = new float[3];
            var high = new float[3];
            for (var axis = 0; axis < 3; axis++) {
                anchor[axis] = anchors[random.nextInt(anchors.length)];
                var a = anchor[axis] + offsets[random.nextInt(offsets.length)];
                var b = anchor[axis] + offsets[random.nextInt(offsets.length)];
                low[axis] = Math.min(a, b);
                high[axis] = Math.max(a, b);
            }
            var type = random.nextInt(6);
            var tet = new Tet(anchor[0], anchor[1], anchor[2], LEVEL, (byte) type);
            var box = new VolumeBounds(low[0], low[1], low[2], high[0], high[1], high[2]);
            var truth = RangeHandleTest.meets(tet.coordinates(), box);
            if (truth) {
                meeting++;
            } else {
                apart++;
            }
            var answered = tet.intersects12DOP(low[0], low[1], low[2], high[0], high[1], high[2]);
            var answeredStatic = Tet.intersects12DOPStatic(anchor[0], anchor[1], anchor[2], LEVEL, type, low[0], low[1],
                                                           low[2], high[0], high[1], high[2]);
            if (answered != truth || answeredStatic != truth) {
                wrong.add(tet + " " + box + " meets: " + truth);
            }
        }
        assertEquals(0, wrong.size(), () -> "wrong answers, first: " + wrong.subList(0, Math.min(3, wrong.size())));
        assertTrue(meeting > 10_000 && apart > 10_000, "meeting " + meeting + ", apart " + apart);
    }
}
