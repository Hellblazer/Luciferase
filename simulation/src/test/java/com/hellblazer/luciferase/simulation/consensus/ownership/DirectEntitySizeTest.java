/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.entity.EntityIdentifiers;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

import static com.hellblazer.luciferase.simulation.consensus.ownership.DirectHarness.WORLD;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One entity has a largest size, which every message holds. */
@Timeout(60)
class DirectEntitySizeTest {

    private static final UUID   A       = DirectHarness.region(0);
    private static final UUID   B       = DirectHarness.region(1);
    private static final String LONGEST = "i".repeat(EntityIdentifiers.MAX_BYTES);
    private static final long   MOST    = Long.MAX_VALUE;

    /** Each field at the most bytes that it can take: a negative number takes ten on the wire. */
    private static EntityState largest() {
        var memory = new BehaviourMemory("t".repeat(EntityIdentifiers.MAX_BYTES), -1, -1, -1, -1, -2);
        return new EntityState(new Point3d(1.5e300, -1.5e300, 1.5e300), new Vector3f(1e30f, -1e30f, 1e30f),
                               EntityType.PREDATOR, 1e30f, -1, memory, EntityState.ContentKind.STRING,
                               "x".repeat(EntityState.MAX_CONTENT_BYTES));
    }

    private static List<String> components(Class<? extends Record> of) {
        return Arrays.stream(of.getRecordComponents()).map(RecordComponent::getName).toList();
    }

    /**
     * A hand-over, a summary, a part of a report and a backup, each with the largest entity that there can be. A field
     * added to the state or to the memory must have a limit and be filled above, and then be named here.
     */
    @Test
    void theLargestEntityFitsInEveryMessage() {
        assertEquals(List.of("position", "velocity", "type", "sensingRadius", "addedBucket", "memory", "contentKind",
                             "content"), components(EntityState.class));
        assertEquals(List.of("target", "held", "effort", "recovery", "chase", "energy"),
                     components(BehaviourMemory.class));
        var node = World.digest("A");
        var image = new BaseName(node, MOST, new BackupName(MOST, MOST));
        var crossing = new Crossing(LONGEST, MOST);
        var slots = new Slots(MOST, MOST - 3, new TreeMap<>(Map.of(MOST - 1, MOST)));
        var records = new HandoverRecords(new TreeMap<>(Map.of(crossing,
                                                               new HandoverRecords.Owed(B, MOST, largest(), false))),
                                          new TreeMap<>(Map.of(crossing,
                                                               new HandoverRecords.Accepted(B, MOST, MOST))),
                                          new TreeMap<>(Map.of(B, slots)), new TreeMap<>(Map.of(B, MOST)),
                                          new TreeSet<>(List.of(LONGEST)));
        var region = new RegionState(A, MOST, List.of(new RegionState.Resident(LONGEST, MOST, largest(), false)),
                                     records);
        List<NodeMessage> messages = List.of(
        new Handovers(List.of(new Handover(A, MOST, B, MOST, crossing, largest(), false))),
        new Summaries(List.of(new Summary(image, A, MOST, B, MOST, new TreeSet<>(List.of(MOST)),
                                          new TreeSet<>(List.of(crossing)), slots,
                                          new TreeSet<>(List.of(crossing)))), new TreeSet<>(List.of(B))),
        new Reports(List.of(new Report(A, MOST, MOST, B, MOST, Integer.MAX_VALUE - 1, Integer.MAX_VALUE,
                                       List.of(new Report.Arrived(crossing, false, largest(), false)),
                                       new TreeSet<>(List.of(crossing))))),
        new Backup(node, MOST, new BackupName(MOST, MOST), List.of(region), List.of(), List.of(),
                   Map.of(B, image)));

        for (var message : messages) {
            var bytes = OwnershipCodec.encodeMessage(message, WORLD);
            assertTrue(bytes.length <= DirectBackups.ONE_CALL,
                       message.getClass().getSimpleName() + " takes " + bytes.length);
            assertEquals(message, OwnershipCodec.decodeMessage(bytes, WORLD));
        }
    }

    /** In bytes of UTF-8, not in characters. */
    @Test
    void aNewEntityHasAnIdentifierOfTheLimitAtMost() {
        var h = new DirectHarness(3, 1);
        h.backupAll();

        h.born(A, LONGEST, "c");
        h.born(A, "\u00e9".repeat(EntityIdentifiers.MAX_BYTES / 2), "c");
        assertThrows(IllegalArgumentException.class, () -> h.born(A, LONGEST + "i", "c"));
        assertThrows(IllegalArgumentException.class,
                     () -> h.born(A, "\u00e9".repeat(EntityIdentifiers.MAX_BYTES / 2 + 1), "c"));

        var maps = new OwnershipMaps(WorldKind.DIRECT);
        assertDoesNotThrow(() -> new CreatedEntities(() -> LONGEST).create(maps));
        assertThrows(IllegalArgumentException.class, () -> new CreatedEntities(() -> LONGEST + "i").create(maps));
    }

    /** One that is added is new. One that arrives, by {@code putRecord}, may be of before the limit. */
    @Test
    void aBubbleAddsNoLongerIdentifierAndTakesOneThatArrives() {
        var bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 16);
        var at = new Point3f(0.5f, 0.5f, 0.5f);

        bubble.addEntity(LONGEST, at, null);
        assertThrows(IllegalArgumentException.class, () -> bubble.addEntity(LONGEST + "i", at, null));

        bubble.putRecord(new EnhancedBubble.EntityRecord(LONGEST + "j", at, null, 0, new Vector3f(), null, 0f,
                                                         BehaviourMemory.NONE));
        assertEquals(2, bubble.entityCount());
    }

    /**
     * A target of before the limit is not remembered anew. What was read of one is as it was written: a message with a
     * longer identifier, as an entity's or as a target's, reads back.
     */
    @Test
    void aLongerTargetIsReadAndNotRememberedAnew() {
        var longer = LONGEST + "i";
        var read = new BehaviourMemory(longer, 3, 1, 1, 1, 1);
        assertEquals(longer, read.target());

        var next = read.withEnergy(5);

        assertNull(next.target());
        assertEquals(0, next.held());
        assertEquals(5, next.energy());
        assertEquals(LONGEST, new BehaviourMemory(LONGEST, 3, 1, 1, 1, 1).withEnergy(5).target());
        var state = new EntityState(new Point3d(), null, null, 1f, 0, read, null, null);
        var message = new Handovers(List.of(new Handover(A, 1, B, 1, new Crossing(longer, 1), state, false)));
        assertEquals(message, OwnershipCodec.decodeMessage(OwnershipCodec.encodeMessage(message, WORLD), WORLD));
    }
}
