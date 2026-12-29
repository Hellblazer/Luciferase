/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Takes every block of a {@link World} for a save mark: each node writes its part when it has applied the block, and once
 * the parts are there the {@link WorldCut} has to be the world. What the world was comes from the test's own record: how
 * long each entity had run when the block was decided, which removals nodes asked for, and which entities went with a node
 * that stopped.
 * <p>
 * A node that stops or is given a checkpoint may take its entities back to an earlier state, and it writes no part for the
 * blocks it does not apply in an open run. So blocks around a stop give no complete cut, and an entity that went back
 * after the mark is not asked how old it is.
 */
final class SaveCheck {

    private final World                                world;
    private final TreeMap<Long, Map<Digest, Backup>>   parts   = new TreeMap<>();
    /** The ages that the entities had when the block of that height was decided, without those that may go back. */
    private final Map<Long, Map<String, Double>>       agesAt  = new HashMap<>();
    /** The height of the log when the entity was last allowed to go back. */
    private final Map<String, Long>                    backAt  = new HashMap<>();
    private final Set<String>                          asked   = new HashSet<>();
    private final Map<String, Long>                    removed = new HashMap<>();
    private       long                                 noted;

    long complete;
    long entities;
    /** Entities that a node had given away and whose new owner did not have them yet. */
    long onTheirWay;
    long fromMap;
    long leaving;
    long regionsOnTheirWay;
    long ages;
    /** Cuts put together with one part missing, that said so, and that did not need it. */
    long toldOfAMissingPart;
    long neededNoPart;

    SaveCheck(World world) {
        this.world = world;
    }

    /** To be called before the ages, or what may go back, change. */
    void note(Map<String, Double> ages, Set<String> goBack) {
        while (noted < world.log.height()) {
            var now = new HashMap<>(ages);
            now.keySet().removeAll(goBack);
            agesAt.put(++noted, now);
        }
    }

    void mayGoBack(Collection<String> entityIds) {
        entityIds.forEach(id -> backAt.put(id, (long) world.log.height()));
    }

    /** The world has been asked to let the entity go. */
    void asked(String entityId) {
        asked.add(entityId);
    }

    /** The node has carried out the effects of the block at its height. */
    void applied(TestNode node, ApplyResult result) {
        long height = node.maps.height();
        result.removed().forEach(r -> removed.putIfAbsent(r.entityId(), height));
        if (!node.outbox.isOpen(node.self, node.maps)) {
            return;
        }
        var there = parts.computeIfAbsent(height, h -> new HashMap<>());
        assertNull(there.put(node.self, node.part()), () -> "two parts of " + node + " at " + height);
        var writers = WorldCut.writers(node.maps);
        if (there.keySet().containsAll(writers)) {
            check(node.maps, there, writers);
            parts.remove(height);
        }
    }

    private void check(OwnershipMaps maps, Map<Digest, Backup> there, Set<Digest> writers) {
        var cut = WorldCut.of(maps, there.values());
        if (!cut.isComplete()) {
            // All parts are there, so it waits for a run that has ended.
            assertTrue(cut.incomplete().stream().allMatch(m -> hasEnded(maps, m)), () -> "missing " + cut.incomplete());
            return;
        }
        complete++;
        entities += cut.entities().size();
        leaving += cut.leaving().size();
        for (var id : maps.ownership().entities().keySet()) {
            assertTrue(cut.entities().containsKey(id) || cut.leaving().contains(id), () -> "without " + id + at(cut));
        }
        cut.repeated().forEach(id -> assertTrue(world.repeated(id), () -> "twice " + id + at(cut)));
        cut.leaving().forEach(id -> assertTrue(asked.contains(id), () -> "nobody removed " + id + at(cut)));
        cut.entities().keySet().forEach(id -> assertTrue(
        world.repeated(id) || removed.getOrDefault(id, Long.MAX_VALUE) > cut.height(),
        () -> id + " was removed" + at(cut)));
        cut.fromMap().forEach(id -> assertTrue(backAt.containsKey(id) || world.repeated(id),
                                               () -> "nobody lost " + id + at(cut)));
        fromMap += cut.fromMap().size();
        count(maps, there);
        agesAt.getOrDefault(cut.height(), Map.of()).forEach((id, age) -> {
            if (world.repeated(id) || backAt.getOrDefault(id, -1L) >= cut.height()) {
                return;
            }
            var saved = cut.entities().get(id);
            if (saved == null) {
                assertTrue(asked.contains(id) || world.goneWithARun.contains(id), () -> "lost " + id + at(cut));
                return;
            }
            assertTrue(saved.state().position().y >= age,
                       () -> id + " had run " + age + " and is saved at " + saved.state().position().y + at(cut));
            ages++;
        });
        for (var writer : writers) {
            var fewer = new HashMap<>(there);
            fewer.remove(writer);
            var less = WorldCut.of(maps, fewer.values());
            if (less.isComplete()) {
                assertEquals(cut.entities().keySet(), less.entities().keySet(), () -> "not told of a part" + at(cut));
                neededNoPart++;
            } else {
                toldOfAMissingPart++;
            }
        }
    }

    private void count(OwnershipMaps maps, Map<Digest, Backup> there) {
        for (var id : maps.ownership().waiting()) {
            var owner = maps.ownership().owned(id).orElseThrow().owner();
            if (there.containsKey(owner) && there.get(owner).regions().stream().flatMap(r -> r.entities().stream())
                                                 .noneMatch(e -> e.entityId().equals(id))) {
                onTheirWay++;
            }
        }
        for (var region : maps.placement().entries()) {
            var hosting = maps.placement().hosting(region.bubble()).orElseThrow();
            if (there.get(region.node()).region(region.bubble(), hosting.epoch()).isEmpty()) {
                regionsOnTheirWay++;
            }
        }
    }

    private static boolean hasEnded(OwnershipMaps maps, WorldCut.Missing missing) {
        var region = maps.placement().hosting(missing.region()).orElseThrow();
        var wait = missing.entity() == null ? region.awaited() : null;
        var run = missing.entity() != null ? maps.ownership().awaited(missing.entity()).orElseThrow().run()
                  : wait != null && wait.from().equals(missing.node()) ? wait.run() : region.run().run().orElseThrow();
        return maps.ownership().isClosed(missing.node(), run);
    }

    private static String at(WorldCut cut) {
        return " in the cut at " + cut.height();
    }

    /** Adds what was seen to the totals of a search. */
    void addTo(Map<String, Long> totals) {
        Map.of("complete", complete, "entities", entities, "onTheirWay", onTheirWay, "regionsOnTheirWay",
               regionsOnTheirWay, "fromMap", fromMap, "leaving", leaving, "ages", ages, "toldOfAMissingPart",
               toldOfAMissingPart, "neededNoPart", neededNoPart).forEach((what, n) -> totals.merge(what, n, Long::sum));
    }
}
