// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.inspect;

import com.hellblazer.luciferase.esvt.core.ESVTData;

/** Something that casts rays through an ESVT structure and is not the CPU reader. */
public interface ParityDevice {

    /**
     * @param data the structure
     * @param rays six floats a ray: origin, then unit direction
     * @throws IllegalStateException if there is no device
     */
    Cast cast(ESVTData data, float[] rays);

    /**
     * The device's answers, one per ray.
     *
     * @param device    its name
     * @param hit       whether the ray hit
     * @param distance  distance along the ray; meaningful for a hit
     * @param points    three floats a ray; meaningful for a hit
     * @param normals   three floats a ray; meaningful for a hit
     */
    record Cast(String device, boolean[] hit, float[] distance, float[] points, float[] normals) {
    }
}
