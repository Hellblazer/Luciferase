/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.ownership.proto.AppliedAbove;
import com.hellblazer.luciferase.lucien.ownership.proto.BatchRecord;
import com.hellblazer.luciferase.lucien.ownership.proto.Checkpoint;
import com.hellblazer.luciferase.lucien.ownership.proto.ContentKind;
import com.hellblazer.luciferase.lucien.ownership.proto.EntityStateRecord;
import com.hellblazer.luciferase.lucien.ownership.proto.HandoverStateRecord;
import com.hellblazer.luciferase.lucien.ownership.proto.NodeMessageRecord;
import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/** The batch format, the checkpoint form of the maps, and how a log reports a batch a node cannot apply. */
@Timeout(60)
class OwnershipWireTest {

    private static final EntityState FULL = new EntityState(new Point3d(0.25, 0.5, -0.0), new Vector3f(1, -2, 3),
                                                            EntityType.PREDATOR, 0.125f, 7L,
                                                            new BehaviourMemory("prey-1", 1, 2, 3, 4, 5),
                                                            EntityState.ContentKind.STRING, "cargo: \u00e9t\u00e9");
    private static final EntityState BARE = new EntityState(new Point3d(1, 2, 3), null, null, 0f, 0L, null, null, null);

    private static EntityState carrying(EntityState.ContentKind kind, String content) {
        return new EntityState(new Point3d(1, 2, 3), null, null, 0f, 0L, null, kind, content);
    }

    @Test
    void aBatchComesBackFromItsBytesWithEveryField() {
        var move = new Move("e", 3, BUBBLE_A, 7, BUBBLE_B, FULL);
        var bare = new Move("f", 0, BUBBLE_C, Long.MAX_VALUE, BUBBLE_A, BARE);
        var batch = new Batch(Batch.FORMAT, new BatchId(A, Long.MIN_VALUE, 9), false, List.of(), C, 42,
                              List.of(move, bare), List.of(new Removal("h", 2, BUBBLE_C, 5)),
                              List.of(new Arrival("i", 1), new Arrival("j", Long.MAX_VALUE)),
                              List.of(new Release("k", 4), new Release("l", 5)),
                              List.of(new Silent(B, 6, 7), new Silent(C, 8, 9, true)), 17);
        var back = OwnershipCodec.decode(OwnershipCodec.encode(batch));
        assertEquals(batch, back);
        var opening = new Batch(Batch.FORMAT, new BatchId(B, 1, 0), true, seed(), null, 0, List.of(), List.of(), 0);
        assertEquals(opening, OwnershipCodec.decode(OwnershipCodec.encode(opening)));
    }

