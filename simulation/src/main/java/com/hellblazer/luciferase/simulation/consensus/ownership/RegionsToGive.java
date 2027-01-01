/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * The regions that a node has been asked to give to others, from the request until the log has given them (RDR-025,
 * "Moving a region"). The model is {@code formal/ownership/RegionTakeover.tla}.
 * <p>
 * From the request on the border of such a region is closed: an entity crosses it through the log, also from and to
 * another region of this node. Once a backup taken since then is confirmed the region is <em>leaving</em>: no further
 * move takes an entity out of it, and as soon as nothing about its entities is undecided or awaited, the node proposes to
 * give it away. Each region goes as soon as it can, so those asked for together may go in several batches.
 * <p>
 * A request is given up, and the border opened again, if the receiver leaves the view or its run ends.
 * <p>
 * It belongs to the thread that decides, like the {@link Outbox}, and to one run of the node.
 */
public final class RegionsToGive {

    /** @param since the tick after which the border has been closed */
    private record Asked(Digest target, long epoch, long since) {
    }

    /**
     * What {@link SubmitRule} takes of it.
     *
     * @param closed the regions whose border is closed
     * @param move   what to propose now, or null
     */
    public record Now(Set<UUID> closed, RegionMove move) {
        public static final Now NOTHING = new Now(Set.of(), null);

        public Now {
            closed = Set.copyOf(closed);
        }
    }

    private final Digest                 self;
    private final TreeMap<UUID, Asked>   asked   = new TreeMap<>();
    private final Set<UUID>              leaving = new HashSet<>();

    public RegionsToGive(Digest self) {
        this.self = Objects.requireNonNull(self, "self");
    }

    /**
     * The node is to give the region to {@code target}. A region that it has been asked for already goes where it was to
     * go first.
     *
     * @param epoch at which the node hosts it
     * @param tick  the node's, of which the step is over
     * @param view  the members of the present view
     * @return whether it will, as things are: it hosts the region at that epoch, and the target can have it. Never in a
     *         direct world, whose log refuses a move of a region: the border would close and stay closed
     */
    public boolean ask(UUID region, long epoch, Digest target, OwnershipMaps maps, long run, long tick,
                       Collection<Digest> view) {
        if (maps.kind() == WorldKind.DIRECT || target.equals(self) || !hosts(region, epoch, maps, run)
            || !Takeovers.receivers(maps, Set.copyOf(view)).contains(target)) {
            return false;
        }
        asked.putIfAbsent(region, new Asked(target, epoch, tick));
        return asked.get(region).target().equals(target);
    }

    private boolean hosts(UUID region, long epoch, OwnershipMaps maps, long run) {
        var placement = maps.placement();
        return placement.get(region).filter(e -> e.node().equals(self)).isPresent()
               && placement.hosting(region).filter(h -> h.isOf(run) && h.epoch() == epoch).isPresent();
    }

    /** The regions whose border is closed. */
    public Set<UUID> closed() {
        return Collections.unmodifiableSet(asked.keySet());
    }

    /** Whether an entity goes from the one region to the other, both of this node, without the log. */
    public boolean isFree(UUID from, UUID to) {
        return from.equals(to) || !asked.containsKey(from) && !asked.containsKey(to);
    }

    /** Whether no move of an entity in this region is to be proposed now: the region is about to go, and the entity with it. */
    public boolean isLeaving(UUID region) {
        return leaving.contains(region);
    }

    /** The node's run is over, and its regions go to others anyway. */
    public void clear() {
        asked.clear();
        leaving.clear();
    }

