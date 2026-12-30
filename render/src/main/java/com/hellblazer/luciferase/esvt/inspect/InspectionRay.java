// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.inspect;

import java.util.List;

/** A ray with a unit direction, in the unit cube's coordinates. */
public record InspectionRay(List<Float> origin, List<Float> direction) {
}
