// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.inspect;

import com.hellblazer.luciferase.esvt.core.ESVTData;

import java.util.ArrayList;
import java.util.List;

/**
 * Casts the same rays on the CPU reader and a {@link ParityDevice} and compares the answers.
 * <p>
 * Agreement is not accuracy: an error both readers make passes. {@code render/doc/ESVT_INSPECTION_SCHEMA.md} lists the
 * known ones with their figures: hits outside their leaf (under 4e-5 outside the face planes on the depth-5 and depth-8
 * scenes), and rays that only graze a leaf, which may miss it. The brute-force comparison behind them is on trees without
 * contours. Distances from a leaf here are how far a point is outside its face planes; the distance to the leaf can be up
 * to 4.6 times that, at a sharp vertex.
 */
public final class RayParity {

    /**
     * The most that two distances, two hit points or two normals may differ. The kernel does the CPU reader's
     * arithmetic in float, and its triangle test is written to round the same way, but elsewhere it may fuse a multiply
     * and an add, it has its own normalize and OpenCL allows its division 2.5 ulp, so the two are not held to be bit
     * equal. The project's figure for the float error of a ray's position against a triangle in the unit cube is 4e-7
     * ({@code MollerTrumboreIntersection.BOUNDARY_FLOAT_ERROR}); a distance is that error divided by the cosine of the
     * angle between the ray and the face. 1e-5 allows that down to a cosine of 0.04, about 2 degrees from grazing.
     * <p>
     * A far ray's distance is the distance from where the traversal moved it to plus that move, a float as large as
     * the camera distance, whose own last places exceed 1e-5 from a distance of 128 up, and 4 ulps of it exceed 1e-5
     * from 32 up. A distance is therefore allowed the larger of this and {@value #DISTANCE_ULPS} ulps of itself; a
     * point or a normal never is.
     */
    public static final float TOLERANCE = 1e-5f;

    static final int DISTANCE_ULPS = 4;

    static float distanceTolerance(float distance) {
        return Math.max(TOLERANCE, DISTANCE_ULPS * Math.ulp(distance));
    }

    private final ParityDevice device;

    public RayParity(ParityDevice device) {
        this.device = device;
    }

    /** As {@link #compare(ESVTData, float[], String, int, int, int)}, tolerating no mismatch and asking for one hit. */
    public InspectionResult.Parity compare(ESVTData data, float[] rays, String source, int maxMismatches) {
        return compare(data, rays, source, maxMismatches, 0, 1);
    }

    public InspectionResult.Parity compare(ESVTData data, float[] rays, String source, int maxMismatches, int tolerated,
                                           int minHits) {
        var cast = device.cast(data, rays);
        var cpu = new CpuCaster(data);
        int count = rays.length / 6;
        int cpuHits = 0, deviceHits = 0, bothHit = 0, hitMiss = 0, distances = 0, points = 0, normals = 0;
        int normalsCompared = 0;
        float worstDistance = 0, worstPoint = 0, worstNormal = 0;
        int worstDistanceRay = -1, worstPointRay = -1, worstNormalRay = -1;
        List<InspectionResult.Mismatch> first = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            var host = cpu.cast(rays, i);
            cpuHits += host.hit() ? 1 : 0;
            deviceHits += cast.hit()[i] ? 1 : 0;
            String kind = null;
            if (host.hit() != cast.hit()[i]) {
                hitMiss++;
                kind = "hitMiss";
            } else if (host.hit()) {
                bothHit++;
                float distance = Math.abs(cast.distance()[i] - host.distance());
                float point = apart(cast.points(), i, host.point());
                float normal = 0;
                if (host.normal() != null) {
                    normalsCompared++;
                    normal = apart(cast.normals(), i, host.normal());
                    if (normal > worstNormal) {
                        worstNormal = normal;
                        worstNormalRay = i;
                    }
                }
                if (distance > worstDistance) {
                    worstDistance = distance;
                    worstDistanceRay = i;
                }
                if (point > worstPoint) {
                    worstPoint = point;
                    worstPointRay = i;
                }
                // a NaN from the device is a mismatch, so the comparisons are written as "not within"
                if (!(distance <= distanceTolerance(host.distance()))) {
                    distances++;
                    kind = "distance";
                } else if (!(point <= TOLERANCE)) {
                    points++;
                    kind = "point";
                } else if (!(normal <= TOLERANCE)) {
                    normals++;
                    kind = "normal";
                }
            }
            if (kind != null && first.size() < maxMismatches) {
                first.add(new InspectionResult.Mismatch(i, kind, InspectionRays.ray(rays, i), host, deviceHit(cast, i),
                                                        cpu.steps(rays, i)));
            }
        }
        return new InspectionResult.Parity(cast.device(), source, count, TOLERANCE, cpuHits, deviceHits, bothHit, hitMiss,
                                           distances, points, normals, hitMiss + distances + points + normals,
                                           normalsCompared, worstDistance, worstDistanceRay, worstPoint, worstPointRay,
                                           worstNormal, worstNormalRay, tolerated, minHits, false, first);
    }

    /** The distance from the device's vector for ray {@code i} to the CPU reader's. */
    private static float apart(float[] device, int i, List<Float> host) {
        float dx = device[3 * i] - host.get(0);
        float dy = device[3 * i + 1] - host.get(1);
        float dz = device[3 * i + 2] - host.get(2);
        return (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static RayHit deviceHit(ParityDevice.Cast cast, int i) {
        if (!cast.hit()[i]) {
            return new RayHit(false, null, null, null, null, null, null, null, null, null);
        }
        return new RayHit(true, cast.distance()[i],
                          List.of(cast.points()[3 * i], cast.points()[3 * i + 1], cast.points()[3 * i + 2]),
                          List.of(cast.normals()[3 * i], cast.normals()[3 * i + 1], cast.normals()[3 * i + 2]), null,
                          null, null, null, null, null);
    }
}
