/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * The search of one node of a direct world for the backups that the regions it has taken over wait for, and its request
 * to stop a region whose backup counts as lost (RDR-027, "Missing confirmed copy"). The caller asks the other nodes and
 * submits the request; this class sends nothing and knows no time.
 * <p>
 * A copy counts as lost when every run in which a keeper confirmed the backup is over, every other node with an open run
 * has said in that run that it has none, and the node has none itself. The log checks the same of a {@link RegionStop}
 * but for the last, which only the node knows.
 * <p>
 * <b>One request, and its answer.</b> From the request until the node has read what the log decided, it does not restore
 * the region ({@link #asked}), so that no region runs that the log may stop. The same request is handed out until then,
 * so that one that got lost on the way is made up for, and the caller submits it until the log has answered, also when
 * the node has got the backup in the meantime: the log may still take the one that is on its way. It may be submitted again only in the same batch
 * ({@link BatchId}), which the log decides once. In a new batch a request that the log has refused could be taken later,
 * when a keeper's or a silent node's run is over, after this node has read the refusal, restored the region and started
 * it: the log would then stop a region that runs. Once it is decided, either way, all have to be asked again.
 * <p>
 * Not thread-safe.
 */
public final class RegionRecovery {

    private final Digest                               self;
    private final Predicate<UUID>                      hasLists;
    /** By backup: the nodes that have said that they have no copy, each with its run then. */
    private final Map<BaseName, TreeMap<Digest, Long>> without = new HashMap<>();
    /** The requests whose decision the node has not read, by region. */
    private final TreeMap<UUID, RegionStop>            asked   = new TreeMap<>();
    private       long                                 run;

    /**
     * @param self     the node's member digest
     * @param hasLists whether the crossing logic has the region's lists ({@link RegionHandovers}): such a region is
     *                 never asked for
     */
    public RegionRecovery(Digest self, Predicate<UUID> hasLists) {
        this.self = Objects.requireNonNull(self, "self");
        this.hasLists = Objects.requireNonNull(hasLists, "hasLists");
    }

    /**
     * The backups that the regions here still wait to be restored from, each with the keepers that had it. A backup that
     * the node has fetched and not restored from is among them.
     */
    public Map<BaseName, Keepers> wanted(OwnershipMaps maps, long run) {
        var wanted = new LinkedHashMap<BaseName, Keepers>();
        for (var region : maps.placement().hostedBy(self, run)) {
            var wait = waitOf(region, maps);
            if (wait != null && !hasLists.test(region)) {
                wanted.put(new BaseName(wait.from(), wait.run(), wait.backup()), wait.keepers());
            }
        }
        return wanted;
    }

    /** The node, in this run of its, has said that it has no copy of that backup. */
    public void hasNoCopy(BaseName base, Digest node, long run) {
        without.computeIfAbsent(base, b -> new TreeMap<>(OwnershipMap.NODE_ORDER)).put(node, run);
    }

    /**
     * The request to stop a region of this node's whose backup counts as lost, to be submitted; empty if there is none to
     * make. While the log's decision of one is not read, that one is returned again: the same request, which may be
     * submitted again only in the batch that it went in before (see the class).
     *
     * @param run   the node's run
     * @param holds whether the node has that backup itself, as a keeper or fetched
     */
    public Optional<RegionStop> askToStop(UUID region, OwnershipMaps maps, long run, Predicate<BaseName> holds) {
        var pending = asked.get(region);
        if (pending != null) {
            return Optional.of(pending);
        }
        var wait = waitOf(region, maps);
        if (wait == null || hasLists.test(region) || !maps.placement().hostedBy(self, run).contains(region)) {
            return Optional.empty();
        }
        var base = new BaseName(wait.from(), wait.run(), wait.backup());
        var ownership = maps.ownership();
        var answered = without.getOrDefault(base, new TreeMap<>(OwnershipMap.NODE_ORDER));
        if (holds.test(base)
            || wait.keepers().runs().entrySet().stream().anyMatch(k -> ownership.isCurrent(k.getKey(), k.getValue()))
            || !ownership.nodes()
                         .entrySet()
                         .stream()
                         .filter(n -> !n.getKey().equals(self) && ownership.isCurrent(n.getKey(), n.getValue().run()))
                         .allMatch(n -> Long.valueOf(n.getValue().run()).equals(answered.get(n.getKey())))) {
            return Optional.empty();
        }
        var stop = new RegionStop(region, maps.placement().hosting(region).orElseThrow().epoch(), base, answered);
        asked.put(region, stop);
        return Optional.of(stop);
    }

    /** The regions whose stop the node has asked for and has not read the decision of. */
    public Set<UUID> asked() {
        return Set.copyOf(asked.keySet());
    }

    /**
     * The node applied a batch, or took a checkpoint. A request that the log refused is over, and what was said of its
     * backup with it; so is one whose region is no longer as it was then, above all one that the log took: an operator may
     * start the region again on this same node. The end of the node's run ends all.
     * <p>
     * A refusal that is only in a checkpoint would not be seen here, and the request would stay open. That cannot happen
     * today, since Delos gives a checkpoint only to a node without state.
     *
     * @param result what came of the batch
     * @param maps   the node's, with the batch applied
     * @param run    the node's run
     */
    public void applied(ApplyResult result, OwnershipMaps maps, long run) {
        if (run != this.run) {
            without.clear(); // and what was asked goes below: no region of another run is among this one's
            this.run = run;
        }
        for (var skipped : result.regionsSkipped()) {
            if (skipped.what() instanceof RegionStop stop && stop.equals(asked.get(stop.region()))) {
                asked.remove(stop.region());
                without.remove(stop.base());
            }
        }
        // One that is stopped, or has gone to another node, is not among the regions of this run.
        // What was said is over with it: after a restart another node may have the copy, or the operator has brought one.
        asked.values().removeIf(stop -> {
            var over = !maps.placement().hostedBy(self, run).contains(stop.region())
                       || maps.placement().hosting(stop.region()).orElseThrow().epoch() != stop.epoch();
            if (over) {
                without.remove(stop.base());
            }
            return over;
        });
        without.keySet().removeIf(base -> !maps.names(base.node(), base.run()));
    }

    /** The region's wait for a kept backup, or null. A stopped region waits for none. */
    private static Hosting.Wait waitOf(UUID region, OwnershipMaps maps) {
        var wait = maps.placement().hosting(region).map(Hosting::awaited).orElse(null);
        return wait == null || !wait.held() ? null : wait;
    }
}
