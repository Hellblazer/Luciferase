/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.animals;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.simulation.consensus.ownership.Backup;
import com.hellblazer.luciferase.simulation.consensus.ownership.BackupName;
import com.hellblazer.luciferase.simulation.consensus.ownership.Batch;
import com.hellblazer.luciferase.simulation.consensus.ownership.BatchId;
import com.hellblazer.luciferase.simulation.consensus.ownership.EntityState;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipMaps;
import com.hellblazer.luciferase.simulation.consensus.ownership.PlacementEntry;
import com.hellblazer.luciferase.simulation.consensus.ownership.RegionState;
import com.hellblazer.luciferase.simulation.consensus.ownership.SavePart;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.persistence.ClusterSaveFiles;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The saves of a world of two nodes, each with one region and one animal. */
class AnimalSavesTest {

    private static final List<Digest> NODES = List.of(DigestAlgorithm.DEFAULT.digest("a"), DigestAlgorithm.DEFAULT.digest("b"));

    @TempDir
    private Path directory;
    private final TestClock clock = new TestClock(1_800_000_000_000L);
    private final ConcurrentLinkedQueue<String> notes = new ConcurrentLinkedQueue<>();

    /** @param mark the higher, the later in the log */
    static SavePart part(int node, int mark, boolean last) {
        var maps = new OwnershipMaps();
        var seed = new ArrayList<PlacementEntry>();
        for (int i = 0; i < NODES.size(); i++) {
            seed.add(new PlacementEntry(new UUID(1, i), new Tet(0, 0, 0, (byte) 5, (byte) i).tmIndex(), NODES.get(i)));
        }
        for (int i = 0; i < NODES.size() + mark; i++) {
            var id = i < NODES.size() ? new BatchId(NODES.get(i), 1, 0) : new BatchId(NODES.getFirst(), 1, i - 1);
            maps.apply(new Batch(Batch.FORMAT, id, false, i == 0 ? seed : List.of(), null, 0, List.of(), List.of(), 0), i + 1);
        }
        var animal = new EntityState(new Point3d(node, 2, 3), new Vector3f(1, 0, 0), EntityType.PREY, 7, 11, null, null, null);
        var region = new RegionState(new UUID(1, node), 1, List.of(new RegionState.Resident("animal" + node, 0, animal, false)));
        return new SavePart(new BatchId(NODES.getFirst(), 1, mark), last, 100 + mark, ByteString.copyFrom(maps.checkpoint()),
                            new Backup(NODES.get(node), 1, new BackupName(1, maps.height()), List.of(region), List.of(),
                                       List.of()));
    }

    /** @return the folder of a whole save */
    static Path whole(Path saves, int mark, Config config) throws IOException {
        return whole(saves, mark, PredatorPreyGridSimulation.recordOf(config).toByteString());
    }

    static Path whole(Path saves, int mark, ByteString settings) throws IOException {
        ClusterSaveFiles.write(saves, part(0, mark, false), settings, 1);
        var folder = ClusterSaveFiles.write(saves, part(1, mark, false), settings, 1);
        assertEquals(List.of(), ClusterSaveFiles.complete(folder));
        return folder;
    }

    private AnimalSaves saves() {
        return new AnimalSaves(directory, ByteString.EMPTY, (what, more) -> notes.add(what + " " + more), clock);
    }

    @Test
    void theStopIsToldOfWhenItsPartIsWritten() throws Exception {
        var stopped = directory.resolve(AnimalSaves.STOPPED);
        try (var saves = saves()) {
            saves.write(part(0, 1, false));
        }
        assertFalse(Files.exists(stopped));
        try (var saves = saves()) {
            saves.write(part(0, 2, true));
        }
        var name = Files.readString(stopped).strip();
        assertEquals(List.of("saved", "stopped " + name), List.of(notes.poll().split(" ")[0], notes.poll()));
        try (var files = Files.list(directory.resolve(AnimalSaves.SAVES).resolve(name))) {
            assertEquals(1, files.count());
        }
        try (var saves = saves()) {
            saves.goesOn();
        }
        assertFalse(Files.exists(stopped));
    }

    @Test
    void aDiskThatFailsIsNotedAndTheNextSaveIsTried() throws Exception {
        var folder = Files.writeString(directory.resolve(AnimalSaves.SAVES), "in the way");
        try (var saves = saves()) {
            saves.write(part(0, 1, true));
        }
        assertFalse(Files.exists(directory.resolve(AnimalSaves.STOPPED)));
        Files.delete(folder);
        try (var saves = saves()) {
            saves.write(part(0, 2, true));
        }
        assertEquals(List.of("notSaved", "stopped"), notes.stream().map(note -> note.split(" ")[0]).toList());
    }

    @Test
    void theNodesOwnOldPartsGo() throws Exception {
        try (var saves = saves()) {
            saves.write(part(0, 1, true));
        }
        for (int mark = 2; mark <= 40; mark++) {
            clock.setTime(clock.currentTimeMillis() + Duration.ofHours(1).toMillis());
            try (var saves = saves()) {
                saves.write(part(0, mark, false));
            }
        }
        try (var folders = Files.list(directory.resolve(AnimalSaves.SAVES))) {
            assertEquals(1 + 25, folders.count(), "that of the stop, and those of the last 24 hours");
        }
        assertEquals(40, notes.stream().filter(note -> !note.startsWith("notSaved")).count());
    }

    @Test
    void theMarksWithAllPartsBecomeSaves() throws IOException {
        for (int mark = 1; mark <= 3; mark++) {
            ClusterSaveFiles.write(directory, part(0, mark, false), ByteString.EMPTY, 1);
        }
        ClusterSaveFiles.write(directory, part(1, 1, false), ByteString.EMPTY, 1);
        var damaged = ClusterSaveFiles.write(directory, part(1, 3, false), ByteString.EMPTY, 1);
        try (var parts = Files.newDirectoryStream(damaged)) {
            Files.write(parts.iterator().next(), new byte[] { 1, 2, 3 });
        }
        var found = AnimalSaves.complete(directory);
        assertEquals(List.of(true, false, false), found.values().stream().map(AnimalSaves.Found::save).toList());
        assertTrue(found.firstEntry().getValue().what().contains("2 animals at tick 101"), found::toString);

        // the last part of the second comes later; the first is a save already
        ClusterSaveFiles.write(directory, part(1, 2, false), ByteString.EMPTY, 1);
        found = AnimalSaves.complete(directory);
        assertEquals(List.of(true, true, false), found.values().stream().map(AnimalSaves.Found::save).toList());

        try (var files = Files.newDirectoryStream(directory.resolve(found.firstKey()), "part-*")) {
            Files.write(files.iterator().next(), new byte[] { 1, 2, 3 });
        }
        assertFalse(AnimalSaves.complete(directory).firstEntry().getValue().save(), "a save that has been damaged since");
    }
}
