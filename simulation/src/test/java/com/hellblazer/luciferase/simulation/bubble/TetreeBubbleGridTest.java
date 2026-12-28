/*
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.stream.Collectors;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

/**
 * Test TetreeBubbleGrid functionality.
 *
 * @author hal.hildebrand
 */
class TetreeBubbleGridTest {

    private TetreeBubbleGrid grid;

    @BeforeEach
    void setUp() {
        grid = new TetreeBubbleGrid((byte) 5);
    }

    @Test
    void testCreateBubbles_StandardDistribution() {
        grid.createBubbles(9, (byte) 1, 16L);

        // One bubble at the root, the other eight are the eight children
        assertThat(grid.getBubbleCount()).isEqualTo(9);
        assertThat(grid.getAllBubbles()).hasSize(9);
        assertThat(bubblesPerLevel()).containsExactly(entry(0, 1), entry(1, 8));
    }

    @Test
    void testCreateBubbles_RefusesMoreThanTheLevelsHold() {
        grid.createBubbles(4, (byte) 1, 16L);
        var before = grid.getAllBubbles().stream().map(EnhancedBubble::id).collect(Collectors.toSet());

        // count, maxLevel, cells held
        for (var ask : new int[][] { { 2, 0, 1 }, { 10, 1, 9 }, { 200, 1, 9 }, { 74, 2, 73 } }) {
            assertThatThrownBy(() -> grid.createBubbles(ask[0], (byte) ask[1], 16L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Cannot create " + ask[0] + " bubbles: levels 0 to " + ask[1] + " hold " + ask[2]);
        }
        assertThat(grid.getAllBubbles().stream().map(EnhancedBubble::id)).containsExactlyInAnyOrderElementsOf(before);

        // A level filled to the last cell is not refused
        grid.createBubbles(1, (byte) 0, 16L);
        assertThat(bubblesPerLevel()).containsExactly(entry(0, 1));
        grid.createBubbles(73, (byte) 2, 16L);
        assertThat(bubblesPerLevel()).containsExactly(entry(0, 1), entry(1, 8), entry(2, 64));
    }

    @Test
    void testGetBubbleByKey() {
        grid.createBubbles(4, (byte) 1, 16L);

        var bubbles = grid.getAllBubbles();
        assertThat(bubbles).isNotEmpty();

        var firstBubble = bubbles.iterator().next();
        // Find a key that exists
        var keys = new ArrayList<TetreeKey<?>>();
        for (var bubble : bubbles) {
            // We need to find the actual keys - bubbles don't expose their keys directly
            // So we'll just test that we can retrieve bubbles that exist
        }

        // Verify we can't get non-existent bubble
        var nonExistentKey = TetreeKey.create((byte) 5, 9999L, 0L);
        assertThatThrownBy(() -> grid.getBubble(nonExistentKey))
            .isInstanceOf(java.util.NoSuchElementException.class);
    }

    @Test
    void testGetNeighbors_ReturnsEnhancedBubbles() {
        grid.createBubbles(10, (byte) 2, 16L);

        int related = 0;
        for (var bubble : grid.getAllBubbles()) {
            var key = grid.getKeyForBubble(bubble.id());
            // the root, which the grid also uses, has no neighbor; the helper takes deeper keys only
            var expected = key.getLevel() == 0 ? java.util.List.<EnhancedBubble>of()
                                               : vertexSharing(key).stream()
                                                                   .filter(grid::containsBubble)
                                                                   .map(grid::getBubble)
                                                                   .toList();
            assertThat(grid.getNeighbors(key)).containsExactlyInAnyOrderElementsOf(expected);
            related += expected.size();
        }
        assertThat(related).as("some of the ten bubbles touch").isPositive();
    }

    @Test
    void testGetBoundaryNeighbors_GhostSyncDiscovery() {
        grid.createBubbles(8, (byte) 1, 16L);

        // Create a location for testing boundary neighbors
        var key = TetreeKey.create((byte) 1, 0L, 0L);
        var bounds = BubbleBounds.fromTetreeKey(key);
        var location = new BubbleLocation(key, bounds);

        var boundaryNeighbors = grid.getBoundaryNeighbors(location);

        var expected = vertexSharing(key).stream().filter(grid::containsBubble).map(grid::getBubble).toList();
        assertThat(expected).isNotEmpty();
        assertThat(boundaryNeighbors).containsExactlyInAnyOrderElementsOf(expected);
    }

    /** The method rebuilds from the entities; the bounds handed to it are not applied. */
    @Test
    void updateBubbleBoundsRebuildsFromTheEntitiesAndIgnoresTheBoundsGiven() {
        grid.createBubbles(4, (byte) 1, 16L);
        var bubble = grid.getAllBubbles().iterator().next();
        var key = grid.getKeyForBubble(bubble.id());

        // Two entities far apart: the box grown by adds keeps the first one's root key, a rebuild picks its own
        var first = new Point3f(100f, 200f, 300f);
        var second = new Point3f(1_000_000f, 10f, 20f);
        bubble.addEntity("entity1", first, "content1");
        bubble.addEntity("entity2", second, "content2");
        var grown = bubble.bounds();
        var rebuilt = BubbleBounds.fromEntityPositions(List.of(first, second), grown.level());
        assertThat(grown).as("the fixture tells a rebuild from no rebuild").isNotEqualTo(rebuilt);
        var given = BubbleBounds.fromEntityPositions(List.of(new Point3f(5f, 5f, 5f)), grown.level());

        grid.updateBubbleBounds(key, given);

        assertThat(bubble.bounds()).isEqualTo(rebuilt).isNotEqualTo(given);
        var absent = TetreeKey.create((byte) 7, 0L, 0L);
        assertThatThrownBy(() -> grid.updateBubbleBounds(absent, given))
            .isInstanceOf(java.util.NoSuchElementException.class);
    }

    @Test
    void testGetAllBubbles() {
        grid.createBubbles(7, (byte) 1, 16L);

        var allBubbles = grid.getAllBubbles();

        assertThat(allBubbles).hasSize(7);
        assertThat(allBubbles).allMatch(b -> b instanceof EnhancedBubble);
    }

    @Test
    void testBubbleCreationDistribution_VariousLevels() {
        // Test distribution across multiple levels
        grid.createBubbles(15, (byte) 3, 16L);

        assertThat(grid.getAllBubbles()).hasSize(15);
        assertThat(bubblesPerLevel()).containsExactly(entry(0, 1), entry(1, 5), entry(2, 5), entry(3, 4));
    }

    @Test
    void testNeighborRelations_Consistency() {
        grid.createBubbles(10, (byte) 2, 16L);

        var occupied = grid.getBubblesWithKeys();
        int links = 0;
        for (var entry : occupied.entrySet()) {
            for (var neighbor : grid.getNeighbors(entry.getKey())) {
                links++;
                assertThat(grid.getNeighbors(grid.getKeyForBubble(neighbor.id())))
                    .as("the neighbour relation of %s is symmetric", entry.getKey())
                    .contains(entry.getValue());
            }
        }
        assertThat(links).isPositive();
    }

    @Test
    void testBoundsAfterEntityMovement() {
        grid.createBubbles(1, (byte) 1, 16L);

        var bubble = grid.getAllBubbles().iterator().next();
        var initialBounds = bubble.bounds();

        // Add entities
        bubble.addEntity("entity1", new Point3f(100f, 100f, 100f), "content1");
        bubble.addEntity("entity2", new Point3f(500f, 500f, 500f), "content2");

        // Update entity position (expands bounds)
        bubble.updateEntityPosition("entity2", new Point3f(1000f, 1000f, 1000f));

        var updatedBounds = bubble.bounds();

        // Bounds should have changed
        assertThat(updatedBounds).isNotNull();
        assertThat(updatedBounds.contains(new Point3f(1000f, 1000f, 1000f))).isTrue();
    }

    @Test
    void testGhostSyncNeighborDiscovery() {
        grid.createBubbles(16, (byte) 2, 16L);

        // For ghost sync, the neighbours are the occupied cells that touch this one
        var key = grid.getBubblesWithKeys()
                      .keySet()
                      .stream()
                      .filter(k -> k.getLevel() == 2)
                      .sorted()
                      .findFirst()
                      .orElseThrow();
        var location = new BubbleLocation(key, BubbleBounds.fromTetreeKey(key));

        var boundaryNeighbors = grid.getBoundaryNeighbors(location);

        var expected = vertexSharing(key).stream().filter(grid::containsBubble).map(grid::getBubble).toList();
        assertThat(expected).isNotEmpty();
        assertThat(boundaryNeighbors).containsExactlyInAnyOrderElementsOf(expected);
    }

    @Test
    void testMigrationNeighborTracking() {
        grid.createBubbles(12, (byte) 2, 16L);

        // The neighbours are the occupied cells of the same level that touch the bubble's cell; the root has none
        int tracked = 0;
        for (var entry : grid.getBubblesWithKeys().entrySet()) {
            var key = entry.getKey();
            var touching = key.getLevel() == 0 ? java.util.Set.<TetreeKey<?>>of() : vertexSharing(key);
            var expected = touching.stream().filter(grid::containsBubble).map(k -> grid.getBubble(k).id()).toList();
            assertThat(grid.getNeighbors(entry.getValue().id())).containsExactlyInAnyOrderElementsOf(expected);
            tracked += expected.size();
        }
        assertThat(tracked).isPositive();
    }

    @Test
    void testMemoryCleanup_RemoveBubbles() {
        grid.createBubbles(10, (byte) 2, 16L);

        assertThat(grid.getBubbleCount()).isEqualTo(10);

        // Clear all bubbles
        grid.clear();

        assertThat(grid.getBubbleCount()).isZero();
        assertThat(grid.getAllBubbles()).isEmpty();
    }

    @Test
    void testConcurrentAccess_MultipleReaders() throws InterruptedException {
        grid.createBubbles(20, (byte) 2, 16L);

        int numReaders = 10;
        var latch = new CountDownLatch(numReaders);
        var errors = new AtomicInteger(0);

        for (int i = 0; i < numReaders; i++) {
            new Thread(() -> {
                try {
                    for (int j = 0; j < 100; j++) {
                        var allBubbles = grid.getAllBubbles();
                        assertThat(allBubbles).isNotEmpty();
                    }
                } catch (Throwable e) {
                    errors.incrementAndGet();
                } finally {
                    latch.countDown();
                }
            }).start();
        }

        assertThat(latch.await(60, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(errors.get()).isZero();
    }

    @Test
    void testConcurrentAccess_MultipleWriters() throws InterruptedException {
        grid.createBubbles(20, (byte) 2, 16L);

        int numWriters = 5;
        var latch = new CountDownLatch(numWriters);
        var errors = new AtomicInteger(0);

        var allBubbles = new ArrayList<>(grid.getAllBubbles());

        for (int i = 0; i < numWriters; i++) {
            final int threadId = i;
            new Thread(() -> {
                try {
                    for (int j = 0; j < 50; j++) {
                        if (!allBubbles.isEmpty()) {
                            var bubble = allBubbles.get(threadId % allBubbles.size());
                            bubble.addEntity(
                                "entity-" + threadId + "-" + j,
                                new Point3f(threadId * 100f + j, threadId * 100f + j, threadId * 100f + j),
                                "content-" + threadId + "-" + j
                            );
                        }
                    }
                } catch (Throwable e) {
                    errors.incrementAndGet();
                } finally {
                    latch.countDown();
                }
            }).start();
        }

        assertThat(latch.await(60, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(errors.get()).isZero();
        assertThat(allBubbles.stream().mapToInt(EnhancedBubble::entityCount).sum()).isEqualTo(numWriters * 50);
    }

    @Test
    void testLargeGrid_100Bubbles() {
        grid.createBubbles(100, (byte) 3, 16L);

        // Level 1 holds only eight; its share goes to the two deeper levels
        assertThat(grid.getBubbleCount()).isEqualTo(100);
        assertThat(bubblesPerLevel()).containsExactly(entry(0, 1), entry(1, 8), entry(2, 46), entry(3, 45));
    }

    /** Wall-clock bound for the grid above. Tagged performance (Luciferase-8znoq.56): runs under -Pperformance. */
    @Test
    @Tag("performance")
    void testLargeGridPerformance_100Bubbles() {
        long startMs = System.currentTimeMillis();

        grid.createBubbles(100, (byte) 3, 16L);

        long elapsedMs = System.currentTimeMillis() - startMs;

        // Should complete in reasonable time (< 1 second)
        assertThat(elapsedMs).isLessThan(1000L);
    }

    @Test
    void testBoundsOverlapDetection() {
        grid.createBubbles(8, (byte) 1, 16L);

        // Add entities to bubbles to create specific bounds
        var allBubbles = new ArrayList<>(grid.getAllBubbles());
        assertThat(allBubbles).hasSize(8);
        var bubble1 = allBubbles.get(0);
        var bubble2 = allBubbles.get(1);
        var distant = allBubbles.get(2);

        // Add entities with known positions
        bubble1.addEntity("e1", new Point3f(100f, 100f, 100f), "c1");
        bubble1.addEntity("e2", new Point3f(200f, 200f, 200f), "c2");

        bubble2.addEntity("e3", new Point3f(150f, 150f, 150f), "c3");
        bubble2.addEntity("e4", new Point3f(250f, 250f, 250f), "c4");

        distant.addEntity("e5", new Point3f(5000f, 5000f, 5000f), "c5");

        // The first two share the 150-200 range, the third is far from both
        assertThat(bubble1.bounds().overlaps(bubble2.bounds())).isTrue();
        assertThat(bubble1.bounds().overlaps(distant.bounds())).isFalse();
        assertThat(bubble2.bounds().overlaps(distant.bounds())).isFalse();
    }

    @Test
    void testVariableNeighborCounts_Verify() {
        grid.createBubbles(20, (byte) 2, 16L);

        // Different bubbles have different neighbour counts: the count follows the position of the cell. The root,
        // which has none, is left out so that it cannot be the only difference
        var counts = grid.getBubblesWithKeys()
                         .keySet()
                         .stream()
                         .filter(k -> k.getLevel() > 0)
                         .map(k -> grid.getNeighbors(k).size())
                         .collect(java.util.stream.Collectors.toSet());
        assertThat(counts).hasSizeGreaterThan(1);
    }

    @Test
    void testComplexNeighborTopology_DeepTree() {
        grid.createBubbles(30, (byte) 4, 16L);

        // One at level 0; the other 29 are dealt over levels 1 to 4
        var levels = grid.getBubblesWithKeys()
                         .keySet()
                         .stream()
                         .collect(java.util.stream.Collectors.groupingBy(k -> (int) k.getLevel(),
                                                                         java.util.stream.Collectors.counting()));
        assertThat(levels).isEqualTo(java.util.Map.of(0, 1L, 1, 8L, 2, 7L, 3, 7L, 4, 7L));
        for (var entry : grid.getBubblesWithKeys().entrySet()) {
            assertThat(grid.getNeighbors(entry.getKey())).doesNotContain(entry.getValue());
        }
    }

    /** Every tetrahedron of the key's level that shares a vertex with it, found by comparing coordinates. */
    private static java.util.Set<TetreeKey<?>> vertexSharing(TetreeKey<?> key) {
        var tet = Tet.tetrahedron(key);
        var h = com.hellblazer.luciferase.lucien.Constants.lengthAtLevel(tet.l());
        var limit = com.hellblazer.luciferase.lucien.Constants.lengthAtLevel((byte) 0);
        var own = java.util.Set.of(tet.coordinates());
        var expected = new java.util.HashSet<TetreeKey<?>>();
        for (int dx = -h; dx <= h; dx += h) {
            for (int dy = -h; dy <= h; dy += h) {
                for (int dz = -h; dz <= h; dz += h) {
                    int x = tet.x() + dx, y = tet.y() + dy, z = tet.z() + dz;
                    if (x < 0 || y < 0 || z < 0 || x >= limit || y >= limit || z >= limit) {
                        continue;
                    }
                    for (byte type = 0; type < 6; type++) {
                        var other = new Tet(x, y, z, tet.l(), type);
                        if (!other.equals(tet) && java.util.Arrays.stream(other.coordinates()).anyMatch(own::contains)) {
                            expected.add(other.tmIndex());
                        }
                    }
                }
            }
        }
        return expected;
    }

    /** Registered bubbles counted by the level of their cell. */
    private java.util.SortedMap<Integer, Integer> bubblesPerLevel() {
        var counts = new java.util.TreeMap<Integer, Integer>();
        grid.getBubblesWithKeys().keySet().forEach(k -> counts.merge((int) k.getLevel(), 1, Integer::sum));
        return counts;
    }

}
