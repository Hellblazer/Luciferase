/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

/**
 * Which regions a node gets when it is to have as many as the others, because it has come back after a takeover or is new
 * (RDR-025, "Moving a region").
 */
public final class RegionShares {

    private RegionShares() {
    }

    /**
     * Regions that follow each other on the curve, as many as {@code node} lacks to have an equal share. Of all such
     * stretches it is the one that leaves the others the most alike, so a node that comes back after a takeover gets its
     * former stretch if nothing else has changed. Regions that wait for their state, or whose host is not among
     * {@code members}, stay where they are.
     *
     * @param members the nodes that can have regions, {@code node} among them ({@link Takeovers#receivers})
     * @return the regions with their present hosts and epochs; none if the node has its share
     */
    public static List<PlacementEntry> stretchFor(Digest node, OwnershipMaps maps, Collection<Digest> members) {
        var all = new HashSet<>(members);
        if (!all.contains(node)) {
            return List.of();
        }
        var placement = maps.placement();
        var load = new HashMap<Digest, Integer>();
        all.forEach(m -> load.put(m, 0));
        placement.entries().forEach(e -> load.computeIfPresent(e.node(), (n, l) -> l + 1));
        var others = placement.entries()
                              .stream()
                              .filter(e -> !e.node().equals(node) && all.contains(e.node())
                                           && placement.hosting(e.bubble()).orElseThrow().awaited() == null)
                              .sorted(Comparator.comparing((PlacementEntry e) -> Takeovers.onCurve(e.cell()))
                                                .thenComparing(PlacementEntry::bubble))
                              .toList();
        int lacks = Math.min(placement.entries().size() / all.size() - load.get(node), others.size());
        if (lacks <= 0) {
            return List.of();
        }
        long squares = 0;
        for (int i = 0; i < lacks; i++) {
            squares += added(load, others.get(i).node(), -1);
        }
        long least = squares;
        int from = 0;
        for (int i = 1; i + lacks <= others.size(); i++) {
            squares += added(load, others.get(i - 1).node(), 1) + added(load, others.get(i + lacks - 1).node(), -1);
            if (squares < least) {
                least = squares;
                from = i;
            }
        }
        return others.subList(from, from + lacks);
    }

    /** Changes the load of one node by one, and returns by how much that changes the sum of the squares. */
    private static long added(HashMap<Digest, Integer> load, Digest node, int by) {
        long was = load.get(node);
        load.put(node, (int) was + by);
        return 2 * was * by + 1;
    }
}
