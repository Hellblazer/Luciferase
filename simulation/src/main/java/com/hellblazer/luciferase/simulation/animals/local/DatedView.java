// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.animals.local;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.motion.Grid;
import com.hellblazer.luciferase.lucien.motion.Leg;
import com.hellblazer.luciferase.lucien.motion.MotionIndex;
import com.hellblazer.luciferase.lucien.motion.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/** One observer region's history. Only its controller admits copies and reads the view. */
final class DatedView {
    static final long QUANTUM_MS = 1;

    /** Date is source time. Zero denotes initial state. A null leg withdraws the copy. */
    record Copy(long id, long owner, long epoch, long generation, long sequence, long date, Leg leg) {
        Copy {
            if (date < 0 || (leg != null && date < leg.start())) {
                throw new IllegalArgumentException("invalid observation date");
            }
        }
    }

    record Sighting(long id, long owner, Vec3 position) {}

    private static final Comparator<Copy> VERSION = Comparator.comparingLong(Copy::epoch)
            .thenComparingLong(Copy::generation).thenComparingLong(Copy::sequence);

    private final long latency;
    private final MotionIndex<LongEntityID> index;
    private final Map<Long, TreeMap<Long, LongEntityID>> histories = new HashMap<>();
    private final Map<LongEntityID, Copy> copies = new HashMap<>();
    private long nextKey;

    DatedView(Grid grid, long latency) {
        if (latency <= 0) throw new IllegalArgumentException("observation latency must be positive");
        this.latency = latency;
        index = MotionIndex.octree(grid);
    }

    void admit(Copy copy) {
        var history = histories.computeIfAbsent(copy.id(), ignored -> new TreeMap<>());
        var previous = history.floorEntry(copy.date());
        if (previous != null && VERSION.compare(copies.get(previous.getValue()), copy) >= 0) return;

        // Give each interval its own swept bounds, even when two intervals share a leg.
        var key = new LongEntityID(++nextKey);
        if (copy.leg() != null) index.put(key, copy.leg());

        // Both dates and versions increase along a history. A late message can make
        // already received predictions obsolete from its effective date onward.
        var later = history.tailMap(copy.date()).values().iterator();
        while (later.hasNext()) {
            var old = later.next();
            if (VERSION.compare(copies.get(old), copy) > 0) break;
            if (copies.remove(old).leg() != null) index.remove(old);
            later.remove();
        }
        copies.put(key, copy);
        history.put(copy.date(), key);
    }

    /** Bind the next prediction only after resolving evidence from the ending interval. */
    Optional<Copy> visible(long id, long time) {
        var history = histories.get(id);
        if (history == null) return Optional.empty();
        var entry = history.floorEntry(Math.max(0,time-latency));
        if (entry == null) return Optional.empty();
        return Optional.of(copies.get(entry.getValue())).filter(copy -> copy.leg()!=null);
    }

    List<Sighting> observe(long time, Vec3 eye, double radius, Set<Long> localIds) {
        return query(time, Math.max(0, time - latency), eye, radius, localIds);
    }

    /** Resolve contact at time t against the view just before visibility changes at t. */
    List<Sighting> ending(long time, Vec3 eye, double radius, Set<Long> localIds) {
        return query(time, Math.max(0, time - latency - QUANTUM_MS), eye, radius, localIds);
    }

    private List<Sighting> query(long time, long cutoff, Vec3 eye, double radius, Set<Long> localIds) {
        var results = new ArrayList<Sighting>();
        for (var hit : index.radius(eye, time, radius)) {
            var copy = copies.get(hit.id());
            if (localIds.contains(copy.id()) || copy.date() > cutoff) continue;
            // Select from the full history. The successor may be outside the radius or a withdrawal.
            if (hit.id().equals(histories.get(copy.id()).floorEntry(cutoff).getValue())) {
                results.add(new Sighting(copy.id(), copy.owner(), hit.position()));
            }
        }
        results.sort(Comparator.comparingDouble((Sighting s) -> eye.distanceSquared(s.position()))
                               .thenComparingLong(Sighting::id));
        return List.copyOf(results);
    }
}
