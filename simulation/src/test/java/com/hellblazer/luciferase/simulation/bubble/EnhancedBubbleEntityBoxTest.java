/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.ghost.EntityBox;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-024 step 2 (Luciferase-rfxk9.5): {@link EnhancedBubble#entityBox()} is the tight Cartesian box of the positions
 * at the bubble's last snapshot, is fixed until the next one, and is an empty value (never null, never a throw) for
 * a bubble that owns nothing.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class EnhancedBubbleEntityBoxTest {

    private static EntityRecord record(String id, float x, float y, float z) {
        return new EntityRecord(id, new Point3f(x, y, z), EntityType.PREY, 0L, new Vector3f(1, 2, 3), EntityType.PREY, 42f);
    }

    private static EnhancedBubble bubble() {
        return new EnhancedBubble(UUID.randomUUID(), (byte) 10, 100L);
    }

    /** Takes a snapshot of the bubble's records the way the demo's tick does, and hands it to the bubble. */
    private static BubbleSnapshot snapshot(EnhancedBubble bubble) {
        var snapshot = BubbleSnapshot.forBubble(bubble.id(), bubble.getAllEntityRecords(), 45f);
        bubble.recordSnapshot(snapshot);
        return snapshot;
    }

    /** Box and R are one value: the pair read together is the pair of one snapshot, and each accessor reads the same value. */
    @Test
    void boxAndReachAreOneValueOfOneSnapshot() {
        try (var b = bubble()) {
            assertSame(EnhancedBubble.BoxAndReach.NONE, b.boxAndReach(), "before the first snapshot");
            b.putRecord(record("a", 1f, 2f, 3f));
            snapshot(b);
            var first = b.boxAndReach();
            assertSame(first.box(), b.entityBox());
            assertEquals(first.reach(), b.sensingReach());
            assertEquals(42f, first.reach());
            assertSame(first, b.boxAndReach(), "the same value until the next snapshot");

            b.putRecord(new EntityRecord("b", new Point3f(9f, 9f, 9f), EntityType.PREDATOR, 0L, new Vector3f(), EntityType.PREDATOR, 45f));
            snapshot(b);
            var second = b.boxAndReach();
            assertEquals(45f, second.reach());
            assertEquals(EntityBox.of(new Point3f(1f, 2f, 3f), new Point3f(9f, 9f, 9f)), second.box());
            assertEquals(42f, first.reach(), "a value already read does not change");
        }
    }

    @Test
    void aBubbleThatHasNotBeenSnapshottedHasTheEmptyBoxAndNothingThrows() {
        try (var b = bubble()) {
            assertSame(EntityBox.EMPTY, b.entityBox());
            b.putRecord(record("a", 1f, 2f, 3f));
            assertTrue(b.entityBox().empty(), "an entity added since is not in the box until the next snapshot");
        }
    }

    /** Every snapshot position is inside, and each of the six faces is touched by some position. */
    @Test
    void theBoxIsTightEveryPositionInsideAndEachFaceTouched() {
        for (long seed = 1; seed <= 6; seed++) {
            try (var b = bubble()) {
                var rng = new Random(seed);
                int n = 5 + rng.nextInt(120);
                for (int i = 0; i < n; i++) {
                    b.putRecord(record("e" + i, rng.nextFloat() * 300f + 1f, rng.nextFloat() * 300f + 1f,
                                       rng.nextFloat() * 300f + 1f));
                }
                var snapshot = snapshot(b);
                var box = b.entityBox();
                assertFalse(box.empty());
                boolean minX = false, minY = false, minZ = false, maxX = false, maxY = false, maxZ = false;
                for (var r : snapshot.records()) {
                    var p = r.position();
                    assertTrue(box.contains(p.x, p.y, p.z), "seed " + seed + ": " + r.id() + " at " + p + " inside " + box);
                    minX |= p.x == box.min().x;
                    minY |= p.y == box.min().y;
                    minZ |= p.z == box.min().z;
                    maxX |= p.x == box.max().x;
                    maxY |= p.y == box.max().y;
                    maxZ |= p.z == box.max().z;
                }
                assertTrue(minX && minY && minZ && maxX && maxY && maxZ,
                           "seed " + seed + ": every face is touched by some position " + box);
            }
        }
    }

    @Test
    void theBoxGrowsAndShrinksAsEntitiesMoveBetweenSnapshots() {
        try (var b = bubble()) {
            b.putRecord(record("a", 10f, 10f, 10f));
            b.putRecord(record("b", 20f, 30f, 40f));
            snapshot(b);
            assertEquals(EntityBox.of(new Point3f(10f, 10f, 10f), new Point3f(20f, 30f, 40f)), b.entityBox());

            // b moves out along +x and down in z: the next snapshot's box is larger.
            b.updateEntityPosition("b", new Point3f(80f, 30f, 5f));
            snapshot(b);
            assertEquals(EntityBox.of(new Point3f(10f, 10f, 5f), new Point3f(80f, 30f, 10f)), b.entityBox(), "grown");

            // b comes back inside a's neighbourhood: smaller.
            b.updateEntityPosition("b", new Point3f(12f, 11f, 10f));
            snapshot(b);
            assertEquals(EntityBox.of(new Point3f(10f, 10f, 10f), new Point3f(12f, 11f, 10f)), b.entityBox(), "shrunk");

            // One entity: a point.
            b.removeEntity("b");
            snapshot(b);
            assertEquals(EntityBox.of(new Point3f(10f, 10f, 10f), new Point3f(10f, 10f, 10f)), b.entityBox());
        }
    }

    @Test
    void theBoxIsFixedUntilTheNextSnapshot() {
        try (var b = bubble()) {
            b.putRecord(record("a", 10f, 10f, 10f));
            b.putRecord(record("b", 20f, 20f, 20f));
            snapshot(b);
            var before = b.entityBox();

            b.updateEntityPosition("b", new Point3f(200f, 200f, 200f));
            b.putRecord(record("c", 5f, 6f, 7f));
            b.removeEntity("a");
            assertEquals(before, b.entityBox(), "a move, an add and a remove do not change it");
            assertSame(before, b.entityBox(), "the same value on every read");

            snapshot(b);
            assertEquals(EntityBox.of(new Point3f(5f, 6f, 7f), new Point3f(200f, 200f, 200f)), b.entityBox());
        }
    }

    /** R is taken with the box: zero before a snapshot and for an empty one, and the snapshot's until the next. */
    @Test
    void sensingReachIsTheLargestRadiusOfTheSnapshotAndFixedUntilTheNext() {
        try (var b = bubble()) {
            assertEquals(0f, b.sensingReach());
            b.putRecord(record("a", 10f, 10f, 10f));   // radius 42
            assertEquals(0f, b.sensingReach(), "not before a snapshot");
            snapshot(b);
            assertEquals(42f, b.sensingReach());

            b.putRecord(new EntityRecord("big", new Point3f(1f, 1f, 1f), EntityType.PREDATOR, 0L, new Vector3f(),
                                         EntityType.PREDATOR, 45f));
            assertEquals(42f, b.sensingReach(), "an entity added since does not count");
            snapshot(b);
            assertEquals(45f, b.sensingReach());

            b.removeEntity("big");
            assertEquals(45f, b.sensingReach(), "an entity removed since still counts");
            snapshot(b);
            assertEquals(42f, b.sensingReach());
            b.removeEntity("a");
            snapshot(b);
            assertEquals(0f, b.sensingReach(), "an empty snapshot has no R");
        }
    }

    /** Test Plan scenario 9, first half: the last entity leaves; the entity box is empty and nothing throws. */
    @Test
    void whenTheLastEntityLeavesTheBoxIsEmptyAndNothingThrows() {
        try (var b = bubble()) {
            b.putRecord(record("a", 10f, 10f, 10f));
            b.putRecord(record("b", 20f, 20f, 20f));
            snapshot(b);
            assertFalse(b.entityBox().empty());

            assertNotNull(b.takeRecord("a"));
            b.removeEntity("b");
            assertEquals(0, b.entityCount());
            assertDoesNotThrow(() -> snapshot(b));

            var box = b.entityBox();
            assertNotNull(box);
            assertTrue(box.empty());
            assertSame(EntityBox.EMPTY, box);
            assertFalse(assertDoesNotThrow(() -> box.contains(10f, 10f, 10f)), "it holds no point");
            assertEquals(Double.POSITIVE_INFINITY, box.distance(10f, 10f, 10f), "every point is infinitely far from it");
        }
    }

    /**
     * The box is Cartesian and is not taken from {@code bounds()}, which is a box in RDG coordinates: taking a
     * snapshot leaves {@code bounds()} as it was, and the box is the extent of the positions on each axis.
     */
    @Test
    void theBoxIsNotDerivedFromBoundsAndASnapshotLeavesBoundsAlone() {
        try (var b = bubble()) {
            b.putRecord(record("a", 10f, 10f, 10f));
            b.putRecord(record("b", 60f, 20f, 90f));
            var boundsBefore = b.bounds();
            assertNotNull(boundsBefore);

            snapshot(b);

            assertEquals(boundsBefore, b.bounds(), "bounds() is unchanged by recording a snapshot");
            var box = b.entityBox();
            assertEquals(new Point3f(10f, 10f, 10f), box.min(), "Cartesian: the least position on each axis");
            assertEquals(new Point3f(60f, 20f, 90f), box.max(), "Cartesian: the greatest position on each axis");
        }
    }

    /** Several records on the extreme of one face, others strictly inside: the face is where they all are, and all are inside. */
    @Test
    void severalRecordsSharingTheExtremeCoordinateOfAFaceGiveThatFace() {
        try (var b = bubble()) {
            b.putRecord(record("min-a", 10f, 40f, 40f));
            b.putRecord(record("min-b", 10f, 50f, 60f));
            b.putRecord(record("min-c", 10f, 41f, 70f));
            b.putRecord(record("max-a", 90f, 45f, 45f));
            b.putRecord(record("max-b", 90f, 55f, 65f));
            b.putRecord(record("inside", 50f, 48f, 52f));
            var snapshot = snapshot(b);

            var box = b.entityBox();
            assertEquals(new Point3f(10f, 40f, 40f), box.min());
            assertEquals(new Point3f(90f, 55f, 70f), box.max());
            for (var r : snapshot.records()) {
                var p = r.position();
                assertTrue(box.contains(p.x, p.y, p.z), r.id());
            }
        }
    }

    @Test
    void aSnapshotFromAnotherBubbleIsRefusedNamingBothIdsAndTheBoxIsUnchanged() {
        try (var b = bubble(); var other = bubble()) {
            b.putRecord(record("a", 10f, 10f, 10f));
            other.putRecord(record("z", 300f, 300f, 300f));
            snapshot(b);
            var before = b.entityBox();

            var foreign = BubbleSnapshot.forBubble(other.id(), other.getAllEntityRecords(), 45f);
            var refused = assertThrows(IllegalArgumentException.class, () -> b.recordSnapshot(foreign));
            assertTrue(refused.getMessage().contains(b.id().toString()) && refused.getMessage().contains(other.id().toString()),
                       "names both ids: " + refused.getMessage());
            assertSame(before, b.entityBox(), "the box is unchanged");
            assertEquals(b.id(), BubbleSnapshot.forBubble(b.id(), b.getAllEntityRecords(), 45f).ownerId());
        }
    }

    @Test
    void aSnapshotMadeFromABareListOfRecordsIsRefusedAndTheBoxIsUnchanged() {
        try (var b = bubble()) {
            b.putRecord(record("a", 10f, 10f, 10f));
            snapshot(b);
            var before = b.entityBox();
            b.putRecord(record("b", 70f, 70f, 70f));

            for (var bare : new BubbleSnapshot[] { BubbleSnapshot.of(b.getAllEntityRecords(), 45f),
                                                   BubbleSnapshot.ofOwned(b.getAllEntityRecords(), 45f) }) {
                assertNull(bare.ownerId());
                var refused = assertThrows(IllegalArgumentException.class, () -> b.recordSnapshot(bare));
                assertTrue(refused.getMessage().contains(b.id().toString()), "names the bubble: " + refused.getMessage());
                assertSame(before, b.entityBox(), "the box is unchanged");
            }
        }
    }

    @Test
    void aSnapshotThatCannotBeBuiltLeavesThePreviousBoxAndANullSnapshotIsRefused() {
        try (var b = bubble()) {
            b.putRecord(record("a", 10f, 10f, 10f));
            snapshot(b);
            var before = b.entityBox();

            // The bubble refuses a NaN position (Luciferase-bh09s), so the record that cannot be built into a snapshot
            // carries a NaN velocity, which the bubble takes and the snapshot refuses.
            b.updateEntityPosition("a", new Point3f(10f, 10f, 10f), new Vector3f(Float.NaN, 0f, 0f));
            assertThrows(IllegalArgumentException.class, () -> snapshot(b));
            assertSame(before, b.entityBox(), "the failed snapshot never reached the bubble");

            assertThrows(NullPointerException.class, () -> b.recordSnapshot(null));
        }
    }
}
