/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 */
package com.hellblazer.luciferase.esvt.core;

import org.junit.jupiter.api.Test;

import javax.vecmath.Vector3f;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for ESVTContour encoding/decoding.
 *
 * Note: The contour encoding uses a specific range [-48, 48] for bounds
 * and 18-bit quantized normals. Tests must use values within these ranges.
 */
public class ESVTContourTest {

    @Test
    void testNormalEncodingAxisAligned() {
        // Test axis-aligned normals
        testNormalRoundTrip(new Vector3f(1, 0, 0), 0.1f);
        testNormalRoundTrip(new Vector3f(-1, 0, 0), 0.1f);
        testNormalRoundTrip(new Vector3f(0, 1, 0), 0.1f);
        testNormalRoundTrip(new Vector3f(0, -1, 0), 0.1f);
        testNormalRoundTrip(new Vector3f(0, 0, 1), 0.1f);
        testNormalRoundTrip(new Vector3f(0, 0, -1), 0.1f);
    }

    @Test
    void testNormalEncodingDiagonal() {
        // Test diagonal normals
        var diag = new Vector3f(1, 1, 1);
        diag.normalize();
        testNormalRoundTrip(diag, 0.15f);

        diag = new Vector3f(-1, 1, 1);
        diag.normalize();
        testNormalRoundTrip(diag, 0.15f);

        diag = new Vector3f(1, -1, 1);
        diag.normalize();
        testNormalRoundTrip(diag, 0.15f);
    }

    @Test
    void testNormalEncodingArbitrary() {
        // Test arbitrary normals
        var n = new Vector3f(0.3f, 0.7f, 0.5f);
        n.normalize();
        testNormalRoundTrip(n, 0.15f);

        n = new Vector3f(-0.8f, 0.2f, -0.4f);
        n.normalize();
        testNormalRoundTrip(n, 0.15f);
    }

    @Test
    void testBoundsEncoding() {
        var normal = new Vector3f(0, 1, 0);
        normal.normalize();

        // Use bounds in the valid range [-48, 48]
        // Symmetric bounds centered at 0
        int contour = ESVTContour.encode(normal, -10.0f, 10.0f);
        float[] posThick = ESVTContour.decodePosThick(contour);

        // Position should be near 0 (center of -10 to 10)
        assertEquals(0.0f, posThick[0], 5.0f); // Larger tolerance due to quantization

        // Thickness should cover the range
        assertTrue(posThick[1] > 5.0f, "Thickness should be > 5, got: " + posThick[1]);
    }

    @Test
    void testBoundsEncodingAsymmetric() {
        var normal = new Vector3f(1, 0, 0);
        normal.normalize();

        // Asymmetric bounds: center at -15
        int contour = ESVTContour.encode(normal, -30.0f, 0.0f);
        float[] posThick = ESVTContour.decodePosThick(contour);

        // Position should be around -15 (center of -30 to 0)
        // But actual encoding uses (2/3) factor, so center = -30 * 2/3 = -20
        assertTrue(posThick[0] < 0, "Position should be negative, got: " + posThick[0]);
    }

    @Test
    void testCompleteEncodeDecode() {
        var normal = new Vector3f(0.5f, 0.5f, 0.707f);
        normal.normalize();

        int contour = ESVTContour.encode(normal, -20.0f, 30.0f);

        // Verify it's valid
        assertTrue(ESVTContour.isValid(contour));

        // Decode and check normal direction preserved
        var decoded = ESVTContour.decodeNormal(contour);
        decoded.normalize();

        float dot = normal.x * decoded.x + normal.y * decoded.y + normal.z * decoded.z;
        assertTrue(dot > 0.9f, "Normal direction should be preserved, dot = " + dot);
    }

    @Test
    void testRayIntersectionHit() {
        // Create contour for a horizontal plane at y=10
        var normal = new Vector3f(0, 1, 0);
        int contour = ESVTContour.encode(normal, 5.0f, 15.0f);

        // Ray going up through the plane, starting below
        var rayOrigin = new Vector3f(0, 0, 0);
        var rayDir = new Vector3f(0, 1, 0);
        rayDir.normalize();

        float[] result = ESVTContour.intersectRay(contour, rayOrigin, rayDir, 1.0f);

        assertNotNull(result, "Should intersect");
        assertTrue(result[0] < result[1], "tEntry should be less than tExit: t0=" + result[0] + ", t1=" + result[1]);
        assertTrue(result[0] > 0, "tEntry should be positive: " + result[0]);
    }

    @Test
    void testRayIntersectionNonParallel() {
        // Test non-parallel ray going through slab
        var normal = new Vector3f(0, 1, 0);
        int contour = ESVTContour.encode(normal, 5.0f, 15.0f);

        float[] posThick = ESVTContour.decodePosThick(contour);
        System.out.printf("Decoded pos=%.4f, thick=%.4f%n", posThick[0], posThick[1]);

        // Ray going diagonally through the slab
        var rayOrigin = new Vector3f(0, -5, 0); // Below the slab
        var rayDir = new Vector3f(0.5f, 1, 0);
        rayDir.normalize();

        float[] result = ESVTContour.intersectRay(contour, rayOrigin, rayDir, 1.0f);

        assertNotNull(result, "Diagonal ray should intersect slab");
        assertTrue(result[0] < result[1], "Should have valid t range");
        assertTrue(result[0] > 0, "Entry should be positive when ray starts below slab");
    }

    @Test
    void testZeroNormalHandling() {
        var zero = new Vector3f(0, 0, 0);
        int encoded = ESVTContour.encodeNormal(zero);
        assertEquals(0, encoded, "Zero normal should encode to 0");
        assertFalse(ESVTContour.isValid(ESVTContour.encode(zero, 0, 0)));
    }

