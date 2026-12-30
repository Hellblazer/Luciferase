/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.persistence.WorldSaveFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** The demo's {@code predatorprey.save} and {@code predatorprey.load}. */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class PredatorPreyGridDemoSaveTest {

    @TempDir
    Path folder;

    @Test
    void aStoppedDemoIsGoneOnWith() throws Exception {
        var place = folder.resolve("world");
        var demo = PredatorPreyGridDemo.start(0, PredatorPreyGridSimulationTest.SMALL, PredatorPreyGridDemo.MAX_SPEED);
        try {
            demo.saveOnClose(place);
            for (int i = 0; i < 1000 && demo.simulation().currentTick() < 5; i++) {
                Thread.sleep(10L);
            }
        } finally {
            demo.close();
        }
        long stopped = demo.simulation().currentTick();
        assertTrue(stopped >= 5, "it ran: " + stopped);
        demo.close();  // the shutdown hook's, after main's

        var saved = WorldSaveFiles.read(place);
        assertEquals(stopped, saved.tick());
        var loaded = PredatorPreyGridDemo.simulationFrom(Map.of("predatorprey.load", place.toString()));
        try (var again = PredatorPreyGridDemo.start(0, loaded, 1.0)) {
            assertSame(loaded, again.simulation());
            for (int i = 0; i < 1000 && loaded.currentTick() == stopped; i++) {
                Thread.sleep(10L);
            }
            assertTrue(loaded.currentTick() > stopped, "it goes on");
        }
        assertEquals(PredatorPreyGridSimulationTest.SMALL, loaded.config());
    }

    @Test
    void badPlacesAndSettingsAreRefusedBeforeTheDemoStarts() throws IOException {
        var place = folder.resolve("a/world");
        assertNull(PredatorPreyGridDemo.saveFolderFrom(Map.of()));
        assertEquals(place, PredatorPreyGridDemo.saveFolderFrom(Map.of("predatorprey.save", place.toString())));
        assertTrue(Files.isDirectory(place));
        assertThrows(NoSuchFileException.class,
                     () -> PredatorPreyGridDemo.simulationFrom(Map.of("predatorprey.load", place.toString())));

        try (var simulation = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            simulation.save(place);
        }
        var taken = assertThrows(IllegalArgumentException.class, () -> PredatorPreyGridDemo.saveFolderFrom(
        Map.of("predatorprey.save", place.toString())));
        assertTrue(taken.getMessage().startsWith("predatorprey.save="), taken.getMessage());
        var both = assertThrows(IllegalArgumentException.class, () -> PredatorPreyGridDemo.simulationFrom(
        Map.of("predatorprey.load", place.toString(), "ppgrid.prey", "5")));
        assertTrue(both.getMessage().startsWith("ppgrid.prey "), both.getMessage());
    }
}
