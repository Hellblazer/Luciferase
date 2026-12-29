/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.animals;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.simulation.consensus.ownership.PlacementEntry;
import com.hellblazer.luciferase.simulation.viz.camera.CameraMap;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3d;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnimalRegionsTest {

    private static final List<Digest> NODES = IntStream.range(0, 5).mapToObj(SeveralWorlds::node).toList();

    private final AnimalRegions regions = new AnimalRegions(1024, 512);

    @Test
    void everyPlaceOfTheWorldIsInOneCell() {
        var placement = regions.placement(NODES);
        assertEquals(48, placement.size());
        var at = placement.stream().collect(Collectors.toMap(PlacementEntry::cell, PlacementEntry::node));
        assertEquals(48, at.size());
        assertEquals(48, placement.stream().map(PlacementEntry::bubble).distinct().count());
        var random = new Random(1);
        for (int i = 0; i < 10_000; i++) {
            var place = new Point3d(1024 * random.nextFloat(), 1024 * random.nextFloat(), 1024 * random.nextFloat());
            assertNotNull(at.get(regions.cellAt(place)), () -> "in no cell: " + place);
            assertTrue(regions.cellAt(place).toTet().contains((float) place.x, (float) place.y, (float) place.z),
                       () -> "not in its cell: " + place);
        }
        assertNotNull(at.get(regions.cellAt(new Point3d(Math.nextDown(1024f), 0, Math.nextDown(1024f)))));
    }

    @Test
    void everyNodeHasOneStretchAndAboutAsMuchAsTheOthers() {
        var stretches = new ArrayList<Digest>();
        var counts = new HashMap<Digest, Integer>();
        for (var entry : regions.placement(NODES)) {
            if (stretches.isEmpty() || !stretches.getLast().equals(entry.node())) {
                stretches.add(entry.node());
            }
            counts.merge(entry.node(), 1, Integer::sum);
        }
        assertEquals(NODES, stretches);
        assertTrue(counts.values().stream().allMatch(n -> n == 9 || n == 10), counts::toString);
    }

    @Test
    void aWorldThatTheCellsDoNotFillIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new AnimalRegions(1000, 512));
        assertThrows(IllegalArgumentException.class, () -> new AnimalRegions(1024, 500));
        assertThrows(IllegalArgumentException.class, () -> new AnimalRegions(256, 512));
        assertThrows(IllegalArgumentException.class, () -> regions.placement(List.of()));
        assertThrows(IllegalArgumentException.class,
                     () -> regions.placement(IntStream.range(0, 49).mapToObj(SeveralWorlds::node).toList()));
    }

    /** What a node says of its animals is out of date once the others have taken over its regions. */
    @Test
    void aNodeWithoutARegionIsNotShown() {
        assertEquals(List.of(0L, 0L, 0L, 0L, 0L), runs(regions.placement(NODES)));
        assertEquals(List.of(0L, 0L, 0L, 0L, Long.MAX_VALUE), runs(regions.placement(NODES.subList(0, 4))));
        assertEquals(List.of(0L, 0L, 0L, 0L, 0L), runs(List.of()), "nobody has a region yet");
        assertDoesNotThrow(() -> AnimalRegions.forCameras(NODES, regions.placement(NODES.subList(0, 4))));
    }

    private static List<Long> runs(List<PlacementEntry> placement) {
        return AnimalRegions.machines(NODES, placement).stream().map(CameraMap.Machine::run).toList();
    }
}
