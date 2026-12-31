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
import com.hellblazer.luciferase.simulation.persistence.ClusterSaveFiles;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AnimalPlanTest {

    private static final List<String> NODES = IntStream.range(0, 5).mapToObj(i -> "10.0.0." + i + ":7000").toList();

    @TempDir
    private Path world;

    @Test
    void everyNodeReadsTheSamePlanAndFindsItselfInIt() throws IOException {
        AnimalPlan.prepare(world, NODES, Map.of("prey", "7", "lease", "10000"), null);
        var plan = AnimalPlan.read(world);
        assertEquals(7, plan.number("prey"));
        assertEquals(36, plan.number("hunters"));
        assertEquals(Duration.ofSeconds(10), plan.recovery().lease().lease());
        assertEquals(5, plan.members().stream().distinct().count());
        var text = Files.readString(world.resolve("plan.properties"));
        for (int i = 0; i < NODES.size(); i++) {
            try (var identity = AnimalPlan.identity(world, i)) {
                assertEquals(plan.members().get(i), identity.member().getId());
            }
            assertFalse(text.contains(Files.readString(AnimalPlan.node(world, i).resolve("identity.password"))));
        }
    }

    /** How long a member of the log with nothing to order rests is a setting of the world, and zero if not given. */
    @Test
    void theSlowestPaceOfTheLogIsASetting() throws IOException {
        AnimalPlan.prepare(world, NODES, Map.of("slowestPace", "200"), null);
        assertEquals(Duration.ofMillis(200), AnimalPlan.read(world).group().choam().slowestPace());

        var usual = Files.createDirectory(world.resolve("usual"));
        AnimalPlan.prepare(usual, NODES, Map.of(), null);
        assertEquals(Duration.ZERO, AnimalPlan.read(usual).group().choam().slowestPace());
    }

    @Test
    void aPlanIsNotReplaced() throws IOException {
        AnimalPlan.prepare(world, NODES, Map.of(), null);
        assertThrows(IllegalStateException.class, () -> AnimalPlan.prepare(world, NODES, Map.of(), null));
    }

    /** The world is that of the save, on other nodes and with other settings of the nodes. */
    @Test
    void aWorldFromASaveLivesByWhatTheSaveSays() throws IOException {
        var demo = Config.defaults();
        var other = new Config(7, demo.worldSize(), 3, 8, 0.04f, 9, 4, 20, 5, 30, 40, 2);
        var saves = Files.createDirectory(world.resolve("saves"));
        var from = AnimalSavesTest.whole(saves, 1, other);
        var next = world.resolve("next");
        Files.createDirectory(next);

        AnimalPlan.prepare(next, NODES, Map.of("lease", "10000"), from);
        var plan = AnimalPlan.read(next);
        var save = plan.save(next);
        assertEquals(ClusterSaveFiles.read(from), save.orElseThrow());
        assertEquals(other, plan.config(save, next));
        assertEquals(List.of(8, 9, 4, 10_000), List.of(plan.number("prey"), plan.number("scattered"),
                                                      plan.number("hunters"), plan.number("lease")));
        try (var files = Files.list(next.resolve(AnimalPlan.SAVE))) {
            assertEquals(List.of("part-0.pb", "world.pb"), files.map(f -> f.getFileName().toString()).sorted().toList(),
                         "the nodes' parts are not needed");
        }

        Files.delete(next.resolve(AnimalPlan.SAVE).resolve("world.pb"));
        assertThrows(IOException.class, () -> plan.save(next));
        ClusterSaveFiles.copy(AnimalSavesTest.whole(saves, 2, other), next.resolve(AnimalPlan.SAVE));
        assertThrows(IOException.class, () -> plan.save(next), "another save than on the other nodes");
    }

    @Test
    void aSaveThatNoAnimalsCanLiveByIsRefusedBeforeAnythingIsWritten() throws IOException {
        var saves = Files.createDirectory(world.resolve("saves"));
        var from = AnimalSavesTest.whole(saves, 1, Config.defaults());
        var next = Files.createDirectory(world.resolve("next"));
        assertThrows(IllegalArgumentException.class, () -> AnimalPlan.prepare(next, NODES, Map.of("prey", "7"), from));
        assertThrows(IOException.class, () -> AnimalPlan.prepare(next, NODES, Map.of(), saves));
        var strange = AnimalSavesTest.whole(saves, 2, ByteString.EMPTY);
        assertThrows(IOException.class, () -> AnimalPlan.prepare(next, NODES, Map.of(), strange));
        try (var files = Files.list(next)) {
            assertEquals(0, files.count());
        }
    }

    @Test
    void aPlanFromBeforeThereWereSavesCanBeRun() throws IOException {
        AnimalPlan.prepare(world, NODES, Map.of(), null);
        var file = world.resolve("plan.properties");
        Files.write(file, Files.readAllLines(file).stream().filter(line -> !line.startsWith("saves=")).toList());
        var plan = AnimalPlan.read(world);
        assertEquals(Duration.ofMinutes(5), plan.saves().interval());
        assertEquals(Optional.empty(), plan.save(world));
        assertEquals(Config.defaults().worldSize(), plan.config(Optional.empty(), world).worldSize());
    }

    @Test
    void whatCannotWorkIsRefusedBeforeAnythingIsWritten() throws IOException {
        assertThrows(IllegalArgumentException.class, () -> AnimalPlan.prepare(world, NODES.subList(0, 4), Map.of(), null));
        assertThrows(IllegalArgumentException.class,
                     () -> AnimalPlan.prepare(world, List.of("a:1", "b:1", "c:1", "d:1", "a:1"), Map.of(), null));
        assertThrows(IllegalArgumentException.class, () -> AnimalPlan.prepare(world, NODES, Map.of("pray", "7"), null));
        assertThrows(IllegalArgumentException.class, () -> AnimalPlan.prepare(world, NODES, Map.of("prey", "many"), null));
        for (var wrong : List.of("lag=-1", "patience=0", "lease=0", "batch=3000000000")) {
            var setting = wrong.split("=");
            assertThrows(IllegalArgumentException.class, () -> AnimalPlan.prepare(world, NODES, Map.of(setting[0], setting[1]), null), wrong);
        }
        try (var files = Files.list(world)) {
            assertEquals(0, files.count());
        }
    }
}
