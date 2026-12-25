/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A lookup tests the boxes found by their bounds that are near its point, and no other. The boxes here count how often
 * they are asked whether they hold something.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class BoxLookupWorkTest {

    private static final byte  LEVEL   = 21;
    private static final int   SIDE    = 6;
    private static final float SPACING = 100_000;
    private static final float HALF    = 100; // 201 cells a side at level 21: over the cap

    enum Kind {
        OCTREE, TETREE, SFC, PYRAMID;

        @SuppressWarnings("unchecked")
        <K extends SpatialKey<K>> AbstractSpatialIndex<K, LongEntityID, String> index() {
            var ids = new SequentialLongIDGenerator();
            var policy = EntitySpanningPolicy.withSpanning();
            return (AbstractSpatialIndex<K, LongEntityID, String>) (AbstractSpatialIndex<?, LongEntityID, String>) switch (this) {
                case OCTREE -> new Octree<LongEntityID, String>(ids, 4, (byte) 21, policy);
                case TETREE -> new Tetree<LongEntityID, String>(ids, 4, (byte) 21, policy);
                case SFC -> new SFCArrayIndex<LongEntityID, String>(ids, 4, (byte) 21, policy);
                case PYRAMID -> new PyramidIndex<LongEntityID, String>(ids, 4, (byte) 21, policy);
            };
        }
    }

    private static final class CountedBounds extends EntityBounds {
        private final AtomicInteger tested;

        CountedBounds(Point3f center, float radius, AtomicInteger tested) {
            super(center, radius);
            this.tested = tested;
        }

        @Override
        public boolean intersectsCube(float x, float y, float z, float size) {
            tested.incrementAndGet();
            return super.intersectsCube(x, y, z, size);
        }
    }

    private static Point3f center(int i, int j, int k) {
        return new Point3f(200_000 + i * SPACING, 300_000 + j * SPACING, 400_000 + k * SPACING);
    }

    @ParameterizedTest
    @EnumSource
    void aLookupTestsOnlyTheBoxesNearItsPoint(Kind kind) {
        work(kind);
    }

    private static <K extends SpatialKey<K>> void work(Kind kind) {
        var tested = new AtomicInteger();
        AbstractSpatialIndex<K, LongEntityID, String> index = kind.index();
        for (int i = 0; i < SIDE; i++) {
            for (int j = 0; j < SIDE; j++) {
                for (int k = 0; k < SIDE; k++) {
                    var id = new LongEntityID(i * 100 + j * 10 + k);
                    var at = center(i, j, k);
                    index.insert(id, at, LEVEL, "box", new CountedBounds(at, HALF, tested));
                }
            }
        }
        assertEquals(SIDE * SIDE * SIDE, index.getEntityManager().entitiesAwayFromNodes().size(),
                     "fixture: every box over the cap");

        tested.set(0);
        assertTrue(index.lookup(new Point3f(1_900_000, 1_900_000, 1_900_000), LEVEL).isEmpty());
        assertEquals(0, tested.get(), "boxes tested far from every box");

        var near = center(3, 4, 2);
        near.add(new Point3f(50, -60, 70));
        tested.set(0);
        assertTrue(index.lookup(near, LEVEL).contains(new LongEntityID(342)), "the box that holds the point");
        assertTrue(tested.get() >= 1 && tested.get() <= 4, "boxes tested beside one box: " + tested.get());
    }
}
