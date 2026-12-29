/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * The whole world at one place in the log (RDR-025, "Saving a world"): where the log has a save mark ({@link Batch.Mark#SAVE}),
 * each node writes down what it has, and the parts are put together here. The nodes come to the mark at different times and
 * do not stop for it.
 * <p>
 * A node's part is what {@link RegionStates#backup} gives, taken after the node has carried out the effects of the mark's
 * batch and before those of any later one, with its maps as they are then: a node whose log runs ahead of its stores keeps
 * a copy of the maps at the mark. All nodes have equal maps there, so any one's will do to put the parts together.
 * <p>
 * Each region comes from its host, if the host has its state, and otherwise from the node that gave it away. An entity
 * comes with its region. One whose own state is still on its way comes from the node that owes it, and if that node has
 * lost it, from the snapshot in the map, from which its owner would start it too. An entity whose removal is undecided is
 * left out: it would not run again.
 * <p>
 * No entity is older in the cut than when the mark was decided, as long as no node has stopped since.
 *
 * @param height     the mark's
 * @param entities   the entities of the world, by identifier
 * @param leaving    those left out because they are to leave the world
 * @param fromMap    those among the entities that only the map had: their node had lost them
 * @param repeated   identifiers under which two entities that never moved were found, against the rule that one is used
 *                   once. One of the two is among the entities
 * @param incomplete what is missing. If there is anything, the cut is not the world, and is no save
 */
public record WorldCut(long height, Map<String, Saved> entities, Set<String> leaving, Set<String> fromMap,
                       Set<String> repeated, List<Missing> incomplete) {

    /** An entity in the cut: the region that it stands in, its ownership version there and its state. */
    public record Saved(UUID region, long version, EntityState state) {
    }

    /**
     * A region or an entity whose state is in no part.
     *
     * @param region the region; null if it is only that the node writes a part and it is not there
     * @param entity the entity, or null if the whole region is missing
     * @param node   the node that has to have it: its part is not there, or its run has ended and another node has not
     *               taken over from it yet
     */
    public record Missing(UUID region, String entity, Digest node) {
    }

    public WorldCut {
        entities = Collections.unmodifiableMap(new TreeMap<>(entities));
        leaving = Collections.unmodifiableSet(new TreeSet<>(leaving));
        fromMap = Collections.unmodifiableSet(new TreeSet<>(fromMap));
        repeated = Collections.unmodifiableSet(new TreeSet<>(repeated));
        incomplete = List.copyOf(incomplete);
    }

    /** Whether the cut is the whole world. */
    public boolean isComplete() {
        return incomplete.isEmpty();
    }

    /**
     * The nodes whose parts are to be waited for: those that host a region, and those that owe the state of a region or
     * of an entity. The parts of the latter are not always needed, since the state may have come already. A node that has
     * stopped is among them until another has taken over from it.
     */
    public static Set<Digest> writers(OwnershipMaps maps) {
        var writers = new TreeSet<>(OwnershipMap.NODE_ORDER);
        for (var entry : maps.placement().entries()) {
            writers.add(entry.node());
            var wait = maps.placement().hosting(entry.bubble()).orElseThrow().awaited();
            if (wait != null && !wait.held()) {
                writers.add(wait.from());
            }
        }
        maps.ownership().waiting().forEach(id -> writers.add(maps.ownership().awaited(id).orElseThrow().from()));
        return writers;
    }

    /**
     * @param maps  a node's maps at the mark
     * @param parts the parts that there are, at most one of a node
     * @throws IllegalArgumentException a part is from another height than the maps, or a node has two
     */
    public static WorldCut of(OwnershipMaps maps, Collection<Backup> parts) {
        return new Merge(maps, parts).merge();
    }

    private static final class Merge {
        private final OwnershipMaps                maps;
        private final OwnershipMap                 ownership;
        private final Map<Digest, Backup>          parts      = new TreeMap<>(OwnershipMap.NODE_ORDER);
        private final TreeMap<String, Saved>       entities   = new TreeMap<>();
        private final TreeSet<String>              leaving    = new TreeSet<>();
        private final TreeSet<String>              fromMap    = new TreeSet<>();
        private final TreeSet<String>              repeated   = new TreeSet<>();
        private final ArrayList<Missing>           incomplete = new ArrayList<>();
        private final HashSet<UUID>                absent     = new HashSet<>();

        Merge(OwnershipMaps maps, Collection<Backup> parts) {
            this.maps = maps;
            this.ownership = maps.ownership();
            for (var part : parts) {
                if (part.name().height() != maps.height()) {
                    throw new IllegalArgumentException("a part from height " + part.name().height()
                                                       + " for a save at " + maps.height());
                }
                if (this.parts.put(part.node(), part) != null) {
                    throw new IllegalArgumentException("two parts of " + part.node());
                }
            }
        }

        WorldCut merge() {
            for (var entry : maps.placement().entries()) {
                var state = region(entry);
                if (state != null) {
                    state.entities().forEach(e -> take(entry, e));
                }
            }
            ownership.entities().forEach(this::rest);
            return new WorldCut(maps.height(), entities, leaving, fromMap, repeated, incomplete);
        }

        /** The part of that run of the node, or null. */
        private Backup part(Digest node, long run) {
            var part = parts.get(node);
            return part != null && part.run() == run ? part : null;
        }

        private RegionState region(PlacementEntry entry) {
            var region = entry.bubble();
            var hosting = maps.placement().hosting(region).orElseThrow();
            var missing = entry.node();
            var run = hosting.run().run();
            var host = run.isPresent() ? part(entry.node(), run.getAsLong()) : null;
            if (host != null) {
                var had = in(host.regions(), region, hosting.epoch());
                if (had != null) {
                    return had;
                }
                var wait = hosting.awaited();
                if (wait != null) {
                    missing = wait.from();
                    var source = wait.held() ? null : part(wait.from(), wait.run());
                    var given = source == null ? null : in(source.given(), region, wait.epoch());
                    if (given != null) {
                        return given;
                    }
                }
            }
            absent.add(region);
            incomplete.add(new Missing(region, null, missing));
            return null;
        }

        private static RegionState in(List<RegionState> states, UUID region, long epoch) {
            return states.stream()
                         .filter(s -> s.region().equals(region) && s.epoch() == epoch)
                         .findFirst()
                         .orElse(null);
        }

        /** By the rule for a new host of the region: what the map has at another version or elsewhere does not count. */
        private void take(PlacementEntry entry, RegionState.Resident entity) {
            var id = entity.entityId();
            var owned = ownership.owned(id).orElse(null);
            if (owned == null ? entity.version() != 0 || ownership.tombstone(id).isPresent()
                              : owned.version() != entity.version() || !owned.owner().equals(entry.node())) {
                return;
            }
            if (entities.containsKey(id) || leaving.contains(id)) {
                repeated.add(id);
            } else if (entity.removing()) {
                leaving.add(id);
            } else {
                entities.put(id, new Saved(entry.bubble(), entity.version(), entity.state()));
            }
        }

        /** An entity that the map has: if it did not come with a region, its state is on its way, or lost. */
        private void rest(String id, OwnershipMap.Owned owned) {
            if (entities.containsKey(id) || leaving.contains(id) || absent.contains(owned.bubble())) {
                return;
            }
            var wait = owned.awaited();
            if (wait != null) {
                var source = part(wait.from(), wait.run());
                if (source == null) {
                    incomplete.add(new Missing(owned.bubble(), id, wait.from()));
                    return;
                }
                var sent = source.states()
                                 .stream()
                                 .filter(s -> s.entityId().equals(id) && s.version() == wait.version())
                                 .findFirst()
                                 .orElse(null);
                if (sent != null) {
                    if (sent.removed()) {
                        leaving.add(id);
                    } else {
                        entities.put(id, new Saved(owned.bubble(), owned.version(), sent.state()));
                    }
                    return;
                }
            }
            fromMap.add(id);
            entities.put(id, new Saved(owned.bubble(), owned.version(), owned.state()));
        }
    }
}
