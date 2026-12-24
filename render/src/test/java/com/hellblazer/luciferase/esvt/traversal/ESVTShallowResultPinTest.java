// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.traversal;

import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.inspect.InspectionRays;
import com.hellblazer.luciferase.esvt.inspect.SeededScene;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What the CPU reader answers on shallow trees for rays with no zero component, bit for bit: the digest was taken from
 * the reader as it was before the determinant test became relative and the clamp of zero components went (main at
 * e5d32c8b8).
 * <p>
 * One ray of the 400,000 answers differently, and its digest leaves it out: at depth 8 the absolute determinant threshold
 * already dropped a face met at a slant, and main reported the face behind it.
 */
class ESVTShallowResultPinTest {

    private static final int RAYS = 80_000;

    /** The ray, by its place in the seeded set, that main answered wrongly on the depth 8 tree. */
    private static final int MOVED = 71_319;

    private record Pin(String type, long seed, int grid, int depth, int count, boolean contoured, int leftOut, int hits,
                       String digest) {

        ESVTData build() {
            var builder = contoured ? new ESVTBuilder() : new ESVTBuilder(ESVTBuilder.NO_CONTOURS);
            return builder.buildFromVoxels(SeededScene.voxels(type, seed, grid, count), depth, grid);
        }
    }

    private static final Pin[] PINS = {
        new Pin("spheres", 11, 32, 5, 4, false, -1, 40010,
                "12caec224b71381dc3f7f696b40cc5bb38780ba4c413fcf4f3a0399ec975764c"),
        new Pin("spheres", 11, 32, 5, 4, true, -1, 39879,
                "b57d433c66f637c681a336faf016d56eb78b1976566fef29b62d9bbaae33288c"),
        new Pin("scatter", 11, 32, 5, 2000, true, -1, 98993,
                "da49e5b863582481960ecc21b7dde13330cbfc33c3cb41a29a16065896f941c0"),
        new Pin("spheres", 23, 128, 8, 4, true, MOVED, 18679,
                "bc32474c4a12e1563e8b01866c7f0de910f23b73f875a7570738940b67d5a0de") };

    /** Rays from about 100 away, which the reader moves toward the cube before it traverses. */
    private static float[] far(long seed, int count) {
        var random = new Random(seed);
        var rays = new float[6 * count];
        for (int i = 0; i < count; i++) {
            double x = random.nextGaussian(), y = random.nextGaussian(), z = random.nextGaussian();
            double length = Math.sqrt(x * x + y * y + z * z);
            var origin = new float[] { (float) (0.5 + 100 * x / length), (float) (0.5 + 100 * y / length),
                                       (float) (0.5 + 100 * z / length) };
            double dx = 0.1 + 0.8 * random.nextFloat() - origin[0], dy = 0.1 + 0.8 * random.nextFloat() - origin[1],
                   dz = 0.1 + 0.8 * random.nextFloat() - origin[2];
            double to = Math.sqrt(dx * dx + dy * dy + dz * dz);
            System.arraycopy(origin, 0, rays, 6 * i, 3);
            rays[6 * i + 3] = (float) (dx / to);
            rays[6 * i + 4] = (float) (dy / to);
            rays[6 * i + 5] = (float) (dz / to);
        }
        return rays;
    }

    private static int cast(ESVTData data, float[] rays, int leftOut, MessageDigest digest) {
        var traversal = new ESVTTraversal();
        var record = ByteBuffer.allocate(64);
        int hits = 0;
        for (int i = 0; i < rays.length / 6; i++) {
            if (i == leftOut) {
                continue;
            }
            int at = 6 * i;
            var ray = new ESVTRay(rays[at], rays[at + 1], rays[at + 2], rays[at + 3], rays[at + 4], rays[at + 5]);
            var r = traversal.castRay(ray, data.nodes(), data.hasContours() ? data.contours() : null,
                                      data.hasFarPointers() ? data.farPointers() : null, 0);
            record.clear();
            record.put((byte) (r.hit ? 1 : 0)).putInt(r.iterations);
            if (r.hit) {
                hits++;
                record.putInt(Float.floatToIntBits(r.t)).putInt(Float.floatToIntBits(r.x))
                      .putInt(Float.floatToIntBits(r.y)).putInt(Float.floatToIntBits(r.z)).putInt(r.nodeIndex)
                      .putInt(r.childIndex).put(r.tetType).put(r.entryFace).put(r.exitFace).putInt(r.scale);
                if (r.normal != null) {
                    record.putInt(Float.floatToIntBits(r.normal.x)).putInt(Float.floatToIntBits(r.normal.y))
                          .putInt(Float.floatToIntBits(r.normal.z));
                }
            }
            digest.update(record.array(), 0, record.position());
        }
        return hits;
    }

    @Test
    @DisplayName("shallow results on 400000 seeded rays are what they were, bit for bit")
    void shallowResultsAreUnchanged() throws NoSuchAlgorithmException {
        var actual = new StringBuilder();
        var expected = new StringBuilder();
        for (var pin : PINS) {
            var data = pin.build();
            var digest = MessageDigest.getInstance("SHA-256");
            int hits = cast(data, InspectionRays.seeded(31, RAYS), pin.leftOut(), digest)
                       + cast(data, far(32, RAYS / 4), -1, digest);
            var name = pin.type() + " depth " + pin.depth() + (pin.contoured() ? " contoured" : " plain");
            actual.append(name).append(": hits ").append(hits).append(' ')
                  .append(HexFormat.of().formatHex(digest.digest())).append('\n');
            expected.append(name).append(": hits ").append(pin.hits()).append(' ').append(pin.digest()).append('\n');
        }
        assertEquals(expected.toString(), actual.toString());
    }

    /**
     * The ray meets the face at {@code |cos| = 0.0027}, a determinant of 4.0e-8, under the old 1e-7; main skipped it and
     * reported {@code t = 0.61410123}, the face of the same leaf behind it.
     */
    @Test
    @DisplayName("the one shallow ray that moved now hits the slanted face in front")
    void theRayThatMovedHitsTheFaceInFront() {
        var rays = InspectionRays.seeded(31, RAYS);
        var data = PINS[PINS.length - 1].build();
        int at = 6 * MOVED;
        var result = new ESVTTraversal().castRay(
        new ESVTRay(rays[at], rays[at + 1], rays[at + 2], rays[at + 3], rays[at + 4], rays[at + 5]), data.nodes(),
        data.hasContours() ? data.contours() : null, data.hasFarPointers() ? data.farPointers() : null, 0);
        assertEquals(true, result.hit);
        assertEquals(0.6110411f, result.t);
    }
}
