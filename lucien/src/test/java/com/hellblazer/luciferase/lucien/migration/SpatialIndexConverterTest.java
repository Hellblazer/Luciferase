/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.lucien.migration;

import org.slf4j.LoggerFactory;
import ch.qos.logback.core.read.ListAppender;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.Level;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for SpatialIndexConverter
 */
public class SpatialIndexConverterTest {

    @Test
    public void testOctreeToTetreeConversion() {
        var idGenerator = new SequentialLongIDGenerator();
        var octree = createSampleOctree(idGenerator);

        // Get original stats
        var originalEntityCount = octree.entityCount();
        var originalNodeCount = octree.nodeCount();
        var originalEntities = octree.getEntitiesWithPositions();

        // Convert to Tetree
        var tetree = SpatialIndexConverter.octreeToTetree(octree, idGenerator);

        // Verify conversion
        assertNotNull(tetree);
        assertEquals(originalEntityCount, tetree.entityCount(), "Entity count should match");

        // Verify all entities were transferred
        for (var entry : originalEntities.entrySet()) {
            var entityId = entry.getKey();
            var position = entry.getValue();

            assertTrue(tetree.containsEntity(entityId),
                      "Tetree should contain entity " + entityId);

            var tetreePos = tetree.getEntityPosition(entityId);
            assertNotNull(tetreePos, "Position should not be null");
            assertEquals(position.x, tetreePos.x, 0.001f);
            assertEquals(position.y, tetreePos.y, 0.001f);
            assertEquals(position.z, tetreePos.z, 0.001f);

            // Verify content
            var originalContent = octree.getEntity(entityId);
            var tetreeContent = tetree.getEntity(entityId);
            assertEquals(originalContent, tetreeContent, "Content should match");
        }

        System.out.println("Octree to Tetree conversion:");
        System.out.println("Original nodes: " + originalNodeCount);
        System.out.println("Tetree nodes: " + tetree.nodeCount());
        System.out.println("Entities transferred: " + originalEntityCount);
    }

    @Test
    public void testTetreeToOctreeConversion() {
        var idGenerator = new SequentialLongIDGenerator();
        var tetree = createSampleTetree(idGenerator);

        // Get original stats
        var originalEntityCount = tetree.entityCount();
        var originalNodeCount = tetree.nodeCount();
        var originalEntities = tetree.getEntitiesWithPositions();

        // Convert to Octree
        var octree = SpatialIndexConverter.tetreeToOctree(tetree, idGenerator);

        // Verify conversion
        assertNotNull(octree);
        assertEquals(originalEntityCount, octree.entityCount(), "Entity count should match");

        // Verify all entities were transferred
        for (var entry : originalEntities.entrySet()) {
            var entityId = entry.getKey();
            var position = entry.getValue();

            assertTrue(octree.containsEntity(entityId),
                      "Octree should contain entity " + entityId);

            var octreePos = octree.getEntityPosition(entityId);
            assertNotNull(octreePos, "Position should not be null");
            assertEquals(position.x, octreePos.x, 0.001f);
            assertEquals(position.y, octreePos.y, 0.001f);
            assertEquals(position.z, octreePos.z, 0.001f);

            // Verify content
            var originalContent = tetree.getEntity(entityId);
            var octreeContent = octree.getEntity(entityId);
            assertEquals(originalContent, octreeContent, "Content should match");
        }

        System.out.println("\nTetree to Octree conversion:");
        System.out.println("Original nodes: " + originalNodeCount);
        System.out.println("Octree nodes: " + octree.nodeCount());
        System.out.println("Entities transferred: " + originalEntityCount);
    }

    @Test
    public void testRoundTripConversion() {
        var idGenerator = new SequentialLongIDGenerator();
        var originalOctree = createSampleOctree(idGenerator);

        // Convert Octree -> Tetree -> Octree
        var tetree = SpatialIndexConverter.octreeToTetree(originalOctree, idGenerator);
        var finalOctree = SpatialIndexConverter.tetreeToOctree(tetree, idGenerator);

        // Verify round trip preserves data
        assertEquals(originalOctree.entityCount(), finalOctree.entityCount());

        var originalEntities = originalOctree.getEntitiesWithPositions();
        var finalEntities = finalOctree.getEntitiesWithPositions();

        assertEquals(originalEntities.size(), finalEntities.size());

        for (var entry : originalEntities.entrySet()) {
            var entityId = entry.getKey();
            var originalPos = entry.getValue();
            var finalPos = finalEntities.get(entityId);

            assertNotNull(finalPos);
            assertEquals(originalPos.x, finalPos.x, 0.001f);
            assertEquals(originalPos.y, finalPos.y, 0.001f);
            assertEquals(originalPos.z, finalPos.z, 0.001f);

            var originalContent = originalOctree.getEntity(entityId);
            var finalContent = finalOctree.getEntity(entityId);
            assertEquals(originalContent, finalContent);
        }
    }

