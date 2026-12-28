/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityIDGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for event emission from AdaptiveForest operations.
 *
 * Verifies that forest lifecycle events are emitted correctly
 * during subdivision and tree creation.
 */
class AdaptiveForestEventEmissionTest {

    private AdaptiveForest<MortonKey, LongEntityID, Object> forest;
    private final List<ForestEvent> receivedEvents = new ArrayList<>();
    private final AtomicInteger treeAddedCount = new AtomicInteger(0);
    private final AtomicInteger treeSubdividedCount = new AtomicInteger(0);

    @BeforeEach
    void setUp() {
        var forestConfig = ForestConfig.defaultConfig();
        var adaptationConfig = AdaptiveForest.AdaptationConfig.builder()
            .maxEntitiesPerTree(100)
            .subdivisionStrategy(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.TETRAHEDRAL)
            .build();

        // Create a simple ID generator for LongEntityID
        EntityIDGenerator<LongEntityID> idGenerator = new EntityIDGenerator<>() {
            private final AtomicInteger counter = new AtomicInteger(0);

            @Override
            public LongEntityID generateID() {
                return new LongEntityID(counter.incrementAndGet());
            }
        };

        forest = new AdaptiveForest<>(forestConfig, adaptationConfig, idGenerator, "test-forest-1");

        // Add event listener
        forest.addEventListener(event -> {
            receivedEvents.add(event);
            if (event instanceof ForestEvent.TreeAdded) {
                treeAddedCount.incrementAndGet();
            } else if (event instanceof ForestEvent.TreeSubdivided) {
                treeSubdividedCount.incrementAndGet();
            }
        });
    }

    @AfterEach
    void tearDown() {
        if (forest != null) {
            forest.shutdown();
        }
        receivedEvents.clear();
        treeAddedCount.set(0);
        treeSubdividedCount.set(0);
    }

    @Test
    void testEventListenerRegistration() {
        var eventCount = new AtomicInteger(0);
        ForestEventListener listener = event -> eventCount.incrementAndGet();

        forest.addEventListener(listener);
        addTree();
        assertEquals(1, eventCount.get(), "a registered listener hears of an added tree");

        forest.removeEventListener(listener);
        addTree();
        assertEquals(1, eventCount.get(), "a removed listener hears nothing");
    }

    @Test
    void testTreeAddedEventEmitted() {
        assertEquals(0, treeAddedCount.get(), "No events should be emitted yet");

        var treeId = addTree();

        assertEquals(1, treeAddedCount.get());
        var added = assertInstanceOf(ForestEvent.TreeAdded.class, receivedEvents.get(0));
        assertEquals(treeId, added.treeId());
    }

    @Test
    void testMultipleListenersReceiveSameEvent() {
        var count1 = new AtomicInteger(0);
        var count2 = new AtomicInteger(0);

        ForestEventListener listener1 = event -> count1.incrementAndGet();
        ForestEventListener listener2 = event -> count2.incrementAndGet();

        forest.addEventListener(listener1);
        forest.addEventListener(listener2);

        addTree();

        assertEquals(1, count1.get());
        assertEquals(1, count2.get());
    }

    @Test
    void testBadListenerDoesNotCrashForest() {
        // Add a listener that throws exception
        ForestEventListener badListener = event -> {
            throw new RuntimeException("Intentional test exception");
        };

        var goodCount = new AtomicInteger(0);
        ForestEventListener goodListener = event -> goodCount.incrementAndGet();

        forest.addEventListener(badListener);
        forest.addEventListener(goodListener);

        // The exception is caught and logged: the tree is added and the next listener still hears of it
        assertDoesNotThrow(this::addTree);
        assertEquals(1, goodCount.get());
    }

    // Forest ID testing is covered by integration tests

    @Test
    void testListenerRemoval() {
        var count = new AtomicInteger(0);
        ForestEventListener listener = event -> count.incrementAndGet();

        forest.addEventListener(listener);
        forest.removeEventListener(listener);
        addTree();

        // After removal, listener should not receive events
        assertEquals(0, count.get());
    }

    @Test
    void testNullListenerHandling() {
        // Adding null listener should not throw
        assertDoesNotThrow(() -> forest.addEventListener(null));
        assertDoesNotThrow(() -> forest.removeEventListener(null));

        addTree();
        assertEquals(1, treeAddedCount.get(), "events still reach the other listeners");
    }

    private String addTree() {
        return forest.addTree(new Octree<LongEntityID, Object>(new SequentialLongIDGenerator()));
    }
}