    /** Maps with every kind of entry: owned, tombstoned, gaps in a run, closed runs, a padding mark, a placement. */
    private static OwnershipMaps maps(boolean reversed) {
        var world = World.open();
        for (var id : reversed ? List.of("z", "m", "a") : List.of("a", "m", "z")) {
            world.a().createPastTheMinter(id, cell(1));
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
        world.b().createPastTheMinter("later", cell(2));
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
        var restored = OwnershipMaps.restore(bytes, maps.height());
        assertEquals(maps.height(), restored.height());
        assertArrayEquals(bytes, restored.checkpoint());
        assertEquals(maps.ownership().entities(), restored.ownership().entities());
        assertEquals(maps.ownership().tombstones(), restored.ownership().tombstones());
        assertEquals(maps.ownership().nodes(), restored.ownership().nodes());
        assertEquals(List.copyOf(maps.placement().entries()), List.copyOf(restored.placement().entries()));
        assertEquals(maps.ownership().highestTombstone(), restored.ownership().highestTombstone());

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

    private static Batch opening(Digest node, List<PlacementEntry> seed) {
        return new Batch(Batch.FORMAT, new BatchId(node, 1, 0), false, seed, null, 0, List.of(), List.of(), 0);
    }

    private static Batch moving(Digest source, Move... moves) {
        return new Batch(Batch.FORMAT, new BatchId(source, 1, 1), false, List.of(), null, 0, List.of(moves), List.of(),
                         3);
    }

    @Test
    void aWaitComesBackFromACheckpointAsPartOfItsEntry() throws Exception {
        var maps = new OwnershipMaps();
        maps.apply(opening(A, seed()), 1);
        maps.apply(opening(B, List.of()), 2);
        maps.apply(moving(A, moveFrom(A, "waits", 0, BUBBLE_B, FULL),
                          moveFrom(A, "stays", 0, BUBBLE_A, BARE)), 3);
        var restored = OwnershipMaps.restore(maps.checkpoint(), 3);
        assertEquals(maps, restored);
        assertArrayEquals(maps.checkpoint(), restored.checkpoint());
        assertEquals(maps.ownership().entities(), restored.ownership().entities());
        assertEquals(new OwnershipMap.Wait(A, 1, 1), restored.ownership().awaited("waits").orElseThrow());
        assertEquals(java.util.Set.of("waits"), restored.ownership().waiting());

        // The arrival ends it on both, and shows in the bytes.
        var before = maps.checkpoint();
        var arrival = new Batch(Batch.FORMAT, new BatchId(B, 1, 1), false, List.of(), null, 0, List.of(), List.of(),
                                List.of(new Arrival("waits", 1)), List.of(), 3);
        assertEquals(maps.apply(arrival, 4), restored.apply(arrival, 4));
        assertArrayEquals(maps.checkpoint(), restored.checkpoint());
        assertFalse(java.util.Arrays.equals(before, maps.checkpoint()));

        var good = Checkpoint.parseFrom(before);
        var at = good.getOwnedList().stream().map(e -> e.getEntityId()).toList().indexOf("waits");
        var entry = good.getOwned(at);
        var broken = new LinkedHashMap<String, Checkpoint>();
        broken.put("for no node",
                   good.toBuilder()
                       .setOwned(at, entry.toBuilder().setAwaited(entry.getAwaited().toBuilder().clearFrom()))
                       .build());
        for (var version : List.of(0L, 2L)) {
            broken.put("version " + version,
                       good.toBuilder()
                           .setOwned(at, entry.toBuilder()
                                              .setAwaited(entry.getAwaited().toBuilder().setVersion(version)))
                           .build());
        }
        broken.forEach((what, bytes) -> assertThrows(IllegalArgumentException.class,
                                                     () -> OwnershipMaps.restore(bytes.toByteArray(), 3), what));
    }

    @Test
    void aStateMessageComesBackFromItsBytesAndAMalformedOneIsRefused() throws Exception {
        for (var message : List.of(new HandoverState("e", 1, FULL), new HandoverState("f", 7, BARE),
                                   new HandoverState("gone", 2, null))) {
            assertEquals(message, OwnershipCodec.decodeState(OwnershipCodec.encode(message)));
        }
        var good = HandoverStateRecord.parseFrom(OwnershipCodec.encode(new HandoverState("e", 1, FULL)));
        var gone = HandoverStateRecord.parseFrom(OwnershipCodec.encode(new HandoverState("e", 1, null)));
        assertTrue(gone.getRemoved() && !gone.hasState());
        var broken = new LinkedHashMap<String, HandoverStateRecord>();
        broken.put("no state and not removed", good.toBuilder().clearState().build());
        broken.put("a state and removed", good.toBuilder().setRemoved(true).build());
        broken.put("no identifier", good.toBuilder().clearEntityId().build());
        broken.put("a version no move produces", good.toBuilder().setVersion(0).build());
        broken.forEach((what, record) -> assertThrows(IllegalArgumentException.class,
                                                      () -> OwnershipCodec.decodeState(record.toByteArray()), what));
        assertThrows(UnknownBatchFormatException.class, () -> OwnershipCodec.decodeState(
        good.toBuilder().setFormat(Batch.FORMAT + 1).build().toByteArray()));
        assertThrows(IllegalArgumentException.class, () -> OwnershipCodec.decodeState(new byte[] { 1, 2, 3 }));
    }

    @Test
    void theMessagesOfARegionThatMovesComeBackFromTheirBytes() {
        var region = new UUID(0, 7);
        var state = new RegionState(region, 3, List.of(new RegionState.Resident("e", 2, FULL, false),
                                                       new RegionState.Resident("f", 0, BARE, false)));
        for (var message : List.of(new RegionGiven(5, state),
                                   new RegionAsk(B, List.of(new RegionMove.Given(region, 3))))) {
            assertEquals(message, OwnershipCodec.decodeMessage(OwnershipCodec.encodeMessage(message)));
        }
    }

    @Test
    void anArrivalOrAReleaseThatNoNodeCouldMakeIsRefused() throws Exception {
        for (var version : List.of(0L, -1L)) {
            assertThrows(IllegalArgumentException.class, () -> new Arrival("e", version));
            assertThrows(IllegalArgumentException.class, () -> new Release("e", version));
        }
        assertThrows(IllegalArgumentException.class, () -> new Arrival("", 1));
        assertThrows(IllegalArgumentException.class, () -> new Release("half\uD800", 1));
        var record = BatchRecord.parseFrom(OwnershipCodec.encode(
        new Batch(Batch.FORMAT, new BatchId(A, 1, 1), false, List.of(), null, 0, List.of(), List.of(),
                  List.of(new Arrival("e", 1)), List.of(new Release("f", 1)), 0)));
        var broken = List.of(record.toBuilder().setArrivals(0, record.getArrivals(0).toBuilder().clearVersion()).build(),
                             record.toBuilder().setReleases(0, record.getReleases(0).toBuilder().clearEntityId()).build());
        broken.forEach(bytes -> assertThrows(IllegalArgumentException.class,
                                             () -> OwnershipCodec.decode(bytes.toByteArray()), bytes::toString));
    }

    @Test
    void theOrderBatchesMadeTheEntriesInDoesNotShowInTheBytes() {
        var fromA = moving(A, moveFrom(A, "z", 0, BUBBLE_B, BARE),
                           moveFrom(A, "a", 0, BUBBLE_C, BARE));
        var fromC = moving(C, moveFrom(C, "m", 0, BUBBLE_A, BARE));
        var orders = List.of(List.of(opening(A, seed()), opening(B, List.of()), opening(C, List.of()), fromA, fromC),
                             List.of(opening(C, List.of()), opening(B, List.of()), opening(A, seed()), fromC, fromA));
        var bytes = new ArrayList<byte[]>();
        for (var order : orders) {
            var maps = new OwnershipMaps();
            for (int i = 0; i < order.size(); i++) {
                assertEquals(ApplyResult.Status.APPLIED, maps.apply(order.get(i), i + 1).status());
            }
            assertEquals(3, maps.ownership().entities().size());
            bytes.add(maps.checkpoint());
        }
        assertArrayEquals(bytes.getFirst(), bytes.getLast());
    }

    @Test
    void aMoveWithAPartMissingOrAnIdentifierThatCannotBeWrittenIsRefused() throws Exception {
        var batch = moving(A, moveFrom(A, "e", 0, BUBBLE_B, FULL));
        var record = BatchRecord.parseFrom(OwnershipCodec.encode(batch));
        var move = record.getMoves(0);
        var broken = new LinkedHashMap<String, BatchRecord>();
        broken.put("no state", record.toBuilder().setMoves(0, move.toBuilder().clearState()).build());
        broken.put("no memory", record.toBuilder()
                                      .setMoves(0, move.toBuilder()
                                                       .setState(move.getState().toBuilder().clearMemory()))
                                      .build());
        broken.put("no target bubble",
                   record.toBuilder().setMoves(0, move.toBuilder().clearTarget()).build());
        broken.put("no region", record.toBuilder().setMoves(0, move.toBuilder().clearRegion()).build());
        broken.put("no epoch", record.toBuilder().setMoves(0, move.toBuilder().clearEpoch()).build());
        broken.put("empty id", record.toBuilder().setMoves(0, move.toBuilder().setEntityId("")).build());
        broken.put("algorithm + 256", record.toBuilder()
                                            .setNode(record.getNode().toBuilder()
                                                           .setAlgorithm(record.getNode().getAlgorithm() + 256))
                                            .build());
        broken.put("a word short",
                   record.toBuilder().setNode(record.getNode().toBuilder().clearHash().addHash(1)).build());
        broken.forEach((what, bytes) -> assertThrows(IllegalArgumentException.class,
                                                     () -> OwnershipCodec.decode(bytes.toByteArray()), what));
        for (var id : List.of("", "half\uD800", "\uDC00")) {
            assertThrows(IllegalArgumentException.class, () -> moveFrom(A, id, 0, BUBBLE_B, FULL), id);
            assertThrows(IllegalArgumentException.class, () -> removalAt(B, id, 1), id);
        }
        assertThrows(IllegalArgumentException.class,
                     () -> new EntityState(new Point3d(), null, null, 0f, 0L,
                                           new BehaviourMemory("\uD800", 0, 0, 0), null, null));
        // A pair of surrogates is one character and goes through.
        var paired = moving(A, moveFrom(A, "e\uD83D\uDE00", 0, BUBBLE_B, FULL));
        assertEquals(paired, OwnershipCodec.decode(OwnershipCodec.encode(paired)));
    }

    @Test
    void contentComesBackFromABatchAndFromACheckpointAndAbsentContentStaysAbsent() throws Exception {
        var text = carrying(EntityState.ContentKind.STRING, "");
        var type = carrying(EntityState.ContentKind.TYPE, EntityType.PREDATOR.name());
        var batch = moving(A, moveFrom(A, "text", 0, BUBBLE_B, text),
                           moveFrom(A, "type", 0, BUBBLE_B, type),
                           moveFrom(A, "bare", 0, BUBBLE_B, BARE));
        var bytes = OwnershipCodec.encode(batch);
        assertEquals(batch, OwnershipCodec.decode(bytes));
        var bare = BatchRecord.parseFrom(bytes).getMoves(2).getState();
        assertFalse(bare.hasContent());
        assertEquals(0, bare.getContentKindValue());

        var maps = new OwnershipMaps();
        maps.apply(opening(A, seed()), 1);
        maps.apply(opening(B, List.of()), 2);
        maps.apply(batch, 3);
        var restored = OwnershipMaps.restore(maps.checkpoint(), maps.height());
        var entities = restored.ownership().entities();
        assertEquals(text, entities.get("text").state());
        assertEquals("", entities.get("text").state().content(), "empty content is content");
        assertEquals(type, entities.get("type").state());
        assertNull(entities.get("bare").state().content());
        assertEquals(EntityState.ContentKind.NONE, entities.get("bare").state().contentKind());
        assertArrayEquals(maps.checkpoint(), restored.checkpoint());
    }

    @Test
    void contentAboveTheSizeLimitOrThatNoEntityCouldHoldIsRefused() throws Exception {
        assertEquals(4096, EntityState.MAX_CONTENT_BYTES);
        var most = "x".repeat(4096);
        var mostOfTwoByteCharacters = "\u00e9".repeat(2048);
        for (var content : List.of(most, mostOfTwoByteCharacters)) {
            var batch = moving(A, moveFrom(A, "e", 0, BUBBLE_B, carrying(EntityState.ContentKind.STRING, content)));
            assertEquals(batch, OwnershipCodec.decode(OwnershipCodec.encode(batch)));
        }
        for (var content : List.of(most + "x", mostOfTwoByteCharacters + "\u00e9", "half\uD800")) {
            assertThrows(IllegalArgumentException.class, () -> carrying(EntityState.ContentKind.STRING, content));
        }
        assertThrows(IllegalArgumentException.class, () -> carrying(EntityState.ContentKind.STRING, null));
        assertThrows(IllegalArgumentException.class, () -> carrying(EntityState.ContentKind.NONE, "x"));
        assertThrows(IllegalArgumentException.class, () -> carrying(null, "x"));
        assertThrows(IllegalArgumentException.class, () -> carrying(EntityState.ContentKind.TYPE, "DRAGON"));

        var good = BatchRecord.parseFrom(OwnershipCodec.encode(
        moving(A, moveFrom(A, "e", 0, BUBBLE_B, carrying(EntityState.ContentKind.STRING, "AAAA")))));
        var move = good.getMoves(0);
        var state = move.getState();
        var broken = new LinkedHashMap<String, BatchRecord>();
        Function<EntityStateRecord.Builder, BatchRecord> with = changed -> good.toBuilder()
                                                                              .setMoves(0, move.toBuilder()
                                                                                               .setState(changed))
                                                                              .build();
        broken.put("too long", with.apply(state.toBuilder().setContent(most + "x")));
        broken.put("a kind and no content", with.apply(state.toBuilder().clearContent()));
        broken.put("content and no kind", with.apply(state.toBuilder().clearContentKind()));
        broken.put("a kind nobody knows", with.apply(state.toBuilder().setContentKindValue(7)));
        broken.put("a kind nobody knows and no content",
                   with.apply(state.toBuilder().clearContent().setContentKindValue(7)));
        broken.put("no such type", with.apply(state.toBuilder()
                                                   .setContentKind(ContentKind.CONTENT_TYPE)
                                                   .setContent("DRAGON")));
        broken.forEach((what, record) -> assertThrows(IllegalArgumentException.class,
                                                      () -> OwnershipCodec.decode(record.toByteArray()), what));

        // Bytes that are not UTF-8: the parser refuses them.
        var bytes = good.toByteArray();
        var at = new String(bytes, StandardCharsets.ISO_8859_1).indexOf("AAAA");
        bytes[at] = (byte) 0xff;
        assertThrows(IllegalArgumentException.class, () -> OwnershipCodec.decode(bytes));
    }

    @Test
    void aCheckpointThatNoMapsCouldHaveWrittenIsRefused() throws Exception {
        var maps = maps(false);
        var good = Checkpoint.parseFrom(maps.checkpoint());
        var owned = good.getOwned(0);
        var broken = new LinkedHashMap<String, Checkpoint>();
        broken.put("an entity twice", good.toBuilder().addOwned(owned).build());
        broken.put("owned and removed", good.toBuilder()
                                            .addOwned(owned.toBuilder()
                                                           .setEntityId(good.getTombstones(0).getEntityId()))
                                            .build());
        broken.put("no state", good.toBuilder().setOwned(0, owned.toBuilder().clearState()).build());
        broken.put("never moved", good.toBuilder().setOwned(0, owned.toBuilder().setVersion(0)).build());
        broken.put("a node twice", good.toBuilder().addNodes(good.getNodes(0)).build());
        var node = good.getNodes(0);
        broken.put("closed and current",
                   good.toBuilder().setNodes(0, node.toBuilder().addClosed(node.getRun())).build());
        broken.put("above no gap", good.toBuilder()
                                       .setNodes(0, node.toBuilder()
                                                        .addAbove(AppliedAbove.newBuilder()
                                                                              .setSequence(node.getAppliedThrough()
                                                                                           + 1)))
                                       .build());
        broken.put("a bubble twice", good.toBuilder().addPlacement(good.getPlacement(0)).build());
        broken.forEach((what, bytes) -> assertThrows(IllegalArgumentException.class, () -> OwnershipMaps.restore(
        bytes.toByteArray(), maps.height()), what));
        assertThrows(IllegalArgumentException.class, () -> OwnershipMaps.restore(maps.checkpoint(), 0),
                     "a removal after the checkpoint's height");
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
        assertThrows(UnknownBatchFormatException.class, () -> OwnershipMaps.restore(checkpoint, 0));
        assertThrows(IllegalArgumentException.class, () -> OwnershipCodec.decode(new byte[] { 1, 2, 3 }));
    }

    // A direct world (format 7).

    private static Batch direct(RegionItems items) {
        return new Batch(Batch.DIRECT_FORMAT, new BatchId(A, 1, 1), false, List.of(), C, 42, List.of(), List.of(),
                         List.of(), List.of(), List.of(new Silent(B, 6, 7)), items, 17);
    }

    @Test
    void aDirectBatchComesBackFromItsBytesWithItsKeepersAndTicks() {
        var items = new RegionItems(new BackupName(4, 9), new Keepers(Map.of(B, Long.MIN_VALUE, C, 8L)),
                                    List.of(new RegionArrival(BUBBLE_A, 3, 4), new RegionArrival(BUBBLE_B, 1, 2)), null,
                                    List.of());
        var batch = direct(items);
        assertEquals(batch, OwnershipCodec.decode(OwnershipCodec.encode(batch), WorldKind.DIRECT));
        var opening = seeding(Batch.DIRECT_FORMAT, null, new UUID(-1, 2));
        assertEquals(opening, OwnershipCodec.decode(OwnershipCodec.encode(opening), WorldKind.DIRECT));
    }

    @Test
    void aDirectBatchComesBackWithItsMarkOrTheSaveItWouldLoad() {
        for (var mark : List.of(Batch.Mark.SAVE, Batch.Mark.STOP, Batch.Mark.GO_ON)) {
            var batch = directly(List.of(), List.of(), List.of(), List.of(), RegionItems.NONE, mark);
            assertEquals(batch, OwnershipCodec.decode(OwnershipCodec.encode(batch), WorldKind.DIRECT));
        }
        var loading = seeding(Batch.DIRECT_FORMAT, World.digest("save"), new UUID(3, 4));
        assertEquals(loading, OwnershipCodec.decode(OwnershipCodec.encode(loading), WorldKind.DIRECT));
    }

    @Test
    void onlyASeedOfADirectWorldNamesAWorldAndItAlwaysDoes() {
        var nameless = seeding(Batch.DIRECT_FORMAT, null, null);
        assertThrows(IllegalArgumentException.class,
                     () -> OwnershipCodec.decode(OwnershipCodec.encode(nameless), WorldKind.DIRECT));
        assertThrows(IllegalArgumentException.class,
                     () -> new OwnershipMaps(WorldKind.DIRECT).apply(nameless, 1));
        var named = seeding(Batch.FORMAT, null, new UUID(3, 4));
        assertThrows(IllegalArgumentException.class, () -> OwnershipCodec.decode(OwnershipCodec.encode(named)));
        assertThrows(IllegalArgumentException.class, () -> new OwnershipMaps().apply(named, 1));
        assertThrows(IllegalArgumentException.class,
                     () -> new Batch(Batch.DIRECT_FORMAT, new BatchId(B, 1, 0), false, List.of(), null, null, 0,
                                     List.of(), List.of(), List.of(), List.of(), List.of(), RegionItems.NONE,
                                     Batch.Mark.NONE, 0, new UUID(3, 4)), "a name and no regions");
    }

    private static Batch seeding(int format, Digest loads, UUID world) {
        return new Batch(format, new BatchId(B, 1, 0), false, seed(), loads, null, 0, List.of(), List.of(), List.of(),
                         List.of(), List.of(), RegionItems.NONE, Batch.Mark.NONE, 0, world);
    }

    @Test
    void aDirectBatchWithAnythingOfTheLoggedWayDoesNotDecode() {
        var broken = new LinkedHashMap<String, Batch>();
        var none = RegionItems.NONE;
        var move = new Move("e", 0, BUBBLE_A, 1, BUBBLE_B, BARE);
        broken.put("a move", directly(List.of(move), List.of(), List.of(), List.of(), none, Batch.Mark.NONE));
        broken.put("a removal", directly(List.of(), List.of(new Removal("e", 2, BUBBLE_A, 1)), List.of(), List.of(),
                                         none, Batch.Mark.NONE));
        broken.put("an arrival", directly(List.of(), List.of(), List.of(new Arrival("e", 1)), List.of(), none,
                                          Batch.Mark.NONE));
        broken.put("a release", directly(List.of(), List.of(), List.of(), List.of(new Release("e", 1)), none,
                                         Batch.Mark.NONE));
        broken.put("a region move", direct(new RegionItems(null, List.of(), new RegionMove(B, List.of(
        new RegionMove.Given(BUBBLE_A, 1)), List.of()), List.of())));
        broken.put("a takeover with an arrived region", direct(new RegionItems(null, List.of(), null, List.of(
        new Takeover(B, 1, new BackupName(1, 1), List.of(new Takeover.Taken(BUBBLE_B, A, true)), List.of(),
                     List.of())))));
        broken.put("an arrival that names no backup",
                   direct(new RegionItems(null, List.of(new RegionArrival(BUBBLE_A, 1)), null, List.of())));
        broken.forEach((what, batch) -> {
            var bytes = OwnershipCodec.encode(batch);
            assertThrows(IllegalArgumentException.class, () -> OwnershipCodec.decode(bytes, WorldKind.DIRECT), what);
            var maps = new OwnershipMaps(WorldKind.DIRECT);
            var before = maps.checkpoint();
            assertThrows(IllegalArgumentException.class, () -> maps.apply(batch, 1), what);
            assertArrayEquals(before, maps.checkpoint(), what);
        });
    }

    private static Batch directly(List<Move> moves, List<Removal> removals, List<Arrival> arrivals,
                                  List<Release> releases, RegionItems regions, Batch.Mark mark) {
        return new Batch(Batch.DIRECT_FORMAT, new BatchId(A, 1, 1), false, List.of(), null, null, 0, moves, removals,
                         arrivals, releases, List.of(), regions, mark, 0);
    }

    @Test
    void aLoggedBatchWithAnythingOfTheDirectWayDoesNotDecode() {
        var broken = new LinkedHashMap<String, RegionItems>();
        broken.put("keepers", new RegionItems(new BackupName(1, 1), new Keepers(Map.of(B, 1L)), List.of(), null,
                                              List.of()));
        broken.put("an arrival that names a backup",
                   new RegionItems(null, List.of(new RegionArrival(BUBBLE_A, 1, 1)), null, List.of()));
        broken.forEach((what, items) -> {
            var batch = new Batch(Batch.FORMAT, new BatchId(A, 1, 1), false, List.of(), null, 0, List.of(), List.of(),
                                  List.of(), List.of(), List.of(), items, 0);
            var bytes = OwnershipCodec.encode(batch);
            assertThrows(IllegalArgumentException.class, () -> OwnershipCodec.decode(bytes), what);
            assertThrows(IllegalArgumentException.class, () -> new OwnershipMaps().apply(batch, 1), what);
        });
        assertThrows(IllegalArgumentException.class,
                     () -> new RegionItems(null, new Keepers(Map.of(B, 1L)), List.of(), null, List.of()),
                     "keepers of no backup");
    }

    @Test
    void aBackupComesBackWithTheBasesItKnew() {
        var backup = new Backup(A, 1, new BackupName(4, 9), List.of(), List.of(), List.of(),
                                Map.of(BUBBLE_A, new BaseName(A, 1, new BackupName(3, 8)), BUBBLE_B,
                                       new BaseName(B, -5, new BackupName(7, 2))));
        assertEquals(backup, OwnershipCodec.decodeMessage(OwnershipCodec.encodeMessage(backup)));
        var bare = new Backup(A, 1, new BackupName(4, 9), List.of(), List.of(), List.of());
        assertEquals(Map.of(), bare.bases());
        assertEquals(bare, OwnershipCodec.decodeMessage(OwnershipCodec.encodeMessage(bare)));
    }

    @Test
    void aBackupThatNamesTwoBasesOfOneRegionDoesNotDecode() throws InvalidProtocolBufferException {
        var backup = new Backup(A, 1, new BackupName(4, 9), List.of(), List.of(), List.of(),
                                Map.of(BUBBLE_A, new BaseName(A, 1, new BackupName(3, 8))));
        var message = NodeMessageRecord.parseFrom(OwnershipCodec.encodeMessage(backup));
        var twice = message.toBuilder()
                           .setBackup(message.getBackup().toBuilder().addBases(message.getBackup().getBases(0)))
                           .build()
                           .toByteArray();
        assertThrows(IllegalArgumentException.class, () -> OwnershipCodec.decodeMessage(twice));
    }

    @Test
    void theLogReportsABatchOfAnUnknownFormatAndDeliversNothingAfterIt() {
        var world = World.open();
        var next = new Batch(Batch.FORMAT + 1, new BatchId(World.digest("newer"), 1, 0), false, List.of(), null, 0,
                             List.of(), List.of(), 0);
        world.a().createPastTheMinter("e", cell(1));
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