    @Test
    public void testConversionWithProgress() {
        var idGenerator = new SequentialLongIDGenerator();
        var octree = createLargeOctree(idGenerator, 1000);

        var progressUpdates = new ArrayList<String>();

        var progressCallback = new SpatialIndexConverter.ProgressCallback() {
            @Override
            public void onProgress(int processed, int total) {
                progressUpdates.add(String.format("Progress: %d/%d", processed, total));
            }

            @Override
            public void onComplete(int total) {
                progressUpdates.add(String.format("Complete: %d entities", total));
            }
        };

        var result = SpatialIndexConverter.convertWithProgress(
            octree,
            SpatialIndexConverter.SpatialIndexType.TETREE,
            idGenerator,
            progressCallback
        );

        assertNotNull(result);
        assertTrue(result instanceof Tetree);
        assertFalse(progressUpdates.isEmpty(), "Should have progress updates");
        assertTrue(progressUpdates.get(progressUpdates.size() - 1).startsWith("Complete:"));

        System.out.println("\nProgress updates received: " + progressUpdates.size());
    }

    @Test
    public void testBatchConversion() {
        var idGenerator = new SequentialLongIDGenerator();

        // Create batch entity data
        var entities = new ArrayList<SpatialIndexConverter.EntityData<LongEntityID, String>>();
        for (int i = 0; i < 100; i++) {
            var id = idGenerator.generateID();
            var pos = new Point3f(
                (float) (Math.random() * 1000),
                (float) (Math.random() * 1000),
                (float) (Math.random() * 1000)
            );
            entities.add(new SpatialIndexConverter.EntityData<>(
                id, pos, (byte) 3, "Entity " + i
            ));
        }

        // Convert to Octree
        var octree = (Octree<LongEntityID, String>) SpatialIndexConverter.batchConvert(
            entities,
            null, // source type not used for batch convert
            SpatialIndexConverter.SpatialIndexType.OCTREE,
            idGenerator,
            (byte) 5,
            10
        );

        assertNotNull(octree);
        assertEquals(100, octree.entityCount());

        // Convert to Tetree
        var tetree = (Tetree<LongEntityID, String>) SpatialIndexConverter.batchConvert(
            entities,
            null, // source type not used for batch convert
            SpatialIndexConverter.SpatialIndexType.TETREE,
            idGenerator,
            (byte) 5,
            10
        );

        assertNotNull(tetree);
        assertEquals(100, tetree.entityCount());
    }

    @Test
    public void testEmptyIndexConversion() {
        var idGenerator = new SequentialLongIDGenerator();
        var emptyOctree = new Octree<LongEntityID, String>(idGenerator);

        var tetree = SpatialIndexConverter.octreeToTetree(emptyOctree, idGenerator);

        assertNotNull(tetree);
        assertEquals(0, tetree.entityCount());
        assertEquals(0, tetree.nodeCount());
    }

    @Test
    public void testConversionPerformance() {
        var idGenerator = new SequentialLongIDGenerator();
        var size = 10000;
        var octree = createLargeOctree(idGenerator, size);

        var startTime = System.currentTimeMillis();
        var tetree = SpatialIndexConverter.octreeToTetree(octree, idGenerator);
        var conversionTime = System.currentTimeMillis() - startTime;

        System.out.println("\nPerformance test:");
        System.out.println("Entities: " + size);
        System.out.println("Conversion time: " + conversionTime + "ms");
        System.out.println("Rate: " + (size * 1000.0 / conversionTime) + " entities/sec");

        assertEquals(size, tetree.entityCount());
    }

    // ---- an entity without content is an entity (Luciferase-nojc7) ----

