// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.animals.local;

import com.hellblazer.luciferase.lucien.motion.*;
import com.hellblazer.luciferase.simulation.animals.local.DatedView.Copy;
import com.hellblazer.luciferase.simulation.animals.local.DatedView.Sighting;

import java.util.*;

/** Ordered, complete source history. No publication filter, version selection code or spatial index. */
final class PartitionReference {
    static List<Sighting> read(List<Copy> changes, long time, long latency, Vec3 eye,
                               double reach, Set<Long> local) {
        Map<Long,Copy> latest = new HashMap<>();
        for (var change : changes) {
            if (change.date() <= Math.max(0,time-latency)) latest.put(change.id(),change);
        }
        var result = new ArrayList<Sighting>();
        for (var c : latest.values()) {
            if (local.contains(c.id()) || c.leg()==null) continue;
            var point = c.leg().at(time);
            if (point.distanceSquared(eye)<=reach*reach) result.add(new Sighting(c.id(),c.owner(),point));
        }
        result.sort(Comparator.comparingDouble((Sighting s) -> s.position().distanceSquared(eye))
                              .thenComparingLong(Sighting::id));
        return result;
    }
}
