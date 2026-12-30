// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.inspect;

import java.util.List;

/**
 * What a ray met. A miss has only {@code hit} and, from the CPU reader, {@code iterations}. The device gives no node,
 * type or level, so those are null for its hits.
 */
public record RayHit(boolean hit, Float distance, List<Float> point, List<Float> normal, Integer node,
                     Integer parentNode, Integer childSlot, Integer tetType, Integer level, Integer iterations) {
}