    @Test
    public void testEntityWithoutContentIsConverted() {
        var idGenerator = new SequentialLongIDGenerator();
        var source = new Octree<LongEntityID, String>(idGenerator, 5, (byte) 4);
        var real = source.insert(new Point3f(50, 50, 50), (byte) 2, "present");
        var bare = source.insert(new Point3f(80, 80, 80), (byte) 2, null);

        var tetree = SpatialIndexConverter.octreeToTetree(source, idGenerator);

        assertEquals(2, tetree.entityCount());
        assertTrue(tetree.containsEntity(bare), "the entity without content must survive conversion");
        assertNull(tetree.getEntity(bare));
        assertEquals("present", tetree.getEntity(real));
    }

    @Test
    public void testEntityWithoutContentIsConvertedToTetreeWithProgress() {
        var idGenerator = new SequentialLongIDGenerator();
        var source = new Octree<LongEntityID, String>(idGenerator, 5, (byte) 4);
        var bare = source.insert(new Point3f(80, 80, 80), (byte) 2, null);

        var converted = (Tetree<LongEntityID, String>) SpatialIndexConverter.<LongEntityID, String>convertWithProgress(
        source, SpatialIndexConverter.SpatialIndexType.TETREE, idGenerator, null);

        assertTrue(converted.containsEntity(bare));
    }

    @Test
    public void testEntityWithoutContentIsConvertedToOctreeWithProgress() {
        var idGenerator = new SequentialLongIDGenerator();
        var source = new Tetree<LongEntityID, String>(idGenerator, 5, (byte) 4);
        var bare = source.insert(new Point3f(80, 80, 80), (byte) 2, null);

        var converted = (Octree<LongEntityID, String>) SpatialIndexConverter.<LongEntityID, String>convertWithProgress(
        source, SpatialIndexConverter.SpatialIndexType.OCTREE, idGenerator, null);

        assertTrue(converted.containsEntity(bare));
    }

    // ---- Bead .17: spanning entity must be preserved at all source levels ----

    @Test
    public void testSpanningEntityPreservedAcrossConversion() {
        // Insert the same entity at two different levels (simulating a spanning entity).
        // getEntityLocations() on the source will return both keys; after conversion the
        // target must also contain the entity at both levels.
        var idGenerator = new SequentialLongIDGenerator();
        var source = new Octree<LongEntityID, String>(idGenerator, 5, (byte) 6);

        // Insert at level 2 first to establish the entity
        var pos = new Point3f(100, 100, 100);
        var entityId = source.insert(pos, (byte) 2, "spanning");

        // Add the same entity at a second, deeper level to make it spanning.
        // AbstractSpatialIndex.insert(ID,pos,level,content) calls createOrUpdate + addLocation,
        // so the entity accumulates two location keys.
        source.insert(entityId, pos, (byte) 4, "spanning");

        var sourceLocations = source.getEntityLocations(entityId);
        assertTrue(sourceLocations.size() >= 2,
                   "Source must have >= 2 location keys for the spanning entity (got " + sourceLocations.size() + ")");

        var target = SpatialIndexConverter.octreeToTetree(source, idGenerator);

        // Entity must be present in target
        assertTrue(target.containsEntity(entityId), "Spanning entity must survive conversion");

        // Target must also carry all source levels
        var targetLocations = target.getEntityLocations(entityId);
        assertEquals(sourceLocations.size(), targetLocations.size(),
                     "Target must preserve all spanning levels. source=" + sourceLocations.size()
                     + " target=" + targetLocations.size());

        // The set of levels must match exactly
        var sourceLevels = sourceLocations.stream()
                                          .map(k -> (int) k.getLevel())
                                          .collect(java.util.stream.Collectors.toSet());
        var targetLevels = targetLocations.stream()
                                          .map(k -> (int) k.getLevel())
                                          .collect(java.util.stream.Collectors.toSet());
        assertEquals(sourceLevels, targetLevels, "Target spanning levels must match source spanning levels");
    }

    // ---- Bead .128: clock injection for deterministic conversion duration ----

