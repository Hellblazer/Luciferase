/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.luciferase.lucien.ownership.proto.Checkpoint;
import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/** The batch format, the checkpoint form of the maps, and how a log reports a batch a node cannot apply. */
@Timeout(60)
class OwnershipWireTest {

    private static final EntityState FULL = new EntityState(new Point3d(0.25, 0.5, -0.0), new Vector3f(1, -2, 3),
                                                            EntityType.PREDATOR, 0.125f, 7L,
                                                            new BehaviourMemory("prey-1", 1, 2, 3, 4, 5));
    private static final EntityState BARE = new EntityState(new Point3d(1, 2, 3), null, null, 0f, 0L, null);

    @Test
    void aBatchComesBackFromItsBytesWithEveryField() {
        var move = new Move("e", 3, A, B, BUBBLE_B, FULL, SourceRun.of(-5));
        var bare = new Move("f", 0, A, C, BUBBLE_C, BARE, null);
        var never = new Move("g", 1, A, C, BUBBLE_C, BARE, SourceRun.none());
        var change = new PlacementEntry(BUBBLE_A, cell(1), B, new PlacementEntry.Change(A, SourceRun.none()));
        var batch = new Batch(Batch.FORMAT, new BatchId(A, Long.MIN_VALUE, 9), false, List.of(change), C, 42,
                              List.of(move, bare, never), List.of(new Removal("h", 2)), 17);
        var back = OwnershipCodec.decode(OwnershipCodec.encode(batch));
        assertEquals(batch, back);
        var opening = new Batch(Batch.FORMAT, new BatchId(B, 1, 0), true, seed(), null, 0, List.of(), List.of(), 0);
        assertEquals(opening, OwnershipCodec.decode(OwnershipCodec.encode(opening)));
    }

    /** Maps with every kind of entry: owned, tombstoned, gaps in a run, closed runs, a padding mark, a placement. */
    private static OwnershipMaps maps(boolean reversed) {
        var world = World.open();
        for (var id : reversed ? List.of("z", "m", "a") : List.of("a", "m", "z")) {
            world.a().create(id, cell(1));
        }
        world.a().cross("a", BUBBLE_B);
        world.a().cross("m", BUBBLE_B);
        world.a().cross("z", BUBBLE_C);
        world.settle();
        world.b().remove("m");
        world.settle(world.a());
        world.c().crash();
        world.c().restart();
        world.settle(world.a());
        world.b().cross("a", BUBBLE_C);
        world.b().tick();
        var held = world.only(B);
        world.b().crossing.clear();
        world.b().create("later", cell(2));
        world.b().cross("later", BUBBLE_C);
        world.b().tick();
        world.decide(world.log.pendingFrom(B).get(1));
        world.deliverAll();
        assertNotNull(held);
        return world.p().maps;
    }

    @Test
    void aCheckpointRestoresEqualMapsAndEqualBytesAndItsEntriesAreSorted() throws Exception {
        var maps = maps(false);
        var bytes = maps.checkpoint();
        var restored = OwnershipMaps.restore(bytes);
        assertArrayEquals(bytes, restored.checkpoint());
        assertEquals(maps.ownership().entities(), restored.ownership().entities());
        assertEquals(maps.ownership().tombstones(), restored.ownership().tombstones());
        assertEquals(maps.ownership().nodes(), restored.ownership().nodes());
        assertEquals(List.copyOf(maps.placement().entries()), List.copyOf(restored.placement().entries()));
        assertEquals(maps.ownership().highestTombstone(A), restored.ownership().highestTombstone(A));

        var checkpoint = Checkpoint.parseFrom(bytes);
        assertEquals(Batch.FORMAT, checkpoint.getFormat());
        assertEquals(1, checkpoint.getTombstonesCount(), "the fixture has a tombstone");
        assertTrue(checkpoint.getNodesList().stream().anyMatch(n -> n.getClosedCount() > 0), "and a closed run");
        assertTrue(checkpoint.getNodesList().stream().anyMatch(n -> n.getAboveCount() > 0), "and a gap");
        assertTrue(checkpoint.getNodesList().stream().anyMatch(n -> n.getPadding()), "and a padding mark");
        var ids = checkpoint.getOwnedList().stream().map(e -> e.getEntityId()).toList();
        assertEquals(ids.stream().sorted().toList(), ids);
        var nodes = checkpoint.getNodesList().stream().map(n -> OwnershipCodec.digest(n.getNode())).toList();
        assertEquals(nodes.stream().sorted(OwnershipMap.NODE_ORDER).toList(), nodes);
        var bubbles = checkpoint.getPlacementList().stream().map(e -> OwnershipCodec.bubble(e.getBubble())).toList();
        assertEquals(bubbles.stream().sorted().toList(), bubbles);
        assertEquals(4, nodes.size());
        assertEquals(3, bubbles.size());

        // Applying a further batch to the restored maps and to the original gives the same bytes.
        var next = new Batch(Batch.FORMAT, new BatchId(A, maps.ownership().node(A).orElseThrow().run(), 99), false,
                             List.of(), null, 0, List.of(), List.of(), 1000);
        maps.apply(next, 1000);
        restored.apply(next, 1000);
        assertArrayEquals(maps.checkpoint(), restored.checkpoint());
    }