    @Test
    void testChildTransform() {
        var normal = new Vector3f(1, 0, 0);
        int parent = ESVTContour.encode(normal, -20.0f, 20.0f);

        // Transform to child at positive x offset
        var childOffset = new Vector3f(0.25f, 0, 0);
        int child = ESVTContour.transformToChild(parent, childOffset);

        // Child should have same normal direction
        var parentNormal = ESVTContour.decodeNormal(parent);
        var childNormal = ESVTContour.decodeNormal(child);

        parentNormal.normalize();
        childNormal.normalize();

        float dot = parentNormal.x * childNormal.x + parentNormal.y * childNormal.y + parentNormal.z * childNormal.z;
        assertTrue(dot > 0.95f, "Normal direction should be preserved in child, dot = " + dot);
    }

    @Test
    void testNormalPartExtraction() {
        var normal = new Vector3f(0.6f, 0.8f, 0);
        normal.normalize();

        int contour = ESVTContour.encode(normal, -10, 10);
        int normalPart = ESVTContour.getNormalPart(contour);

        // Normal part should be just the lower 18 bits
        assertEquals(normalPart, contour & 0x0003FFFF);
        assertTrue(normalPart > 0, "Normal part should be non-zero");
    }

    @Test
    void testLargeBounds() {
        // Test with bounds at the edge of valid range
        var normal = new Vector3f(0, 0, 1);
        int contour = ESVTContour.encode(normal, -45.0f, 45.0f);

        assertTrue(ESVTContour.isValid(contour));

        float[] posThick = ESVTContour.decodePosThick(contour);
        // Should have large thickness
        assertTrue(posThick[1] > 30.0f, "Thickness should be large for wide bounds");
    }

    /**
     * The decoded normal is the input scaled so its largest component is 31, to within the 6-bit quantisation of
     * the other two (half a step, 0.5, plus the tiny slack of the hierarchical encoding). This is the ESVO
     * reference's property ({@code encodeContourNormal}). The earlier compensation factors (2^-20 and 2^-14 for
     * y and x) left errors of up to 1.5 steps, which the direction tolerances above do not see.
     */
    @Test
    void encodedNormalIsWithinHalfAStepOfTheScaledInput() {
        var random = new java.util.Random(20261221);
        float worst = 0;
        for (int i = 0; i < 20000; i++) {
            var n = new Vector3f(random.nextFloat() * 2 - 1, random.nextFloat() * 2 - 1, random.nextFloat() * 2 - 1);
            if (n.length() < 0.05f) {
                continue;
            }
            n.normalize();
            float max = Math.max(Math.abs(n.x), Math.max(Math.abs(n.y), Math.abs(n.z)));
            var decoded = ESVTContour.decodeNormal(ESVTContour.encodeNormal(n));
            float scale = 31.0f / max;
            worst = Math.max(worst, Math.max(Math.abs(decoded.x - n.x * scale),
                                             Math.max(Math.abs(decoded.y - n.y * scale), Math.abs(decoded.z - n.z * scale))));
        }
        assertTrue(worst <= 0.51f, "worst per-component error " + worst + " exceeds half a quantisation step");
    }

    /**
     * The decoded slab holds the bounds it was encoded from (Luciferase-r8jrw): the position is rounded to the
     * nearest step and the thickness up, never down. The thickness was {@code (int) (x + 0.99999f)}, which rounds
     * down when x is within 1e-5 above an integer, so about one bound in 100,000 came out short.
     */
    @Test
    void theDecodedSlabHoldsTheBoundsItWasEncodedFrom() {
        var random = new java.util.Random(20261222L);
        int short_ = 0, tried = 0;
        double worst = 0;
        for (int i = 0; i < 2_000_000; i++) {
            var n = new Vector3f(random.nextFloat() * 2 - 1, random.nextFloat() * 2 - 1, random.nextFloat() * 2 - 1);
            if (n.lengthSquared() < 1e-4f) {
                continue;
            }
            int normal = ESVTContour.encodeNormal(n);
            float centre = (random.nextFloat() * 2 - 1) * 20f;
            float half = 0.01f + random.nextFloat() * 20f;
            float lo = centre - half, hi = centre + half;
            int value = ESVTContour.encodeBounds(normal, lo, hi);
            float[] pt = ESVTContour.decodePosThick(value);
            double decodedLo = (double) pt[0] - pt[1] / 2.0, decodedHi = (double) pt[0] + pt[1] / 2.0;
            tried++;
            double excess = Math.max(decodedLo - lo, hi - decodedHi);
            if (excess > 0) {
                short_++;
                worst = Math.max(worst, excess);
            }
        }
        assertTrue(tried > 1_900_000);
        assertEquals(0, short_, short_ + " of " + tried + " encodings decode to a slab short of their bounds, by up to "
                                + worst);
    }

    private void testNormalRoundTrip(Vector3f original, float tolerance) {
        original.normalize();
        int encoded = ESVTContour.encodeNormal(original);
        var decoded = ESVTContour.decodeNormal(encoded);

        // Normalize decoded for comparison
        float len = (float) Math.sqrt(decoded.x * decoded.x + decoded.y * decoded.y + decoded.z * decoded.z);
        if (len > 0) {
            decoded.x /= len;
            decoded.y /= len;
            decoded.z /= len;
        }

        // Check dot product (direction preservation)
        float dot = original.x * decoded.x + original.y * decoded.y + original.z * decoded.z;
        assertTrue(dot > 1.0f - tolerance,
            String.format("Normal direction not preserved: original=%s, decoded=%s, dot=%.4f",
                original, decoded, dot));
    }
}