    /**
     * Verifies that the clock given to a conversion is honoured: the converter reads time from it and not from
     * {@link System#currentTimeMillis()}.  We use a counting wrapper to assert that
     * {@code currentTimeMillis()} is called at least twice (start + end) during the conversion.
     */
    @Test
    public void testInjectedClockIsUsedForConversionDuration() {
        var idGenerator = new SequentialLongIDGenerator();
        var octree = createSampleOctree(idGenerator);

        // A clock that counts how many times it is read and advances by 50ms on each call.
        var callCount = new java.util.concurrent.atomic.AtomicInteger(0);
        var time = new java.util.concurrent.atomic.AtomicLong(1000L);
        com.hellblazer.luciferase.common.time.Clock countingClock = () -> {
            callCount.incrementAndGet();
            return time.getAndAdd(50L);
        };

        // Conversion should succeed and use the injected clock.
        var tetree = SpatialIndexConverter.octreeToTetree(octree, idGenerator, countingClock);

        assertNotNull(tetree);
        // The converter calls clock.currentTimeMillis() twice: once for startTime, once for duration.
        assertTrue(callCount.get() >= 2,
                   "Injected clock must be called at least twice (start + end); got " + callCount.get());
        // Duration reported by the injected clock is 50ms (second call - first call = 1050-1000).
        // We cannot inspect the log value, but if the clock is used the count proves it.
        assertEquals(octree.entityCount(), tetree.entityCount(), "Conversion must be correct");
    }

    /**
     * Same as above for the tetreeToOctree direction.
     */
    @Test
    public void testInjectedClockIsUsedForTetreeToOctreeConversionDuration() {
        var idGenerator = new SequentialLongIDGenerator();
        var tetree = createSampleTetree(idGenerator);

        var callCount = new java.util.concurrent.atomic.AtomicInteger(0);
        var time = new java.util.concurrent.atomic.AtomicLong(2000L);
        com.hellblazer.luciferase.common.time.Clock countingClock = () -> {
            callCount.incrementAndGet();
            return time.getAndAdd(100L);
        };

        var octree = SpatialIndexConverter.tetreeToOctree(tetree, idGenerator, countingClock);

        assertNotNull(octree);
        assertTrue(callCount.get() >= 2,
                   "Injected clock must be called at least twice (start + end); got " + callCount.get());
        assertEquals(tetree.entityCount(), octree.entityCount(), "Conversion must be correct");
    }

    // ---- Bead .130: per-entity failures must surface to the caller ----

    /**
     * Verifies that when a per-entity migration fails (simulated by an Octree subclass that
     * throws during {@code getEntityLocations}), the converter throws
     * {@link SpatialIndexConverter.ConversionException} rather than silently returning a
     * partial result.  The exception message must contain the failure count and the error detail.
     */
    @Test
    public void testFailingEntitySurfacesAsConversionException() {
        var idGenerator = new SequentialLongIDGenerator();

        // An Octree subclass that throws for one specific entity during getEntityLocations,
        // simulating a per-entity failure inside migrateEntities.
        var throwingOctree = new ThrowingOctree(idGenerator);
        throwingOctree.insert(new Point3f(10, 10, 10), (byte) 2, "good-1");
        throwingOctree.insert(new Point3f(20, 20, 20), (byte) 2, "good-2");
        var badId = throwingOctree.insertBadEntity(new Point3f(50, 50, 50), (byte) 2, "will-fail");

        var ex = assertThrows(SpatialIndexConverter.ConversionException.class,
                              () -> SpatialIndexConverter.octreeToTetree(throwingOctree, idGenerator),
                              "ConversionException expected when a per-entity migration fails");

        // Message must mention the failure count and include the entity error detail.
        var msg = ex.getMessage();
        assertTrue(msg.contains("lost 1"), "Exception message must mention 1 lost entity; was: " + msg);
        assertTrue(msg.contains("of 3"), "Exception message must mention total=3; was: " + msg);
    }

    /**
     * Verifies that a fully clean conversion (no per-entity failures) does NOT throw.
     * Guards against the ConversionException check being too broad.
     */
    @Test
    public void testCleanConversionDoesNotThrow() {
        var idGenerator = new SequentialLongIDGenerator();
        var octree = createSampleOctree(idGenerator);

        // Must complete without exception.
        var tetree = assertDoesNotThrow(() -> SpatialIndexConverter.octreeToTetree(octree, idGenerator),
                                        "Clean conversion must not throw ConversionException");
        assertEquals(10, tetree.entityCount(), "all ten sample entities are converted");
    }