    @Test
    void theOrderEntitiesWereMadeInDoesNotShowInTheBytes() {
        assertArrayEquals(maps(false).checkpoint(), maps(true).checkpoint());
    }

    @Test
    void aCopyDoesNotChangeWithTheMapsItWasTakenFrom() {
        var maps = maps(false);
        var copy = maps.copy();
        var bytes = copy.checkpoint();
        assertArrayEquals(maps.checkpoint(), bytes);
        maps.apply(new Batch(Batch.FORMAT, new BatchId(A, 123456, 0), true, List.of(), null, 0, List.of(), List.of(),
                             0), 500);
        assertFalse(java.util.Arrays.equals(bytes, maps.checkpoint()));
        assertArrayEquals(bytes, copy.checkpoint());
    }

    @Test
    void anUnknownFormatIsRefusedInABatchAndInACheckpoint() throws Exception {
        var batch = new Batch(Batch.FORMAT + 1, new BatchId(A, 1, 0), false, List.of(), null, 0, List.of(), List.of(),
                              0);
        var thrown = assertThrows(UnknownBatchFormatException.class,
                                  () -> OwnershipCodec.decode(OwnershipCodec.encode(batch)));
        assertEquals(Batch.FORMAT + 1, thrown.format());
        var checkpoint = Checkpoint.parseFrom(new OwnershipMaps().checkpoint())
                                   .toBuilder()
                                   .setFormat(Batch.FORMAT + 1)
                                   .build()
                                   .toByteArray();
        assertThrows(UnknownBatchFormatException.class, () -> OwnershipMaps.restore(checkpoint));
        assertThrows(IllegalArgumentException.class, () -> OwnershipCodec.decode(new byte[] { 1, 2, 3 }));
    }

    @Test
    void theLogReportsABatchOfAnUnknownFormatAndDeliversNothingAfterIt() {
        var world = World.open();
        var next = new Batch(Batch.FORMAT + 1, new BatchId(World.digest("newer"), 1, 0), false, List.of(), null, 0,
                             List.of(), List.of(), 0);
        world.a().create("e", cell(1));
        world.log.append(OwnershipCodec.encode(next));
        world.a().cross("e", BUBBLE_B);
        world.a().tick();
        world.decide(world.only(A));
        var before = world.b().maps.checkpoint();
        world.catchUp(world.b());
        assertEquals(ApplyFailure.Cause.UNKNOWN_FORMAT, world.b().failure.cause());
        assertEquals(world.b().log.height() + 1, world.b().failure.height());
        assertArrayEquals(before, world.b().maps.checkpoint());
        assertTrue(world.b().running().isEmpty());
    }

    @Test
    void theLogReportsAnApplyThatThrowsAndDeliversNothingAfterIt() {
        var world = World.open();
        var delivered = new ArrayList<Batch>();
        var failures = new ArrayList<ApplyFailure>();
        var port = world.log.port(World.digest("thrower"));
        port.subscribe(new OwnershipLog.Subscriber() {
            @Override
            public void decided(Batch batch, long height) {
                delivered.add(batch);
                if (delivered.size() == 2) {
                    throw new IllegalStateException("cannot apply");
                }
            }

            @Override
            public void failed(ApplyFailure failure) {
                failures.add(failure);
            }
        });
        while (port.deliver()) {
            assertTrue(delivered.size() <= 2);
        }
        assertEquals(2, delivered.size());
        assertEquals(1, failures.size());
        assertEquals(ApplyFailure.Cause.APPLY_THREW, failures.getFirst().cause());
        assertEquals(2, failures.getFirst().height());
        assertEquals("cannot apply", failures.getFirst().error().getMessage());
        assertEquals(1, port.height());
    }
}
