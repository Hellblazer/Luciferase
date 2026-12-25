// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A spanning entity near the origin has a box that reaches below zero, where there are no cells: it is filed in the
 * cells of its box that exist.
 */
class SpanningNearOriginTest {

    private static final byte          LEVEL = 15; // cells 64 wide
    private static final LongEntityID  ID    = new LongEntityID(1);

    private static List<AbstractSpatialIndex<?, LongEntityID, String>> indexes() {
        var ids = new SequentialLongIDGenerator();
        var spanning = EntitySpanningPolicy.withSpanning();
        return List.of(new Octree<>(ids, 10, (byte) 21, spanning), new SFCArrayIndex<>(ids, 10, (byte) 21, spanning),
                       new Tetree<>(ids, 10, (byte) 21, spanning));
    }

    @Test
    void aBoxThatReachesBelowZeroSpansTheCellsThereAre() {
        var at = new Point3f(50, 50, 50);
        var bounds = new EntityBounds(new Point3f(-50, -50, -50), new Point3f(150, 150, 150));
        for (var index : indexes()) {
            var name = index.getClass().getSimpleName();

            index.insert(ID, at, LEVEL, "a", bounds);

            assertTrue(index.getEntitySpanCount(ID) > 1, name + " spans");
            assertTrue(index.lookup(new Point3f(140, 140, 140), LEVEL).contains(ID), name + " far corner");
            // The cell at the origin is one of them
            assertTrue(index.lookup(new Point3f(5, 5, 5), LEVEL).contains(ID), name + " at the origin");
        }
    }

    /** Such a box holds no cell at all: the entity is filed where its position is. */
    @Test
    void aBoxWhollyBelowZeroIsFiledAtThePosition() {
        var at = new Point3f(5, 5, 5);
        var bounds = new EntityBounds(new Point3f(-300, -300, -300), new Point3f(-100, -100, -100));
        for (var index : indexes()) {
            var name = index.getClass().getSimpleName();

            index.insert(ID, at, LEVEL, "a", bounds);

            assertEquals(1, index.getEntitySpanCount(ID), name);
            assertTrue(index.lookup(at, LEVEL).contains(ID), name);
        }
    }
}