    /**
     * Octree subclass that throws during {@code getEntityLocations} for one specific entity,
     * triggering the per-entity catch block inside {@code migrateEntities}.
     */
    private static class ThrowingOctree extends Octree<LongEntityID, String> {
        private LongEntityID badEntityId;

        ThrowingOctree(SequentialLongIDGenerator gen) {
            super(gen, 5, (byte) 4);
        }

        LongEntityID insertBadEntity(Point3f pos, byte level, String content) {
            badEntityId = insert(pos, level, content);
            return badEntityId;
        }

        @Override
        public java.util.Set<MortonKey> getEntityLocations(LongEntityID entityId) {
            if (entityId.equals(badEntityId)) {
                throw new RuntimeException("Simulated per-entity failure for entity " + entityId);
            }
            return super.getEntityLocations(entityId);
        }
    }

    // ---- Bead Luciferase-f6di1: progress variants must honour .130 fail-loud contract ----

    /**
     * Verifies that octreeToTetreeWithProgress (called via convertWithProgress) throws
     * ConversionException when a per-entity migration fails — matching the .130 fail-loud
     * contract of the non-progress variant.
     */
    @Test
    public void testProgressVariantOctreeToTetreeThrowsOnFailure() {
        var idGenerator = new SequentialLongIDGenerator();

        var throwingOctree = new ThrowingOctree(idGenerator);
        throwingOctree.insert(new Point3f(10, 10, 10), (byte) 2, "good-1");
        throwingOctree.insert(new Point3f(20, 20, 20), (byte) 2, "good-2");
        throwingOctree.insertBadEntity(new Point3f(50, 50, 50), (byte) 2, "will-fail");

        var ex = assertThrows(SpatialIndexConverter.ConversionException.class,
                              () -> SpatialIndexConverter.convertWithProgress(
                                  throwingOctree,
                                  SpatialIndexConverter.SpatialIndexType.TETREE,
                                  idGenerator,
                                  null),
                              "ConversionException expected from progress variant when a per-entity migration fails (Luciferase-f6di1)");

        var msg = ex.getMessage();
        assertTrue(msg.contains("lost 1"), "Exception must mention 1 lost entity; was: " + msg);
        assertTrue(msg.contains("of 3"), "Exception must mention total=3; was: " + msg);
    }

    /**
     * Verifies that tetreeToOctreeWithProgress (called via convertWithProgress) throws
     * ConversionException when a per-entity migration fails — matching the .130 fail-loud
     * contract of the non-progress variant.
     */
    @Test
    public void testProgressVariantTetreeToOctreeThrowsOnFailure() {
        var idGenerator = new SequentialLongIDGenerator();

        var throwingTetree = new ThrowingTetree(idGenerator);
        throwingTetree.insert(new Point3f(10, 10, 10), (byte) 2, "good-1");
        throwingTetree.insert(new Point3f(20, 20, 20), (byte) 2, "good-2");
        throwingTetree.insertBadEntity(new Point3f(50, 50, 50), (byte) 2, "will-fail");

        var ex = assertThrows(SpatialIndexConverter.ConversionException.class,
                              () -> SpatialIndexConverter.convertWithProgress(
                                  throwingTetree,
                                  SpatialIndexConverter.SpatialIndexType.OCTREE,
                                  idGenerator,
                                  null),
                              "ConversionException expected from progress variant when a per-entity migration fails (Luciferase-f6di1)");

        var msg = ex.getMessage();
        assertTrue(msg.contains("lost 1"), "Exception must mention 1 lost entity; was: " + msg);
        assertTrue(msg.contains("of 3"), "Exception must mention total=3; was: " + msg);
    }

    /**
     * Verifies that clean progress-variant conversions do NOT throw.
     */
    @Test
    public void testCleanProgressConversionDoesNotThrow() {
        var idGenerator = new SequentialLongIDGenerator();
        var octree = createSampleOctree(idGenerator);

        var converted = assertDoesNotThrow(() -> SpatialIndexConverter.convertWithProgress(
                octree, SpatialIndexConverter.SpatialIndexType.TETREE, idGenerator, null),
            "Clean progress-variant conversion must not throw ConversionException (Luciferase-f6di1)");
        assertEquals(10, assertInstanceOf(Tetree.class, converted).entityCount(), "all ten sample entities are converted");
    }

