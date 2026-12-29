/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.simulation.consensus.ownership.EntityState;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipMaps;
import com.hellblazer.luciferase.simulation.consensus.ownership.SavePart;
import com.hellblazer.luciferase.simulation.consensus.ownership.SaveTimes;
import com.hellblazer.luciferase.simulation.consensus.ownership.SavedWorld;
import com.hellblazer.luciferase.simulation.persistence.ClusterSaveFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static com.hellblazer.luciferase.simulation.consensus.choam.WalkerCluster.steps;
import static com.hellblazer.luciferase.simulation.consensus.choam.WalkerCluster.walk;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Nodes save the world, stop it and begin another cluster from the save (RDR-025, "Saving a world"), on the hand-driven
 * log of {@link WalkerCluster}. {@link ClusterRestartTest} does it with CHOAM.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class WorldSaveOnNodesTest {

    private static final int ENTITIES = 120;

    @TempDir
    private Path saves;

    @ParameterizedTest
    @CsvSource({ "4, 4", "4, 7", "5, 4" })
    void aStoppedWorldGoesOnInANewClusterFromWhereItStood(int nodes, int then) throws Exception {
        var old = running(nodes);
        old.node(old.ids.get(1)).standStill();
        old.until("not all stand", () -> old.all(OwnershipNode::standing));
        var stood = states(old);
        for (int i = 0; i < 20; i++) {
            old.round();
        }
        assertEquals(stood, states(old), "an entity ran after the last save");
        assertEquals(Set.of(), old.runs());

        var save = save(old.parts, nodes);
        assertTrue(old.parts.stream().allMatch(SavePart::last));
        assertEquals(old.firstRun.keySet(), save.entities().keySet());
        save.entities().forEach((id, saved) -> assertTrue(stood.get(id).contains(saved.state()), id));

        var loaded = new WalkerCluster("new", then, save, null, 2);
        loaded.until("not all run", () -> loaded.firstRun.size() == ENTITIES);
        assertGoesOnFrom(save, loaded);
        assertTrue(loaded.ids.stream().allMatch(id -> loaded.tickOf(id) >= save.tick()));
        // and it is a world like any other
        loaded.until("nothing crosses", () -> loaded.crossed() >= 20);
        assertEquals(save.entities().keySet(), loaded.runs());
    }

    /** With so many nodes the space has a finer division, so that the save knows none of the regions. */
    @ParameterizedTest
    @CsvSource({ "4, 25", "25, 4" })
    void theRegionsNeedNotBeThoseOfTheSave(int nodes, int then) throws Exception {
        var old = running(nodes);
        old.node(old.ids.getFirst()).standStill();
        old.until("not all stand", () -> old.all(OwnershipNode::standing));
        var save = save(old.parts, nodes);

        var loaded = new WalkerCluster("new", then, save, null, 2);
        assertNotEquals(old.space.cellEdge(), loaded.space.cellEdge(), "precondition");
        loaded.until("not filled", () -> loaded.held().size() == ENTITIES);
        assertEquals(List.of(), loaded.misplaced(), "a node has an entity that is in the region of another");
        loaded.until("not all run", () -> loaded.firstRun.size() == ENTITIES);
        assertGoesOnFrom(save, loaded);
    }

    /** With batches that wait, nodes that die and messages on their way when the marks are decided. */
    @Test
    void nothingIsLostWheneverTheWorldIsStopped() throws Exception {
        for (int seed = 0; seed < 25; seed++) {
            var random = new Random(seed);
            int nodes = 4 + random.nextInt(3);
            var old = new WalkerCluster("old", nodes, null, null, seed);
            old.until("not open", () -> old.all(OwnershipNode::open));
            old.populate(ENTITIES);
            old.until("nothing crosses", () -> old.firstRun.size() == ENTITIES && old.crossed() >= 10);
            boolean dies = nodes > 4 && random.nextBoolean();
            if (dies) {
                old.until("no backups", () -> old.clock.currentTimeMillis() % 10_000 == 0);
                old.stop(old.ids.get(random.nextInt(nodes)));
            }
            for (int i = random.nextInt(dies ? 200 : 20); i >= 0; i--) {
                old.tick();
                old.apply(random.nextInt(old.waiting() + 1));
            }
            var asked = old.nodes().iterator().next();
            asked.standStill();
            while (!old.all(OwnershipNode::standing)) {
                old.tick();
                old.apply(random.nextInt(old.waiting() + 1));
            }
            var name = "seed " + seed;
            if (dies && old.parts.size() < nodes) {
                // it may come before the others have taken over from the dead node: then it is no save, and says so
                var folder = saves.resolve(name);
                for (var part : old.parts) {
                    folder = ClusterSaveFiles.write(saves.resolve(name), part, WalkerCluster.settings(), 1);
                }
                if (!ClusterSaveFiles.complete(folder).isEmpty()) {
                    asked.goOnAgain();
                    old.until(name + ": not taken over", () -> old.runs().size() == ENTITIES);
                    old.parts.clear();
                    asked.standStill();
                    old.until(name + ": not all stand", () -> old.all(OwnershipNode::standing));
                }
            }
            var save = save(old.parts, old.running().size());
            assertEquals(old.firstRun.keySet(), save.entities().keySet(), name);

            var loaded = new WalkerCluster("new", 4 + random.nextInt(4), save, null, seed);
            loaded.until(name + ": not all run", () -> loaded.firstRun.size() == ENTITIES);
            assertGoesOnFrom(save, loaded);
        }
    }

    /** The mark is decided at every stage of the move of all regions of a node: asked, closed, given, arrived. */
    @Test
    void nothingIsLostWhileRegionsAreOnTheirWay() throws Exception {
        int onTheirWay = 0;
        for (int batches = 0; batches < 40; batches += 2) {
            var old = running(5);
            var emptied = old.ids.get(2);
            assertFalse(old.node(emptied).empty().isEmpty());
            for (int i = 0; i < batches; i++) {
                old.tick();
                old.apply(Math.min(1, old.waiting()));
            }
            old.node(old.ids.getFirst()).standStill();
            while (!old.all(OwnershipNode::standing)) {
                old.tick();
                old.apply(Math.min(1, old.waiting()));
            }
            var maps = OwnershipMaps.restore(old.parts.getFirst().maps().toByteArray(), old.parts.getFirst().height());
            if (maps.placement()
                    .entries()
                    .stream()
                    .anyMatch(e -> maps.placement().hosting(e.bubble()).orElseThrow().awaited() != null)) {
                onTheirWay++;
            }
            var save = save(old.parts, 5);
            assertEquals(old.firstRun.keySet(), save.entities().keySet());
            var loaded = new WalkerCluster("new", 4, save, null, 2);
            loaded.until("not all run", () -> loaded.firstRun.size() == ENTITIES);
            assertGoesOnFrom(save, loaded);
        }
        assertTrue(onTheirWay > 0, "no region was on its way at a mark");
    }

    @Test
    void aWorldIsSavedWhileItRuns() throws Exception {
        var world = running(4);
        var before = progress(world);
        world.node(world.ids.get(2)).save();
        world.until("not all have saved", () -> world.parts.size() == 4);
        var after = progress(world);
        var save = save(world.parts, 4);

        assertFalse(world.parts.stream().anyMatch(SavePart::last));
        assertEquals(world.firstRun.keySet(), save.entities().keySet());
        save.entities().forEach((id, saved) -> {
            assertTrue(before.get(id) <= steps(saved.state()), () -> id + " is older than the mark");
            assertTrue(steps(saved.state()) <= after.get(id), () -> id + " is later than the save");
        });
        world.until("it does not go on", () -> progress(world).entrySet()
                                                           .stream()
                                                           .allMatch(e -> e.getValue() > after.get(e.getKey())));
        assertEquals(4, world.parts.size(), "asked once, saved once");

        var loaded = new WalkerCluster("new", 5, save, null, 2);
        loaded.until("not all run", () -> loaded.firstRun.size() == ENTITIES);
        assertGoesOnFrom(save, loaded);
    }

    @Test
    void aWorldThatStoodStillCanBeSetGoingAgain() throws Exception {
        var world = running(4);
        world.node(world.ids.getFirst()).standStill();
        world.until("not all stand", () -> world.all(OwnershipNode::standing));
        var stood = progress(world);

        world.node(world.ids.getLast()).goOnAgain();
        world.until("not all go on", () -> progress(world).entrySet()
                                                       .stream()
                                                       .allMatch(e -> e.getValue() > stood.get(e.getKey())));
        assertFalse(world.all(OwnershipNode::standing));
        assertEquals(4, world.parts.size());
    }

    /** The stop's own save lacks what the dead node had, until the others have it. */
    @Test
    void aWorldThatStandsWithoutOneOfItsNodesIsSavedOnceMore() throws Exception {
        var world = running(5);
        var dead = world.ids.get(2);
        int regions = world.ids.stream().mapToInt(id -> world.node(id).regions().size()).sum();
        world.stop(dead);
        var left = world.ids.stream().filter(id -> !id.equals(dead)).toList();
        world.node(left.getFirst()).standStill();
        world.until("not all stand", () -> world.all(OwnershipNode::standing));
        world.until("not taken over", () -> world.all(OwnershipNode::open)
                                            && left.stream().mapToInt(id -> world.node(id).regions().size()).sum() == regions);
        var stood = progress(world);
        world.parts.clear();

        world.node(left.getLast()).save();
        world.until("not all have saved", () -> world.parts.size() == 4);
        assertTrue(world.parts.stream().allMatch(SavePart::last), "nothing runs after this one either");
        assertEquals(ENTITIES, save(world.parts, 4).entities().size());
        assertTrue(world.all(OwnershipNode::standing));
        assertEquals(stood, progress(world));
    }

    @Test
    void aSaveDoesNotTakeThePlaceOfWhatTheNodeWasAskedForBefore() throws Exception {
        var world = running(4);
        var node = world.node(world.ids.getFirst());
        node.standStill();
        node.save();
        world.until("not all stand", () -> world.all(OwnershipNode::standing));
        node.goOnAgain();
        node.save();
        world.until("not all go on", () -> world.ids.stream().map(world::node).noneMatch(OwnershipNode::standing));
    }

    @Test
    void aNodeThatDiesWhileTheWorldIsLoadedIsReplacedByTheOthers() throws Exception {
        var save = stopped();
        var loaded = new WalkerCluster("new", 5, save, null, 2);
        var dead = loaded.ids.get(3);
        loaded.until("not filled", () -> loaded.held().size() == ENTITIES);
        assertTrue(loaded.all(OwnershipNode::loading));
        loaded.stop(dead);

        loaded.until("not all run", () -> loaded.firstRun.size() == ENTITIES);
        assertGoesOnFrom(save, loaded);
        assertEquals(save.entities().keySet(), loaded.runs());
    }

    @Test
    void aNodeThatStartsAgainWhileTheWorldIsLoadedFillsItsRegionsAgain() throws Exception {
        var save = stopped();
        var loaded = new WalkerCluster("new", 4, save, null, 2);
        var again = loaded.ids.get(1);
        loaded.until("not filled", () -> loaded.held().size() == ENTITIES);
        loaded.stop(again);
        assertTrue(loaded.held().size() < ENTITIES);
        loaded.start(again, save);

        loaded.until("not all run", () -> loaded.firstRun.size() == ENTITIES);
        assertGoesOnFrom(save, loaded);
    }

    @Test
    void aNodeThatStartsAgainLaterTakesNothingFromTheSave() throws Exception {
        var save = stopped();
        var loaded = new WalkerCluster("new", 4, save, null, 2);
        loaded.until("not all run", () -> loaded.firstRun.size() == ENTITIES);
        var gone = new HashSet<>(List.copyOf(save.entities().keySet()).subList(0, 40));
        gone.forEach(loaded::remove);
        loaded.until("not removed", () -> loaded.runs().size() == ENTITIES - 40);
        for (int i = 0; i < 20; i++) {
            loaded.round(); // until the backups are without them
        }
        for (var id : loaded.ids) {
            loaded.stop(id);
            loaded.start(id, save);
            loaded.until("not back", () -> loaded.node(id).open() && loaded.runs().size() == ENTITIES - 40);
        }
        assertTrue(loaded.held().keySet().stream().noneMatch(gone::contains), "a removed entity is back");
    }

    @Test
    void aRunningWorldLoadsNothing() throws Exception {
        var save = stopped();
        var other = new SavedWorld(DigestAlgorithm.DEFAULT.digest("another"), save.tick(), ByteString.EMPTY,
                                   save.regions(), save.entities());

        var empty = running(4);
        empty.stop(empty.ids.getFirst());
        assertThrows(IllegalStateException.class, () -> empty.start(empty.ids.getFirst(), save));

        var loaded = new WalkerCluster("new", 4, save, null, 2);
        var again = loaded.ids.getFirst();
        loaded.until("not filled", () -> loaded.held().size() == ENTITIES);
        loaded.stop(again);
        assertThrows(IllegalStateException.class, () -> loaded.start(again, null), "it would leave its regions empty");
        loaded.start(again, save);
        loaded.until("not all run", () -> loaded.firstRun.size() == ENTITIES);
        loaded.stop(again);
        assertThrows(IllegalStateException.class, () -> loaded.start(again, other));
    }

    @Test
    void aMarkBeforeTheWorldIsLoadedWaits() throws Exception {
        var save = stopped();
        var loaded = new WalkerCluster("new", 4, save, null, 2);
        loaded.node(loaded.ids.getFirst()).standStill();
        loaded.until("not all stand", () -> loaded.all(OwnershipNode::standing));

        var again = save(loaded.parts, 4);
        assertEquals(save.entities().keySet(), again.entities().keySet());
        assertTrue(save.tick() <= again.tick());
    }

    @Test
    void aRunningWorldIsSavedFromTimeToTime() throws Exception {
        var times = new SaveTimes(Duration.ofSeconds(60), Duration.ofSeconds(10));
        var world = new WalkerCluster("old", 4, null, times, 1);
        world.until("not open", () -> world.all(OwnershipNode::open));
        world.populate(ENTITIES);
        var begun = world.clock.currentTimeMillis();
        world.until("no save", () -> world.parts.size() == 4);
        var first = world.clock.currentTimeMillis();
        assertTrue(first - begun >= 59_000 && first - begun < 65_000, () -> "saved after " + (first - begun));
        assertEquals(1, marks(world).size());

        // when the node that asked has left, the next one does
        world.stop(marks(world).iterator().next());
        world.until("no second save", () -> world.parts.size() == 7);
        var second = world.clock.currentTimeMillis();
        assertTrue(second - first >= 59_000 && second - first < 65_000, () -> "saved after " + (second - first));
        assertEquals(2, marks(world).size());
    }

    private static Set<Digest> marks(WalkerCluster world) {
        return world.parts.stream().map(p -> p.mark().node()).collect(Collectors.toSet());
    }

    /** A world of nodes in which entities have crossed, and do. */
    private static WalkerCluster running(int nodes) throws InterruptedException {
        var world = new WalkerCluster("old", nodes, null, null, 1);
        world.until("not open", () -> world.all(OwnershipNode::open));
        world.populate(ENTITIES);
        world.until("nothing crosses", () -> world.firstRun.size() == ENTITIES && world.crossed() >= 30);
        return world;
    }

    private SavedWorld stopped() throws Exception {
        var world = running(4);
        world.node(world.ids.getFirst()).standStill();
        world.until("not all stand", () -> world.all(OwnershipNode::standing));
        return save(world.parts, 4);
    }

    /** Through the files. */
    private SavedWorld save(Collection<SavePart> parts, int nodes) throws IOException {
        assertEquals(nodes, parts.size());
        var folders = new HashSet<Path>();
        var to = saves.resolve("" + parts.hashCode());
        for (var part : parts) {
            folders.add(ClusterSaveFiles.write(to, part, WalkerCluster.settings(), 1));
        }
        assertEquals(1, folders.size());
        assertEquals(List.of(), ClusterSaveFiles.complete(folders.iterator().next()));
        var save = ClusterSaveFiles.read(ClusterSaveFiles.newest(to).orElseThrow());
        assertEquals(WalkerCluster.settings(), save.settings());
        return save;
    }

    private static void assertGoesOnFrom(SavedWorld save, WalkerCluster loaded) {
        var first = new TreeMap<String, EntityState>();
        save.entities().forEach((id, saved) -> first.put(id, walk(saved.state(), 0.2)));
        assertEquals(first, new TreeMap<>(loaded.firstRun));
    }

    private static Map<String, List<EntityState>> states(WalkerCluster world) {
        return world.held();
    }

    /** How far each entity is, by the node that has come furthest with it. */
    private static Map<String, Integer> progress(WalkerCluster world) {
        var steps = new TreeMap<String, Integer>();
        world.held().forEach((id, states) -> steps.put(id, states.stream().mapToInt(WalkerCluster::steps).max().orElseThrow()));
        return steps;
    }
}
