// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A position the index cannot hold is refused before anything is written, by every way in, with assertions on or off;
 * and an entity with a box is found at its position wherever its box sends it.
 */
class DomainEdgeRefusalTest {

    private static final byte         LEVEL = 15; // cells 64 wide
    private static final float        EDGE  = 1 << 21;
    private static final LongEntityID ID    = new LongEntityID(1);
    private static final LongEntityID KEPT  = new LongEntityID(2);

    private static Point3f inside(DomainIndexKind kind) {
        return kind == DomainIndexKind.PRISM ? new Point3f(0.25f, 0.25f, 0.25f) : new Point3f(500, 500, 500);
    }

    /** Positions no comparison with a bound catches, and ones plainly past one. */
    private static List<Point3f> refused(DomainIndexKind kind) {
        var at = inside(kind);
        var far = kind == DomainIndexKind.PRISM ? 1.5f : EDGE;
        return List.of(new Point3f(Float.NaN, at.y, at.z), new Point3f(at.x, Float.NaN, at.z),
                       new Point3f(at.x, at.y, Float.NaN), new Point3f(Float.POSITIVE_INFINITY, at.y, at.z),
                       new Point3f(at.x, Float.NEGATIVE_INFINITY, at.z), new Point3f(far, at.y, at.z),
                       new Point3f(-1, at.y, at.z));
    }

    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "SFC", "TETREE", "PRISM" })
    void aPositionWithNoCellIsRefusedByEveryWayIn(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());
        var at = inside(kind);
        index.insert(KEPT, at, (byte) 5, "kept");
        var cells = index.getEntityLocations(KEPT);
        for (var position : refused(kind)) {
            var name = position.toString();
            assertThrows(IllegalArgumentException.class, () -> index.insert(ID, position, (byte) 5, "a"), name);
            assertThrows(IllegalArgumentException.class, () -> index.updateEntity(KEPT, position, (byte) 5), name);
            assertThrows(IllegalArgumentException.class,
                         () -> index.getEntityManager().updateEntityPosition(KEPT, position), name);
            assertThrows(IllegalArgumentException.class,
                         () -> index.getEntityManager().createOrUpdateEntity(ID, "a", position, null), name);
        }
        assertEquals(1, index.entityCount());
        assertEquals(cells, index.getEntityLocations(KEPT));
        assertEquals(at, index.getEntityPosition(KEPT));
    }

    /** The bulk build clears the tree first, so a refusal part way through would leave neither the old nor the new. */
    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "TETREE" })
    void aStackBuildWithARefusedPositionChangesNothing(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());
        index.insert(KEPT, inside(kind), (byte) 5, "kept");
        var cells = index.getEntityLocations(KEPT);
        for (var position : refused(kind)) {
            var positions = List.of(new Point3f(10, 10, 10), position, new Point3f(20, 20, 20));

            assertThrows(IllegalArgumentException.class,
                         () -> index.buildTreeStackBased(positions, List.of("a", "b", "c"), (byte) 10),
                         position.toString());

            assertEquals(1, index.entityCount(), position.toString());
            assertEquals(cells, index.getEntityLocations(KEPT), position.toString());
        }
    }

    @Test
    void aParallelBatchWithARefusedPositionStoresNothingAtAnySize() throws InterruptedException {
        for (var size : new int[] { 3, 5000 }) {
            var index = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
            var positions = new ArrayList<Point3f>();
            for (int i = 0; i < size; i++) {
                positions.add(new Point3f(10 + i, 10, 10));
            }
            positions.set(size - 1, new Point3f(EDGE, 10, 10));
            try (var bulk = new ParallelBulkOperations<>(index, new BulkOperationProcessor<>(index),
                                                         ParallelBulkOperations.defaultConfig())) {
                var result = bulk.insertBatchParallel(positions, Collections.nCopies(size, "a"), (byte) 10);

                assertEquals(size, result.getFailedInputs().size(), "size " + size);
                assertInstanceOf(IllegalArgumentException.class, result.getErrors().get(0), "size " + size);
            }
            assertEquals(0, index.entityCount(), "size " + size);
            assertEquals(0, index.nodeCount(), "size " + size);
        }
    }

    @Test
    void theTetreeParallelBatchStoresNothingWhenOnePositionIsRefused() {
        var index = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator());
        var entities = new ArrayList<Tetree.EntityData<LongEntityID, String>>();
        entities.add(new Tetree.EntityData<>(ID, new Point3f(10, 10, 10), (byte) 10, "a"));
        entities.add(new Tetree.EntityData<>(KEPT, new Point3f(EDGE, 10, 10), (byte) 10, "b"));

        assertThrows(IllegalArgumentException.class, () -> index.insertBatchParallel(entities));

        assertEquals(0, index.entityCount());
    }

    private static EntityBounds cube(float min, float max) {
        return new EntityBounds(new Point3f(min, min, min), new Point3f(max, max, max));
    }

    private static void assertFoundAtPosition(AbstractSpatialIndex<?, LongEntityID, String> index, Point3f position,
                                              byte level) {
        assertTrue(index.lookup(position, level).contains(ID), "at " + position);
    }

    /** The memory-efficient strategy files the box's centre, far from the position, before it may span. */
    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "SFC", "TETREE" })
    void anEntityFiledAtItsBoxCentreIsFoundAtItsPosition(DomainIndexKind kind) {
        for (var policy : List.of(EntitySpanningPolicy.memoryOptimized(), EntitySpanningPolicy.adaptive())) {
            var index = kind.create(policy);
            var position = new Point3f(10, 10, 10);
            var moved = new Point3f(20, 20, 20);
            // Over the spanning threshold and no more than two cells wide: memory-efficient files the centre alone
            index.insert(ID, position, LEVEL, "a", cube(0, 128));
            assertFoundAtPosition(index, position, LEVEL);

            index.updateEntity(ID, moved, LEVEL);

            assertFoundAtPosition(index, moved, LEVEL);
        }
    }

    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "SFC", "TETREE" })
    void anEntityWhoseBoxDoesNotHoldItsPositionIsFoundAtItsPosition(DomainIndexKind kind) {
        for (var policy : List.of(EntitySpanningPolicy.withSpanning(), EntitySpanningPolicy.memoryOptimized())) {
            var index = kind.create(policy);
            var position = new Point3f(10, 10, 10);
            index.insert(ID, position, LEVEL, "a", cube(3000, 3300));

            assertFoundAtPosition(index, position, LEVEL);
        }
    }
}
