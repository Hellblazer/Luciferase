/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.animals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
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
        AnimalPlan.prepare(world, NODES, Map.of("prey", "7", "lease", "10000"));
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

    @Test
    void aPlanIsNotReplaced() throws IOException {
        AnimalPlan.prepare(world, NODES, Map.of());
        assertThrows(IllegalStateException.class, () -> AnimalPlan.prepare(world, NODES, Map.of()));
    }

    @Test
    void whatCannotWorkIsRefusedBeforeAnythingIsWritten() throws IOException {
        assertThrows(IllegalArgumentException.class, () -> AnimalPlan.prepare(world, NODES.subList(0, 4), Map.of()));
        assertThrows(IllegalArgumentException.class,
                     () -> AnimalPlan.prepare(world, List.of("a:1", "b:1", "c:1", "d:1", "a:1"), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> AnimalPlan.prepare(world, NODES, Map.of("pray", "7")));
        assertThrows(IllegalArgumentException.class, () -> AnimalPlan.prepare(world, NODES, Map.of("prey", "many")));
        for (var wrong : List.of("lag=-1", "patience=0", "lease=0", "batch=3000000000")) {
            var setting = wrong.split("=");
            assertThrows(IllegalArgumentException.class, () -> AnimalPlan.prepare(world, NODES, Map.of(setting[0], setting[1])), wrong);
        }
        try (var files = Files.list(world)) {
            assertEquals(0, files.count());
        }
    }
}
