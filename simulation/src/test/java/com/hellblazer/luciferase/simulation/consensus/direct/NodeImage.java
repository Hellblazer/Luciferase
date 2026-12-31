/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.direct;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * A backup: all regions that a node runs, at one instant, and the nodes that are to keep it.
 *
 * @param stopped the regions that were stopped by the entries that the node had come to in the log
 * @author hal.hildebrand
 */
record NodeImage<S>(UUID world, ImageName name, Set<Integer> keepers, Map<Integer, RegionImage<S>> regions,
                    Set<Integer> stopped) {
}
