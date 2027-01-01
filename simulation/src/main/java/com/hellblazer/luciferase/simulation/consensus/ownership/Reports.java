/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.List;

/** The reports, or parts of reports, that one node has for another, in one message. */
public record Reports(List<Report> reports) implements NodeMessage {

    public Reports {
        reports = List.copyOf(reports);
    }
}