    /**
     * Tetree subclass that throws during {@code getEntityLocations} for one specific entity,
     * triggering the per-entity catch block inside the progress-variant path.
     */
    private static class ThrowingTetree extends Tetree<LongEntityID, String> {
        private LongEntityID badEntityId;

        ThrowingTetree(SequentialLongIDGenerator gen) {
            super(gen, 5, (byte) 4);
        }

        LongEntityID insertBadEntity(Point3f pos, byte level, String content) {
            badEntityId = insert(pos, level, content);
            return badEntityId;
        }

        @Override
        public java.util.Set<com.hellblazer.luciferase.lucien.tetree.TetreeKey<? extends com.hellblazer.luciferase.lucien.tetree.TetreeKey<?>>> getEntityLocations(
                LongEntityID entityId) {
            if (entityId.equals(badEntityId)) {
                throw new RuntimeException("Simulated per-entity failure for entity " + entityId);
            }
            return super.getEntityLocations(entityId);
        }
    }

    // Helper methods

    private Octree<LongEntityID, String> createSampleOctree(SequentialLongIDGenerator idGenerator) {
        var octree = new Octree<LongEntityID, String>(idGenerator, 5, (byte) 4);

        // Add diverse points
        octree.insert(new Point3f(10, 10, 10), (byte) 3, "Near origin");
        octree.insert(new Point3f(100, 100, 100), (byte) 3, "Center");
        octree.insert(new Point3f(200, 200, 200), (byte) 3, "Far corner");
        octree.insert(new Point3f(50, 150, 75), (byte) 3, "Mixed 1");
        octree.insert(new Point3f(150, 50, 125), (byte) 3, "Mixed 2");

        // Add cluster
        for (int i = 0; i < 5; i++) {
            octree.insert(new Point3f(110 + i, 110 + i, 110 + i), (byte) 3, "Cluster " + i);
        }

        return octree;
    }

    private Tetree<LongEntityID, String> createSampleTetree(SequentialLongIDGenerator idGenerator) {
        var tetree = new Tetree<LongEntityID, String>(idGenerator, 5, (byte) 4);

        // Add diverse points
        tetree.insert(new Point3f(10, 10, 10), (byte) 3, "Near origin");
        tetree.insert(new Point3f(100, 100, 100), (byte) 3, "Center");
        tetree.insert(new Point3f(200, 200, 200), (byte) 3, "Far corner");
        tetree.insert(new Point3f(50, 150, 75), (byte) 3, "Mixed 1");
        tetree.insert(new Point3f(150, 50, 125), (byte) 3, "Mixed 2");

        // Add cluster
        for (int i = 0; i < 5; i++) {
            tetree.insert(new Point3f(110 + i, 110 + i, 110 + i), (byte) 3, "Cluster " + i);
        }

        return tetree;
    }

    private Octree<LongEntityID, String> createLargeOctree(SequentialLongIDGenerator idGenerator, int size) {
        var octree = new Octree<LongEntityID, String>(idGenerator, 10, (byte) 6);

        for (int i = 0; i < size; i++) {
            var x = (float) (Math.random() * 1000);
            var y = (float) (Math.random() * 1000);
            var z = (float) (Math.random() * 1000);
            octree.insert(new Point3f(x, y, z), (byte) 4, "Entity " + i);
        }

        return octree;
    }

    // ---- an entity gone from the source is not migrated, and not counted as migrated (Luciferase-7wzml.16) ----

    /** When a source loses an entity: before it is reached, or between the reading of its record and its locations. */
    private enum Loses { AFTER_THE_SNAPSHOT, AT_ITS_LOCATIONS }

    private static final int ENTITIES = 100;

    @Test
    public void testAnEntityGoneDuringConversionIsSkipped() {
        for (var when : Loses.values()) {
            var source = new LosingOctree(when);
            var victim = fill(source);
            source.victim = victim;
            var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(SpatialIndexConverter.class);
            var level = logger.getLevel();
            var appender = new ListAppender<ILoggingEvent>();
            appender.start();
            logger.setLevel(Level.INFO);
            logger.addAppender(appender);
            try {
                var tetree = SpatialIndexConverter.octreeToTetree(source, new SequentialLongIDGenerator());

                assertEquals(ENTITIES - 1, tetree.entityCount(), when::toString);
                assertFalse(tetree.containsEntity(victim), when::toString);
                var counted = "Total entities: 100, Successful: 99, Skipped (gone from the source): 1, Failed: 0";
                assertTrue(appender.list.stream().anyMatch(e -> e.getFormattedMessage().equals(counted)),
                           () -> when + ": " + appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList());
            } finally {
                logger.detachAppender(appender);
                logger.setLevel(level);
            }
        }
    }

