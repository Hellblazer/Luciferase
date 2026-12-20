/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.simulation.ghost;

import com.hellblazer.luciferase.simulation.behavior.Perception;
import com.hellblazer.luciferase.simulation.bubble.BubbleSnapshot;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-024 step 3b (Luciferase-rfxk9.7): the source a perception reads when its bubble holds ghosts merges the bubble's
 * snapshot with a snapshot of the ghosts before {@code nearest} truncates, returns no id twice, and returns nothing beyond
 * the radius asked.
 */
@Timeout(60)
class GhostMergedSourceTest {

    private static EntityRecord record(String id, float x, float y, float z) {
        return new EntityRecord(id, new Point3f(x, y, z), EntityType.PREY, 0L, new Vector3f(), EntityType.PREY, 42f);
    }

    private static GhostMergedSource source(List<EntityRecord> owned, List<EntityRecord> ghosts) {
        return new GhostMergedSource(BubbleSnapshot.ofOwned(new ArrayList<>(owned), 45f),
                                     BubbleSnapshot.ofOwned(new ArrayList<>(ghosts), 45f));
    }

    private static List<String> ids(List<EntityRecord> records) {
        return records.stream().map(EntityRecord::id).sorted().toList();
    }

    /** The k nearest are taken from owned and ghost together: a ghost nearer than the k-th owned entity displaces it. */
    @Test
    void nearestTakesItsKFromTheUnionOfOwnedAndGhostRecords() {
        var owned = List.of(record("me", 0, 0, 0), record("o1", 10, 0, 0), record("o2", 11, 0, 0), record("o3", 12, 0, 0),
                            record("o4", 13, 0, 0));
        var ghosts = List.of(record("g1", -3, 0, 0), record("g2", -4, 0, 0));
        var perception = Perception.of(source(owned, ghosts), "me", new Point3f(0, 0, 0), 42f, 1L, 7L);

        var nearest = perception.nearest(4, 42f);

        assertEquals(List.of("g1", "g2", "me", "o1"), ids(nearest), "me (0), g1 (3), g2 (4), o1 (10): the two ghosts displace o2..o4");
        assertEquals(List.of("g1", "g2", "me", "o1", "o2", "o3", "o4"), ids(perception.withinRadius(42f)));
    }

    @Test
    void anIdOwnedAndGhostIsReturnedOnceAndTheOwnedRecordWins() {
        var owned = List.of(record("me", 0, 0, 0), record("x", 1, 0, 0));
        var ghosts = List.of(record("x", 2, 0, 0), record("y", 3, 0, 0), record("y", 3.5f, 0, 0));
        var source = source(owned, ghosts);

        var found = source.within(new Point3f(0, 0, 0), 42f);

        assertEquals(List.of("me", "x", "y"), ids(found), "x once (owned), y once (two senders)");
        var x = found.stream().filter(r -> r.id().equals("x")).findFirst().orElseThrow();
        assertEquals(1f, x.position().x, "the owned record, not the ghost");
        // Owned precedence holds when the owned record is out of range and the ghost is in it.
        var outOfRange = new GhostMergedSource(BubbleSnapshot.ofOwned(new ArrayList<>(List.of(record("x", 100, 0, 0))), 45f),
                                               BubbleSnapshot.ofOwned(new ArrayList<>(List.of(record("x", 2, 0, 0))), 45f));
        assertEquals(List.of(), outOfRange.within(new Point3f(0, 0, 0), 42f), "an id the bubble owns is never read as a ghost");
    }

    /** Nothing beyond the radius is returned and nothing within it is missed, across cube faces and for either snapshot. */
    @Test
    void theSourceMeetsTheRadiusContractOfPerception() {
        var random = new Random(5);
        var owned = new ArrayList<EntityRecord>();
        var ghosts = new ArrayList<EntityRecord>();
        for (int i = 0; i < 400; i++) {
            owned.add(record("o" + i, random.nextFloat() * 200f, random.nextFloat() * 200f, random.nextFloat() * 200f));
            ghosts.add(record("g" + i, random.nextFloat() * 200f - 100f, random.nextFloat() * 200f, random.nextFloat() * 200f));
        }
        var source = source(owned, ghosts);
        for (int q = 0; q < 60; q++) {
            var centre = new Point3f(random.nextFloat() * 200f - 50f, random.nextFloat() * 200f, random.nextFloat() * 200f);
            float radius = q % 3 == 0 ? 45f : 1f + random.nextFloat() * 44f;   // 45 is a cube side: a sphere on a cube face
            var found = source.within(centre, radius);
            var expected = new HashSet<String>();
            for (var r : concat(owned, ghosts)) {
                if (distanceSquared(r, centre) <= radius * radius) {
                    expected.add(r.id());
                }
            }
            for (var r : found) {
                assertTrue(distanceSquared(r, centre) <= radius * radius, "nothing beyond the radius: " + r.id());
            }
            assertEquals(expected, new HashSet<>(ids(found)), "everything within the radius, query " + q);
            assertEquals(found.size(), new HashSet<>(ids(found)).size(), "no id twice");
        }
    }

    /** A perception asked for less than its declared radius returns only what is within that. */
    @Test
    void aPerceptionOfASmallerQueryDoesNotReturnAGhostBeyondIt() {
        var owned = List.of(record("me", 0, 0, 0));
        var ghosts = List.of(record("near", 5, 0, 0), record("far", 30, 0, 0));
        var perception = Perception.of(source(owned, ghosts), "me", new Point3f(0, 0, 0), 42f, 1L, 7L);
        assertEquals(List.of("me", "near"), ids(perception.withinRadius(10f)));
        assertEquals(List.of("me", "near"), ids(perception.nearest(5, 10f)));
        assertThrows(IllegalArgumentException.class, () -> perception.withinRadius(43f), "wider than declared is refused");
    }

    private static List<EntityRecord> concat(List<EntityRecord> a, List<EntityRecord> b) {
        var all = new ArrayList<>(a);
        all.addAll(b);
        return all;
    }

    private static float distanceSquared(EntityRecord r, Point3f c) {
        float dx = r.position().x - c.x, dy = r.position().y - c.y, dz = r.position().z - c.z;
        return dx * dx + dy * dy + dz * dz;
    }
}
