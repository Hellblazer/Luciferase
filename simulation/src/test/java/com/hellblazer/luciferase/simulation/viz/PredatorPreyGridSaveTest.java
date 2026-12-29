/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.persistence.WorldSave;
import com.hellblazer.luciferase.simulation.persistence.WorldSaveFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** A world saved and loaded is the same world, and goes on as the one that was saved does. */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class PredatorPreyGridSaveTest {

    /** Animals that eat, breed and starve soon enough for a short run to have all of it. */
    private static final PredatorPreyGridSimulation.Config LIVELY = lively();

    @TempDir
    Path folder;

    /**
     * The save points: before the first tick, on and off a topology check, soon after the first split (tick 10), when only the
     * saved cooldown keeps the new leaves from collapsing, and after the first collapse (tick 180).
     */
    @Test
    void aLoadedWorldGoesOnAsTheSavedOneDoes() throws IOException {
        try (var saved = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            for (int at : new int[] { 0, 10, 13, 100, 187 }) {
                while (saved.currentTick() < at) {
                    saved.tick();
                }
                saved.save(folder.resolve("at-" + at));
            }
            var expected = new ArrayList<Map<String, String>>();
            assertTrue(saved.collapsesSucceeded() > 0 && saved.splitsSucceeded() > 0);
            try (var whole = PredatorPreyGridSimulation.load(folder.resolve("at-0"))) {
                expected.add(picture(whole));
                while (whole.currentTick() < 260) {
                    whole.tick();
                    expected.add(picture(whole));
                }
            }
            while (saved.currentTick() < 260) {
                saved.tick();
            }
            assertEquals(picture(saved), expected.get(260), "the run loaded at tick 0 ends as the one never loaded");
            for (int at : new int[] { 10, 13, 100, 187 }) {
                try (var loaded = PredatorPreyGridSimulation.load(folder.resolve("at-" + at))) {
                    assertEquals(at, loaded.currentTick());
                    assertEquals(expected.get(at), picture(loaded), "as loaded at " + at);
                    while (loaded.currentTick() < 260) {
                        loaded.tick();
                        assertEquals(expected.get((int) loaded.currentTick()), picture(loaded),
                                     "saved at " + at + ", tick " + loaded.currentTick());
                    }
                }
            }
        }
    }

    @Test
    void everythingInTheWorldIsSaved() throws IOException {
        try (var saved = new PredatorPreyGridSimulation(LIVELY)) {
            for (int i = 0; i < 600; i++) {
                saved.tick();
            }
            assertTrue(saved.catches() > 0 && saved.preyBirths() > 0 && saved.hunterBirths() > 0 && saved.starved() > 0,
                       "the run has all there is to count: " + saved.catches() + " catches, " + saved.preyBirths() + " and "
                       + saved.hunterBirths() + " births, " + saved.starved() + " starved");
            saved.save(folder);
            try (var loaded = PredatorPreyGridSimulation.load(folder)) {
                assertEquals(byIdentifier(saved.capture()), byIdentifier(loaded.capture()));
                assertEquals(saved.config(), loaded.config());
                assertEquals(saved.initialEntities(), loaded.initialEntities());
                assertEquals(saved.catches(), loaded.catches());
                assertEquals(saved.contestedStrikes(), loaded.contestedStrikes());
                assertEquals(saved.preyBirths(), loaded.preyBirths());
                assertEquals(saved.hunterBirths(), loaded.hunterBirths());
                assertEquals(saved.starved(), loaded.starved());
                assertEquals(saved.preyCount(), loaded.preyCount());
                assertEquals(saved.hunterCount(), loaded.hunterCount());
                assertTrue(loaded.probe().consistent());
                assertEquals(loaded.initialEntities() + loaded.births() - loaded.catches() - loaded.starved(),
                             loaded.probe().distinctIds());
                for (var bubble : loaded.grid().getAllBubbles()) {
                    assertEquals(saved.grid().getBubbleById(bubble.id()).getSpatialLevel(), bubble.getSpatialLevel());
                    assertEquals(bubble.entityCount() == 0, bubble.entityBox().empty(), "its box is that of its entities");
                }
                for (int i = 0; i < 200; i++) {
                    saved.tick();
                    loaded.tick();
                }
                assertEquals(picture(saved), picture(loaded));
                assertEquals(saved.births(), loaded.births());
            }
        }
    }

    @Test
    void aSaveThatThisSimulationCannotRunIsRefused() throws IOException {
        WorldSave whole;
        try (var saved = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            whole = saved.capture();
        }
        var first = whole.bubbles().get(0).id();
        var elsewhere = whole.bubbles().stream().filter(b -> !b.id().equals(first)).toList();
        var others = whole.entities().stream().filter(e -> !e.bubble().equals(first)).toList();

        assertRefused("step", new WorldSave(0, 20, whole.run(), whole.bubbles(), whole.entities()));
        assertRefused("tile", new WorldSave(0, 50, whole.run(), elsewhere, others));
        assertRefused("not in the world", new WorldSave(0, 50, whole.run().toBuilder().setWorldSize(256).build(),
                                                        cube(256f), moved(whole, cube(256f).get(0).id())));
        assertRefused("worldSize", new WorldSave(0, 50, whole.run().toBuilder().setWorldSize(300).build(), whole.bubbles(),
                                                 whole.entities()));
    }

    @Test
    void onlyLeavesThatTileTheCubeAreRestored() {
        var grid = new TetreeBubbleGrid((byte) 21);
        grid.createOneCubeBubbles(512f, 10L);
        var before = grid.getBubblesWithKeys().keySet();
        var parent = before.iterator().next();
        var split = new HashMap<TetreeKey<?>, UUID>();
        before.forEach(k -> split.put(k, UUID.randomUUID()));
        split.remove(parent);
        for (int i = 0; i < 8; i++) {
            split.put(com.hellblazer.luciferase.lucien.tetree.Tet.tetrahedron(parent).child(i).tmIndex(), UUID.randomUUID());
        }

        var overlapping = new HashMap<>(split);
        overlapping.put(parent, UUID.randomUUID());
        var gap = new HashMap<>(split);
        gap.remove(gap.keySet().stream().filter(k -> k.getLevel() > parent.getLevel()).findFirst().orElseThrow());
        for (var bad : List.of(overlapping, gap, new HashMap<TetreeKey<?>, UUID>())) {
            assertThrows(IllegalArgumentException.class, () -> grid.restoreOneCubeBubbles(512f, bad, 10L));
            assertEquals(6, grid.getBubbleCount(), "a refusal leaves the grid as it was");
        }

        assertEquals(parent.getLevel(), grid.restoreOneCubeBubbles(512f, split, 10L));
        assertEquals(new HashSet<>(split.keySet()), new HashSet<>(grid.getBubblesWithKeys().keySet()));
        split.forEach((key, id) -> assertEquals(id, grid.getBubble(key).id()));
        assertEquals(parent.getLevel() + 1, grid.getMaxLeafLevel());
    }

    private void assertRefused(String reason, WorldSave save) throws IOException {
        var place = Files.createTempDirectory(folder, "save");
        WorldSaveFiles.write(place, save);
        var refused = assertThrows(IOException.class, () -> PredatorPreyGridSimulation.load(place));
        assertTrue(refused.getMessage().contains(reason), refused.getMessage());
    }

    private static List<WorldSave.Bubble> cube(float edge) {
        var grid = new TetreeBubbleGrid((byte) 21);
        grid.createOneCubeBubbles(edge, 10L);
        var n = new int[1];
        return grid.getBubblesWithKeys().keySet().stream().sorted().map(k -> new WorldSave.Bubble(new UUID(0, ++n[0]), k, 0, 0))
                   .toList();
    }

    private static List<WorldSave.Entity> moved(WorldSave save, UUID bubble) {
        return save.entities().stream().map(e -> new WorldSave.Entity(e.id(), bubble, e.state())).toList();
    }

    /** Entity id to its bubble's cell and its state, and the cells: all of a world that does not depend on random bubble ids. */
    private static Map<String, String> picture(PredatorPreyGridSimulation sim) {
        var save = sim.capture();
        var cells = new HashMap<UUID, String>();
        var picture = new TreeMap<String, String>();
        for (var bubble : save.bubbles()) {
            cells.put(bubble.id(), bubble.cell().toString());
            picture.put(bubble.cell().toString(), bubble.noSplitBefore() + " " + bubble.noCollapseBefore());
        }
        for (var entity : save.entities()) {
            picture.put(entity.id(), cells.get(entity.bubble()) + " " + entity.state());
        }
        return picture;
    }

    private static Map<Object, Object> byIdentifier(WorldSave save) {
        var all = new HashMap<Object, Object>();
        all.put("run", save.run());
        all.put("tick", save.tick());
        save.bubbles().forEach(b -> all.put(b.id(), b));
        save.entities().forEach(e -> all.put(e.id(), e));
        return all;
    }

    private static PredatorPreyGridSimulation.Config lively() {
        var s = PredatorPreyGridSimulationTest.SMALL;
        var ecology = new com.hellblazer.luciferase.simulation.behavior.Ecology(20f, 0.5f, 900_000, 1_000_000, 2_000_000,
                                                                               1_100_000, 0, 1.0e-3f, 45);
        return new PredatorPreyGridSimulation.Config(s.seed(), s.worldSize(), s.groupCount(), s.preyPerGroup(), s.groupSpread(),
                                                     s.scatteredPrey(), 20, s.splitThreshold(), s.collapseThreshold(),
                                                     s.topologyCheckInterval(), s.minAgeTicks(), s.maxRefinementLevels(),
                                                     ecology);
    }
}