    @Test
    public void testAnEntityGoneDuringConversionToTetreeWithProgressIsSkipped() {
        for (var when : Loses.values()) {
            var source = new LosingOctree(when);
            var victim = fill(source);
            source.victim = victim;
            var progress = new Progress();

            var tetree = (Tetree<LongEntityID, String>) SpatialIndexConverter.<LongEntityID, String>convertWithProgress(
            source, SpatialIndexConverter.SpatialIndexType.TETREE, new SequentialLongIDGenerator(), progress);

            assertEquals(ENTITIES - 1, tetree.entityCount(), when::toString);
            assertFalse(tetree.containsEntity(victim), when::toString);
            assertEquals(List.of(), progress.processed, () -> when + ": the hundredth was not processed");
        }
    }

    @Test
    public void testAnEntityGoneDuringConversionToOctreeWithProgressIsSkipped() {
        for (var when : Loses.values()) {
            var source = new LosingTetree(when);
            var victim = fill(source);
            source.victim = victim;
            var progress = new Progress();

            var octree = (Octree<LongEntityID, String>) SpatialIndexConverter.<LongEntityID, String>convertWithProgress(
            source, SpatialIndexConverter.SpatialIndexType.OCTREE, new SequentialLongIDGenerator(), progress);

            assertEquals(ENTITIES - 1, octree.entityCount(), when::toString);
            assertFalse(octree.containsEntity(victim), when::toString);
            assertEquals(List.of(), progress.processed, () -> when + ": the hundredth was not processed");
        }
    }

    /** Put {@link #ENTITIES} entities in {@code source} and answer with the last. */
    private static LongEntityID fill(com.hellblazer.luciferase.lucien.SpatialIndex<?, LongEntityID, String> source) {
        LongEntityID last = null;
        for (var i = 0; i < ENTITIES; i++) {
            last = source.insert(new Point3f(100 + 40 * i, 100, 100), (byte) 10, "entity " + i);
        }
        return last;
    }

    private static final class Progress implements SpatialIndexConverter.ProgressCallback {
        private final List<Integer> processed = new ArrayList<>();

        @Override
        public void onProgress(int count, int total) {
            processed.add(count);
        }

        @Override
        public void onComplete(int total) {
        }
    }

    private static final class LosingOctree extends Octree<LongEntityID, String> {
        private final Loses  when;
        private LongEntityID victim;

        LosingOctree(Loses when) {
            super(new SequentialLongIDGenerator());
            this.when = when;
        }

        @Override
        public Map<LongEntityID, Point3f> getEntitiesWithPositions() {
            var snapshot = super.getEntitiesWithPositions();
            if (when == Loses.AFTER_THE_SNAPSHOT) {
                removeEntity(victim);
            }
            return snapshot;
        }

        @Override
        public java.util.Set<MortonKey> getEntityLocations(LongEntityID entityId) {
            if (when == Loses.AT_ITS_LOCATIONS && entityId.equals(victim) && containsEntity(victim)) {
                removeEntity(victim);
            }
            return super.getEntityLocations(entityId);
        }
    }

    private static final class LosingTetree extends Tetree<LongEntityID, String> {
        private final Loses  when;
        private LongEntityID victim;

        LosingTetree(Loses when) {
            super(new SequentialLongIDGenerator());
            this.when = when;
        }

        @Override
        public Map<LongEntityID, Point3f> getEntitiesWithPositions() {
            var snapshot = super.getEntitiesWithPositions();
            if (when == Loses.AFTER_THE_SNAPSHOT) {
                removeEntity(victim);
            }
            return snapshot;
        }

        @Override
        public java.util.Set<com.hellblazer.luciferase.lucien.tetree.TetreeKey<? extends com.hellblazer.luciferase.lucien.tetree.TetreeKey<?>>> getEntityLocations(
        LongEntityID entityId) {
            if (when == Loses.AT_ITS_LOCATIONS && entityId.equals(victim) && containsEntity(victim)) {
                removeEntity(victim);
            }
            return super.getEntityLocations(entityId);
        }
    }
}
