/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.List;

/** The handovers that one node has for another, in one message. */
public record Handovers(List<Handover> handovers) implements NodeMessage {

    public Handovers {
        handovers = List.copyOf(handovers);
    }
}
