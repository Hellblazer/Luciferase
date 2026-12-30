// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.inspect;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.hellblazer.luciferase.esvt.traversal.ESVTTraversalSink;

import java.util.List;

/** What an action produced, told apart by its {@code type} property. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonSubTypes({ @JsonSubTypes.Type(value = InspectionResult.Scene.class, name = "scene"),
                @JsonSubTypes.Type(value = InspectionResult.Camera.class, name = "camera"),
                @JsonSubTypes.Type(value = InspectionResult.Raycast.class, name = "raycast"),
                @JsonSubTypes.Type(value = InspectionResult.Explain.class, name = "explain"),
                @JsonSubTypes.Type(value = InspectionResult.Render.class, name = "render"),
                @JsonSubTypes.Type(value = InspectionResult.Parity.class, name = "parity"),
                @JsonSubTypes.Type(value = InspectionResult.Assertion.class, name = "assert") })
public sealed interface InspectionResult {

    record Scene(int voxels, int nodes, int leaves, int contours, int farPointers, int maxDepth)
    implements InspectionResult {
    }

    record Camera(int width, int height) implements InspectionResult {
    }

    record Raycast(InspectionRay ray, RayHit hit) implements InspectionResult {
    }

    record Explain(InspectionRay ray, RayHit hit, List<ESVTTraversalSink.Step> steps) implements InspectionResult {
    }

    record Render(int width, int height, int hitPixels) implements InspectionResult {
    }

    /**
     * The device against the CPU reader on the same rays. A ray is mismatched when one side hits and the other does not,
     * or both hit and the distances or the points differ by more than {@code tolerance}, or the CPU reader has a normal
     * there (a contour's) and the device's differs from it by more than {@code tolerance}. The kernel does not report the
     * node it hit, so nodes are never compared.
     */
    record Parity(String device, String source, int rays, float tolerance, int cpuHits, int deviceHits, int bothHit,
                  int hitMissMismatches, int distanceMismatches, int pointMismatches, int normalMismatches,
                  int mismatches, int normalsCompared, float worstDistanceDifference, int worstDistanceRay,
                  float worstPointDifference, int worstPointRay, float worstNormalDifference, int worstNormalRay,
                  int toleratedMismatches, int minHits, boolean hitNodeCompared, List<Mismatch> firstMismatches)
    implements InspectionResult {

        /** Whether the rays differ no more than tolerated and enough of them hit for that to mean anything. */
        public boolean passed() {
            return mismatches <= toleratedMismatches && cpuHits >= minHits;
        }
    }

    /** One mismatched ray, with the CPU reader's account of it. {@code kind} is hitMiss, distance, point or normal. */
    record Mismatch(int ray, String kind, InspectionRay input, RayHit cpu, RayHit device,
                    List<ESVTTraversalSink.Step> cpuSteps) {
    }

    record Assertion(String check, String of, String expected, String actual) implements InspectionResult {
    }
}
