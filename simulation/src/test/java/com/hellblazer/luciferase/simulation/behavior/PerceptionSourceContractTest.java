/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.behavior;

import com.hellblazer.luciferase.simulation.bubble.BubbleSnapshot;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.bubble.NeighbourIndex;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.ghost.GhostMergedSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Luciferase-rfxk9: a {@link Perception.Source} that answers {@link Perception.Source#filtersByRadius()} true is not
 * tested again by the perception, so what it returns is held to the radius here, by the same single-precision
 * predicate.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PerceptionSourceContractTest {

    /**
     * Every source in this module's main classes that may answer true, built over a set of records and a set of ghosts.
     * <b>A new source that overrides {@code filtersByRadius} is added here</b>;
     * {@link #everySourceThatOverridesFiltersByRadiusIsHeldToTheContract} fails until it is.
     */
    private static final Map<Class<?>, BiFunction<List<EntityRecord>, List<EntityRecord>, Perception.Source>>
        FILTERING = Map.of(
            BubbleSnapshot.class, (records, ghosts) -> BubbleSnapshot.of(records, 12f),
            NeighbourIndex.class, (records, ghosts) -> new NeighbourIndex(BubbleSnapshot.of(records, 12f), EntityType.PREY),
            GhostMergedSource.class, (records, ghosts) -> new GhostMergedSource(BubbleSnapshot.of(records, 12f),
                                                                                BubbleSnapshot.of(ghosts, 12f)));

    private static List<EntityRecord> population(Random rng, String prefix, int n) {
        var records = new ArrayList<EntityRecord>();
        for (int i = 0; i < n; i++) {
            var p = new Point3f(rng.nextFloat() * 100f, rng.nextFloat() * 100f, rng.nextFloat() * 100f);
            records.add(new EntityRecord(prefix + i, p, EntityType.PREY, 0L, new Vector3f(), EntityType.PREY, 40f));
        }
        return records;
    }

    private static float distanceSquared(EntityRecord r, Point3f c) {
        float dx = r.position().x - c.x, dy = r.position().y - c.y, dz = r.position().z - c.z;
        return dx * dx + dy * dy + dz * dz;
    }

    @Test
    void whatAFilteringSourceReturnsIsWithinTheRadius() {
        for (var entry : FILTERING.entrySet()) {
            var rng = new Random(17L);
            long returned = 0;
            for (int population = 0; population < 20; population++) {
                var records = population(rng, "r", 1 + rng.nextInt(300));
                var ghosts = population(rng, "g", rng.nextInt(100));
                var source = entry.getValue().apply(records, ghosts);
                var name = entry.getKey().getSimpleName() + ", population " + population;
                assertTrue(source.filtersByRadius(), name);
                for (int q = 0; q < 50; q++) {
                    var c = new Point3f(rng.nextFloat() * 100f, rng.nextFloat() * 100f, rng.nextFloat() * 100f);
                    // The radius at, and one float below, the distance to a record: the edge of the predicate.
                    float exact = (float) Math.sqrt(distanceSquared(records.get(rng.nextInt(records.size())), c));
                    for (float radius : new float[] { exact, Math.nextDown(exact), 1f + rng.nextFloat() * 40f }) {
                        for (var result : List.of(source.within(c, radius), source.withinInIdOrder(c, radius))) {
                            for (var r : result) {
                                assertTrue(distanceSquared(r, c) <= radius * radius,
                                           name + ": " + r.id() + " is beyond radius " + radius + " from " + c);
                                returned++;
                            }
                        }
                    }
                }
            }
            assertTrue(returned > 10_000, entry.getKey().getSimpleName() + " returned only " + returned);
        }
    }

    /**
     * Walks this module's main classes (the directory {@link Perception} was loaded from) for sources that override
     * {@code filtersByRadius}. A lambda or a method reference cannot override it. Sources in other modules are not seen.
     */
    @Test
    void everySourceThatOverridesFiltersByRadiusIsHeldToTheContract() throws Exception {
        var root = Path.of(Perception.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        assertTrue(Files.isDirectory(root), "the main classes are expected in a directory, not " + root);
        List<String> names;
        try (var files = Files.walk(root)) {
            names = files.map(f -> root.relativize(f).toString())
                         .filter(f -> f.endsWith(".class") && !f.endsWith("-info.class"))
                         .map(f -> f.substring(0, f.length() - ".class".length()).replace('\\', '/').replace('/', '.'))
                         .toList();
        }
        var sources = new TreeSet<String>();
        var overriding = new TreeSet<String>();
        for (var name : names) {
            // Loaded, not initialised. A class that does not load fails the test rather than being passed over.
            var type = Class.forName(name, false, Perception.class.getClassLoader());
            if (type.isInterface() || !Perception.Source.class.isAssignableFrom(type)) {
                continue;
            }
            sources.add(name);
            if (type.getMethod("filtersByRadius").getDeclaringClass() != Perception.Source.class) {
                overriding.add(name);
            }
        }
        System.out.println("Source census: " + names.size() + " classes examined under " + root + ", sources " + sources
                           + ", overriding filtersByRadius " + overriding);
        assertEquals(new TreeSet<>(FILTERING.keySet().stream().map(Class::getName).toList()), overriding,
                     "the sources that override filtersByRadius are the ones held to the contract above");
    }
}
