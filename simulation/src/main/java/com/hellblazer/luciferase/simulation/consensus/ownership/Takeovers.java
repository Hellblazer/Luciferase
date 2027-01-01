/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.geometry.MortonCurve;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Which closed runs a node is to take over, and what it says to do so (RDR-025, "When a machine dies"). It is due as long
 * as the maps name the run: regions are recorded for it, or it owes a state. That a run held no entity makes no difference,
 * because the entities that have crossed into its regions stand still until these have a new host.
 * <p>
 * A member that finds a run {@link #due} asks the others for their newest backup of it, waits a while for the answers and
 * passes {@link #of} to {@link SubmitRule}. In a direct world there is nothing to ask before that: {@link #of} takes the
 * backup from the maps. Two takeovers of one run do no harm: the log skips the second. A run of which only stopped
 * regions are left is not due.
 */
public final class Takeovers {

    /** A closed run whose regions or debts are still in the maps. */
    public record Due(Digest node, long run) {
    }

    private Takeovers() {
    }

    /**
     * The closed runs that {@code self} is to take over, in order. A node that has come back sees to its own earlier runs.
     * Those of an evicted node are led by the member whose entry evicted it, and if that one has been evicted too, by
     * whoever leads its takeover.
     */
    public static List<Due> due(Digest self, OwnershipMaps maps) {
        var due = new ArrayList<Due>();
        maps.ownership().nodes().forEach((node, state) -> {
            var runs = new TreeSet<>(state.closed());
            if (state.evictedBy() != null) {
                runs.add(state.run());
            }
            runs.removeIf(run -> !isDue(maps, node, run));
            if (!runs.isEmpty() && leader(node, maps).filter(self::equals).isPresent()) {
                runs.forEach(run -> due.add(new Due(node, run)));
            }
        });
        return due;
    }

    static boolean isDue(OwnershipMaps maps, Digest node, long run) {
        return !maps.placement().hostedBy(node, run).isEmpty() || !maps.owedBy(node, run).isEmpty()
               || maps.placement()
                      .awaitedFrom(node, run)
                      .stream()
                      .anyMatch(r -> !maps.placement().hosting(r).orElseThrow().awaited().held());
    }

    private static Optional<Digest> leader(Digest node, OwnershipMaps maps) {
        var seen = new HashSet<Digest>();
        for (var at = node; seen.add(at); ) {
            var by = maps.ownership().node(at).orElseThrow().evictedBy();
            if (by == null) {
                return Optional.of(at);
            }
            at = by;
        }
        // Each was evicted by another of them: the first member that is there.
        return receivers(maps, null).stream().findFirst();
    }

    /**
     * The nodes that can get regions: their run is open, they are no padding members and, if {@code view} is given, they
     * are in it.
     */
    public static List<Digest> receivers(OwnershipMaps maps, Set<Digest> view) {
        return maps.ownership()
                   .nodes()
                   .entrySet()
                   .stream()
                   .filter(n -> n.getValue().evictedBy() == null && !n.getValue().padding())
                   .map(Map.Entry::getKey)
                   .filter(n -> view == null || view.contains(n))
                   .toList();
    }

    /**
     * The takeover of {@code due}. In a direct world it names the backup that the maps confirm for the run, if they
     * confirm one, and nothing else of any backup: each region is started from the base that the maps keep for it, which
     * its new host fetches by name.
     *
     * @param backup  the newest backup of that run that any member has, or null if none has one. One that is older than the
     *                last that the run called confirmed counts as none
     * @param targets the nodes that share the regions, at least one: the node itself, if it has come back
     */
    public static Takeover of(Due due, OwnershipMaps maps, Backup backup, Collection<Digest> targets) {
        var node = due.node();
        long run = due.run();
        var placement = maps.placement();
        var ownership = maps.ownership();
        if (backup != null && !(backup.node().equals(node) && backup.run() == run)) {
            throw new IllegalArgumentException("a backup of another run: " + backup.node() + " " + backup.run());
        }
        var newest = backup;
        if (backup != null && ownership.confirmed(node, run).filter(c -> c.tick() > backup.name().tick()).isPresent()) {
            newest = null;
        }
        var lost = placement.hostedBy(node, run);
        var shares = share(lost, maps, targets);
        if (maps.kind() == WorldKind.DIRECT) {
            return new Takeover(node, run, ownership.confirmed(node, run).orElse(null),
                                lost.stream().map(r -> new Takeover.Taken(r, shares.get(r), false)).toList(), List.of(),
                                List.of());
        }
        var arrived = new HashSet<UUID>();
        var corrections = new ArrayList<Correction>();
        var states = new ArrayList<Takeover.Owed>();
        if (newest != null) {
            for (var region : newest.regions()) {
                if (!lost.contains(region.region())
                    || placement.hosting(region.region()).orElseThrow().epoch() != region.epoch()) {
                    continue; // the run had given it away, or got it back since
                }
                arrived.add(region.region());
                for (var entity : region.entities()) {
                    var entry = ownership.owned(entity.entityId()).orElse(null);
                    if (entry != null && entry.owner().equals(node) && entry.version() == entity.version()
                        && lost.contains(entry.bubble())
                        && (entry.awaited() != null || !entry.bubble().equals(region.region()))) {
                        corrections.add(new Correction(entity.entityId(), entity.version(), region.region()));
                    }
                }
            }
            for (var state : newest.states()) {
                var wait = ownership.awaited(state.entityId()).orElse(null);
                if (wait != null && wait.from().equals(node) && wait.run() == run && wait.version() == state.version()
                    && !state.removed()) {
                    states.add(new Takeover.Owed(state.entityId(), state.version(), state.state()));
                }
            }
        }
        return new Takeover(node, run, newest == null ? null : newest.name(),
                            lost.stream()
                                .map(r -> new Takeover.Taken(r, shares.get(r), arrived.contains(r)))
                                .toList(), corrections, states);
    }

    /**
     * One piece of the stretch for each target, the longest for the one that hosts the fewest regions (choice 22). The
     * pieces are cut so that all targets come as close to the same number of regions as they can.
     */
    public static Map<UUID, Digest> share(List<UUID> regions, OwnershipMaps maps, Collection<Digest> targets) {
        if (targets.isEmpty()) {
            throw new IllegalArgumentException("no node to give the regions to");
        }
        var placement = maps.placement();
        var stretch = regions.stream()
                             .sorted(Comparator.comparing((UUID r) -> onCurve(placement.get(r).orElseThrow().cell()))
                                               .thenComparing(Comparator.naturalOrder()))
                             .toList();
        var given = new HashSet<>(regions);
        var load = new HashMap<Digest, Integer>();
        targets.forEach(t -> load.put(t, 0));
        placement.entries()
                 .stream()
                 .filter(e -> !given.contains(e.bubble())
                              && !placement.hosting(e.bubble()).orElseThrow().isStopped())
                 .forEach(e -> load.computeIfPresent(e.node(), (n, l) -> l + 1));
        var piece = new TreeMap<Digest, Integer>(OwnershipMap.NODE_ORDER);
        load.keySet().forEach(t -> piece.put(t, 0));
        for (int i = 0; i < stretch.size(); i++) {
            var least = piece.keySet()
                             .stream()
                             .min(Comparator.<Digest>comparingInt(t -> load.get(t) + piece.get(t))
                                            .thenComparing(OwnershipMap.NODE_ORDER))
                             .orElseThrow();
            piece.merge(least, 1, Integer::sum);
        }
        var shares = new HashMap<UUID, Digest>();
        int next = 0;
        for (var entry : piece.entrySet()) {
            for (int i = 0; i < entry.getValue(); i++) {
                shares.put(stretch.get(next++), entry.getKey());
            }
        }
        return shares;
    }

    /** Where the cell begins on the space-filling curve. The keys of different levels do not compare so by themselves. */
    static BigInteger onCurve(TetreeKey<?> cell) {
        var word = BigInteger.ONE.shiftLeft(64);
        var bits = new BigInteger(Long.toUnsignedString(cell.getHighBits())).multiply(word)
                                                                           .add(new BigInteger(Long.toUnsignedString(
                                                                           cell.getLowBits())));
        return bits.shiftLeft(6 * (MortonCurve.MAX_REFINEMENT_LEVEL - cell.getLevel()));
    }
}
