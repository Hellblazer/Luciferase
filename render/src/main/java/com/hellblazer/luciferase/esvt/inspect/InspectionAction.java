// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.inspect;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

import java.util.List;

/**
 * One step of an inspection spec, told apart by its {@code action} property. Optional fields are null when the spec
 * leaves them out; the runner supplies the defaults, and the report echoes the action as it was written.
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "action")
@JsonSubTypes({ @JsonSubTypes.Type(value = InspectionAction.Scene.class, name = "scene"),
                @JsonSubTypes.Type(value = InspectionAction.Camera.class, name = "camera"),
                @JsonSubTypes.Type(value = InspectionAction.Raycast.class, name = "raycast"),
                @JsonSubTypes.Type(value = InspectionAction.Explain.class, name = "explain"),
                @JsonSubTypes.Type(value = InspectionAction.Render.class, name = "render"),
                @JsonSubTypes.Type(value = InspectionAction.Parity.class, name = "parity"),
                @JsonSubTypes.Type(value = InspectionAction.Assert.class, name = "assert") })
@JsonInclude(JsonInclude.Include.NON_NULL)
public sealed interface InspectionAction {

    /** The name later actions refer to this one's result by, or null. */
    String id();

    /** Build the scene: {@code type} is {@code spheres} or {@code scatter}, drawn from {@code seed}. */
    record Scene(String id, String type, Long seed, Integer grid, Integer depth, Integer count, Boolean contours)
    implements InspectionAction {
    }

    record Camera(String id, List<Float> position, List<Float> lookAt, Float fovDegrees, Integer width, Integer height)
    implements InspectionAction {
    }

    /** A ray given by {@code origin} and {@code direction}, or the camera's ray through {@code pixel}. */
    record Raycast(String id, List<Float> origin, List<Float> direction, List<Integer> pixel)
    implements InspectionAction {
    }

    /** As {@link Raycast}, with every decision of the traversal. */
    record Explain(String id, List<Float> origin, List<Float> direction, List<Integer> pixel)
    implements InspectionAction {
    }

    /** Draw the camera's frame with the CPU reader. */
    record Render(String id) implements InspectionAction {
    }

    /** Cast the same rays on the CPU reader and the device: {@code source} is {@code seeded} or {@code camera}. */
    record Parity(String id, String source, Integer rays, Long seed, Integer maxMismatches)
    implements InspectionAction {
    }

    /** A check on the result of the action named {@code of}. */
    record Assert(String id, String check, String of, Boolean expected, Float value, Float tolerance, Integer max,
                  Integer min) implements InspectionAction {
    }
}
