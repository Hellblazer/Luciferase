/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.direct;

/**
 * A backup, named by the node that made it, the run of that node, and its number there. A node that starts again keeps its
 * own number, has a new run, and counts from 1 again, so no name is used twice.
 *
 * @author hal.hildebrand
 */
record ImageName(int node, long run, long number) {
}