    /**
     * What to do now.
     *
     * @param cells     for each entity that the node holds the cell of the region that holds it, as in
     *                  {@link SubmitRule.Inputs#cells}
     * @param confirmed as in {@link SubmitRule.Inputs#confirmed}
     * @param view      the members of the present view
     */
    public Now next(OwnershipMaps maps, Outbox outbox, RegionStates regions, Map<String, TetreeKey<?>> cells,
                    SubmitRule.Confirmed confirmed, Set<Digest> view) {
        if (asked.isEmpty()) {
            return Now.NOTHING;
        }
        var undecided = new HashSet<UUID>();
        outbox.undecided()
              .stream()
              .filter(b -> b.regions().move() != null && !maps.ownership().isApplied(b.id()))
              .forEach(b -> b.regions().move().regions().forEach(g -> undecided.add(g.region())));
        var targets = Set.copyOf(Takeovers.receivers(maps, view));
        // The border stays closed for as long as the log may still give the region away.
        asked.entrySet()
             .removeIf(e -> !hosts(e.getKey(), e.getValue().epoch(), maps, outbox.run())
                            || !undecided.contains(e.getKey()) && !targets.contains(e.getValue().target()));
        leaving.clear();
        asked.forEach((region, ask) -> {
            if (undecided.contains(region) || isSafe(region, ask, confirmed)) {
                leaving.add(region);
            }
        });
        return new Now(asked.keySet(), undecided.isEmpty() ? move(maps, outbox, regions, cells) : null);
    }

    private static boolean isSafe(UUID region, Asked ask, SubmitRule.Confirmed confirmed) {
        return confirmed == null || confirmed.name() != null && confirmed.name().tick() > ask.since()
                                    && Long.valueOf(ask.epoch()).equals(confirmed.regions().get(region));
    }

    /** One batch gives regions to one node: to that of the first region that can go, with all the others that can. */
    private RegionMove move(OwnershipMaps maps, Outbox outbox, RegionStates regions, Map<String, TetreeKey<?>> cells) {
        var ready = new HashSet<UUID>();
        for (var region : leaving) {
            var hosting = maps.placement().hosting(region).orElseThrow();
            if (hosting.awaited() == null && regions.has(region, hosting)) {
                ready.add(region);
            }
        }
        if (ready.isEmpty()) {
            return null;
        }
        var ownership = maps.ownership();
        // One whose state has come and is not yet recorded counts as well: the map still names its former node.
        for (var id : ownership.waiting()) {
            var entry = ownership.owned(id).orElseThrow();
            if (entry.owner().equals(self)) {
                ready.remove(entry.bubble());
                ready.remove(region(id, maps, cells));
            }
        }
        var astray = new ArrayList<Correction>();
        cells.forEach((id, cell) -> {
            var here = region(id, maps, cells);
            var entry = ownership.owned(id).filter(e -> e.owner().equals(self)).orElse(null);
            var there = entry == null ? here : entry.bubble();
            var version = ownership.version(id);
            if (outbox.moves(id, version, maps) || outbox.freezes(id, version, maps)) {
                ready.remove(here);
                ready.remove(there);
            } else if (here != null && !here.equals(there)) {
                astray.add(new Correction(id, version, here));
            }
        });
        if (ready.isEmpty()) {
            return null;
        }
        var target = asked.get(Collections.min(ready)).target();
        ready.removeIf(r -> !asked.get(r).target().equals(target));
        var corrections = astray.stream()
                                .filter(c -> ready.contains(c.region())
                                             || ready.contains(ownership.owned(c.entityId()).orElseThrow().bubble()))
                                .toList();
        List<RegionMove.Given> given = ready.stream()
                                            .sorted()
                                            .map(r -> new RegionMove.Given(r, asked.get(r).epoch()))
                                            .toList();
        return new RegionMove(target, given, corrections);
    }

    private static UUID region(String entityId, OwnershipMaps maps, Map<String, TetreeKey<?>> cells) {
        var cell = cells.get(entityId);
        return cell == null ? null : maps.placement().covering(cell).map(PlacementEntry::bubble).orElse(null);
    }

    @Override
    public String toString() {
        return "RegionsToGive[asked=" + asked + ", leaving=" + leaving + "]";
    }
}
