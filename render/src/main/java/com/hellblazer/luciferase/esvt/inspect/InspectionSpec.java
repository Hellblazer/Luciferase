// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.inspect;

import java.util.List;

/** The input of a scripted inspection: the spec version (1, or left out) and the actions, run in order. */
public record InspectionSpec(Integer schema, List<InspectionAction> actions) {
}
