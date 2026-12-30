/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.forest.ghost.grpc;

import com.hellblazer.luciferase.common.grpc.GrpcCredentialFactory;
import com.hellblazer.luciferase.common.grpc.GrpcServerHardening;
import com.hellblazer.luciferase.common.grpc.PeerVerifier;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.distributed.RankBounds;
import com.hellblazer.luciferase.geometry.MortonCurve;
import com.hellblazer.luciferase.lucien.BulkOperationConfig;
import com.hellblazer.luciferase.lucien.distributed.TestCertificates;
import com.hellblazer.luciferase.lucien.entity.EntityData;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.ghost.ContentSerializer;
import com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostAlgorithm;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostBoundaryDetector;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostChannel;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.forest.ghost.PublishingGhostChannel;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ghost resync by publish and fetch over mTLS: each rank publishes its boundary, and a synchronization puts each other
 * rank's publication in place of that rank's ghosts, whole or not at all.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class GhostPublishFetchTest {

    private static final long     TREE  = 7L;
    private static final byte     LEVEL = 10;
    private static final float    CELL  = 2048f;
    private static final Duration WAIT  = Duration.ofSeconds(30);

    private static TestCertificates.Identity identity;

    private final SimpleServiceDiscovery discovery = new SimpleServiceDiscovery(Map.of());
    private final List<GhostCommunicationManager<MortonKey, LongEntityID, String>> comms = new ArrayList<>();

    @BeforeAll
    static void certificate(@TempDir Path certDir) throws Exception {
        identity = TestCertificates.generate("ghost-rank", certDir);
    }

    @AfterEach
    void shutdown() {
        comms.forEach(GhostCommunicationManager::shutdown);
    }

    /** One forest, its ghosts worked out by hand: nothing here comes from the code that finds or builds them. */
    @Test
    void aFetchGivesExactlyTheGhostsOfTheCellsOnTheSeam() throws Exception {
        var publisher = node(0, new Text());
        var asker = node(1, new Text());
        publisher.insert(1, 0, 0, 0, "a");
        publisher.insert(2, 1, 0, 0, "b");
        publisher.octree.insert(new LongEntityID(3), new Point3f(22_828, 20_580, 20_580), LEVEL, "c"); // beside b
        publisher.insert(4, 5, 0, 0, "far from the seam");
        publisher.insert(5, 1, 1, 0, "touches the seam at an edge only");
        // Rank 1's cells: across a face of cell (1,0,0), and across another of cell (0,0,0)
        publisher.ownedBy(1, 2);
        publisher.manager.setElementOwner(key(0, 0, 1), 1);
        publisher.manager.publish();
        asker.manager.addKnownProcess(0);

        assertTrue(asker.sync().complete());

        var cell000 = new MortonKey(MortonCurve.encode(20_480, 20_480, 20_480), LEVEL);
        var cell100 = new MortonKey(MortonCurve.encode(22_528, 20_480, 20_480), LEVEL);
        assertEquals(Set.of(new Ghost(0, cell000, 1, new Point3f(20_580, 20_580, 20_580), "a"),
                            new Ghost(0, cell100, 2, new Point3f(22_628, 20_580, 20_580), "b"),
                            new Ghost(0, cell100, 3, new Point3f(22_828, 20_580, 20_580), "c")),
                     asker.manager.getGhostLayer()
                                  .getAllGhostElements()
                                  .stream()
                                  .map(g -> new Ghost(g.getOwnerRank(), g.getSpatialKey(), g.getEntityId().getValue(),
                                                      g.getPosition(), g.getContent()))
                                  .collect(Collectors.toSet()));
        assertEquals(3, asker.manager.getGhostLayer().getNumGhostElements());
    }

    private record Ghost(int owner, MortonKey key, long id, Point3f position, String content) {
    }

    @Test
    void aFetchCarriesAnEntityThatHasNoContent() throws Exception {
        var publisher = node(0, new Text());
        var asker = node(1, new Text());
        publisher.insert(1, 0, 0, 0, "a");
        publisher.insert(2, 0, 0, 0, null);
        publisher.ownedBy(1, 1);
        publisher.manager.publish();
        asker.manager.addKnownProcess(0);

        assertTrue(asker.sync().complete());

        assertEquals(Set.of("1=a", "2=null"),
                     asker.manager.getGhostLayer()
                                  .getAllGhostElements()
                                  .stream()
                                  .map(g -> g.getEntityId().getValue() + "=" + g.getContent())
                                  .collect(Collectors.toSet()));
    }

    /** The transport loses and alters nothing: an in-process exchange of the same scan gives the same ghosts. */
    @Test
    void publishAndFetchGivesEveryRankTheGhostsThatAnInProcessExchangeGivesIt() throws Exception {
        var pushed = new ConcurrentHashMap<Integer, Node>();
        for (var rank = 0; rank < 3; rank++) {
            var from = rank;
            pushed.put(rank, grid(new Node(rank, new InProcessChannel(from, pushed))));
        }
        var pulled = new ArrayList<Node>();
        for (var rank = 0; rank < 3; rank++) {
            pulled.add(grid(node(rank, new Text())));
        }
        // The push path sends the boundary that the last local rebuild found
        pushed.values().forEach(node -> node.manager.rebuildLocalGhostLayer());
        pushed.values().forEach(node -> assertTrue(node.sync().complete()));
        pulled.forEach(node -> node.manager.publish());

        pulled.forEach(node -> assertTrue(node.sync().complete()));

        for (var rank = 0; rank < 3; rank++) {
            var expected = pushed.get(rank).ghosts();
            assertFalse(expected.isEmpty(), "rank " + rank + " is given ghosts by the other ranks");
            assertEquals(expected, pulled.get(rank).ghosts(), "rank " + rank);
        }
        // Column 1 of rank 0 is on the seam with rank 1, and column 0 is not
        assertEquals(10, pulled.get(1).ghosts().stream().filter(ghost -> ghost.startsWith("0 ")).count());
    }

    @Test
    void ranksThatHaveAllPublishedAllInitializeFirstTime() throws Exception {
        var nodes = new ArrayList<Node>();
        for (var rank = 0; rank < 3; rank++) {
            nodes.add(grid(node(rank, new Text())));
        }
        nodes.forEach(node -> node.manager.publish());

        nodes.forEach(node -> node.manager.initialize(discovery));

        nodes.forEach(node -> {
            assertFalse(node.manager.isSyncOwed());
            assertFalse(node.ghosts().isEmpty());
        });
    }

    @Test
    void aRankThatInitializesBeforeItsPeersPublishStaysOwedAndSucceedsLater() throws Exception {
        var first = grid(node(0, new Text()));
        var second = grid(node(1, new Text()));
        var third = grid(node(2, new Text()));

        var failure = assertThrows(CompletionException.class, () -> first.manager.initialize(discovery));

        assertTrue(failure.getCause().getMessage().contains("has published nothing"), failure.getCause()::getMessage);
        assertTrue(first.manager.isSyncOwed());
        second.manager.publish();
        assertThrows(CompletionException.class, first.manager::synchronizeIfDue, "one peer has still not published");
        assertTrue(first.manager.isSyncOwed());
        var held = first.ghosts();
        assertFalse(held.isEmpty(), "what the peer that has published holds is taken meanwhile");
        third.manager.publish();

        first.manager.synchronizeIfDue();

        assertFalse(first.manager.isSyncOwed());
        assertTrue(first.ghosts().containsAll(held), "nothing held is lost");
    }

    @Test
    void aRankThatHasPublishedNothingFailsTheFetchAndKeepsItsGhosts() throws Exception {
        var pair = pair(new Text(), new Text());
        var held = pair.asker.ghosts();
        pair.publisher.channel().withdraw();

        var outcome = pair.asker.sync();

        assertEquals(List.of(1), outcome.failed());
        assertEquals(held, pair.asker.ghosts());
        assertFetchFails(pair.asker, 1, "has published nothing for tree " + TREE);
    }

    @Test
    void aLayerRegisteredByHandIsNotAPublication() throws Exception {
        var asker = node(0, new Text());
        var other = node(1, new Text());
        var layer = new GhostLayer<MortonKey, LongEntityID, String>(GhostType.FACES);
        layer.addGhostElement(new GhostElement<>(new MortonKey(1L, LEVEL), new LongEntityID(1), "by hand",
                                                 new Point3f(1, 1, 1), 1, TREE));
        other.comm.addGhostLayer(TREE, layer);

        assertFetchFails(asker, 1, "has published nothing");
    }

    @Test
    void aSilentRankTimesOutAndKeepsItsGhosts() throws Exception {
        var release = new CountDownLatch(1);
        var peer = new Text();
        var pair = pair(new Text(), peer);
        var held = pair.asker.ghosts();
        peer.onSerialize.set(content -> await(release));
        try {
            var outcome = pair.asker.manager.synchronizeWithAllProcesses(Duration.ofSeconds(2));

            assertEquals(List.of(1), outcome.timedOut());
            assertEquals(held, pair.asker.ghosts());
            assertTrue(pair.asker.manager.isSyncOwed());
        } finally {
            release.countDown();
        }
    }

    @Test
    void aServerThatFailsPartWayThroughAReplyLeavesTheGhostsAsTheyWere() throws Exception {
        var peer = new Text();
        var pair = pair(new Text(), peer);
        var held = pair.asker.ghosts();
        pair.publisher.entity(1, 100, "new");
        pair.publisher.manager.publish();
        var serialized = new ArrayList<String>();
        peer.onSerialize.set(content -> {
            serialized.add(content);
            if (serialized.size() == 2) {
                throw new IllegalStateException("broke off");
            }
        });

        var outcome = pair.asker.sync();

        assertEquals(List.of(1), outcome.failed());
        assertEquals(2, serialized.size(), "the server had begun the reply");
        assertEquals(held, pair.asker.ghosts());
    }

    @Test
    void anElementThatCannotBeReadFailsTheWholeFetch() throws Exception {
        var reader = new Text();
        var pair = pair(reader, new Text());
        var held = pair.asker.ghosts();
        pair.publisher.entity(1, 100, "poison");
        pair.publisher.entity(1, 101, "new");
        pair.publisher.manager.publish();
        reader.poison = "poison";

        var outcome = pair.asker.sync();

        assertEquals(List.of(1), outcome.failed());
        assertEquals(held, pair.asker.ghosts(), "neither the readable elements nor the loss of the old ones");
    }

    @Test
    void aFetchThatOverlapsANewPublicationTakesOneOfThemWhole() throws Exception {
        var peer = new Text();
        var pair = pair(new Text(), peer);
        var older = pair.asker.ghosts();
        pair.publisher.entity(1, 100, "new");
        pair.publisher.entity(1, 101, "new");
        peer.onSerialize.set(content -> {
            // The reply is being built from the publication of "older": another takes its place
            peer.onSerialize.set(ignored -> {
            });
            pair.publisher.manager.publish();
        });

        var outcome = pair.asker.sync();

        assertTrue(outcome.complete(), outcome::toString);
        assertEquals(older, pair.asker.ghosts(), "the publication that was being answered, whole");
        assertTrue(pair.asker.sync().complete());
        assertEquals(older.size() + 2, pair.asker.ghosts().size(), "the next synchronization catches up");
    }

    @Test
    void aPublishersVersionsRiseWhileItsClockStandsStill() throws Exception {
        var pair = pair(new Text(), new Text());
        pair.publisher.comm.setClock(new TestClock(1_000L));

        pair.publisher.manager.publish();
        var first = pair.asker.channel().fetch(1).join().version();
        pair.publisher.manager.publish();
        var second = pair.asker.channel().fetch(1).join().version();

        assertTrue(second > first, first + " then " + second);
    }

    @Test
    void aRestartedRankWhoseClockIsBehindIsRefusedUntilItIsRemovedAndAddedAgain() throws Exception {
        var asker = node(0, new Text());
        var publisher = node(1, new Text());
        publisher.comm.setClock(new TestClock(10_000L));
        publisher.cell(1, 1);
        publisher.ownedBy(0, 0);
        publisher.manager.publish();
        asker.manager.addKnownProcess(1);
        assertTrue(asker.sync().complete());
        var held = asker.ghosts();

        // Rank 1 starts again, with its clock behind. The asker reaches it over a new connection
        var restarted = node(1, new Text());
        restarted.comm.setClock(new TestClock(5_000L));
        restarted.entity(1, 200, "after restart");
        restarted.ownedBy(0, 0);
        restarted.manager.publish();
        asker.reconnect();

        var refused = asker.sync();
        assertEquals(List.of(1), refused.failed());
        assertEquals(held, asker.ghosts());

        asker.manager.removeKnownProcess(1);
        assertTrue(asker.ghosts().isEmpty());
        asker.manager.addKnownProcess(1);
        assertTrue(asker.sync().complete());
        assertEquals(1, asker.ghosts().size());
        assertTrue(asker.ghosts().iterator().next().endsWith("after restart"), asker.ghosts()::toString);
    }

    @Test
    void aRankThatRejoinsAtANewAddressIsReachedOnceItIsRemovedAndAddedAgain() throws Exception {
        var asker = node(0, new Text());
        var publisher = node(1, new Text());
        publisher.cell(1, 1);
        publisher.ownedBy(0, 0);
        publisher.manager.publish();
        asker.manager.addKnownProcess(1);
        assertTrue(asker.sync().complete());

        // Rank 1 goes, and comes back on another port
        publisher.comm.shutdown();
        var moved = node(1, new Text());
        moved.entity(1, 200, "moved");
        moved.ownedBy(0, 0);
        moved.manager.publish();
        assertEquals(List.of(1), asker.sync().failed(), "the connection held is to where rank 1 was");

        asker.manager.removeKnownProcess(1);
        asker.manager.addKnownProcess(1);

        var outcome = asker.sync();
        assertTrue(outcome.complete(), outcome::toString);
        assertEquals(1, asker.ghosts().size());
        assertTrue(asker.ghosts().iterator().next().endsWith("moved"), asker.ghosts()::toString);
    }

    @Test
    void aSecondChannelOfAManagerCannotPublishATreeAlreadyPublished() throws Exception {
        var asker = node(0, new Text());
        var publisher = node(1, new Text());
        publisher.cell(1, 1);
        publisher.ownedBy(0, 0);
        publisher.manager.publish();
        asker.manager.addKnownProcess(1);
        var second = new GrpcGhostChannel<>(publisher.comm, 1, TREE, GhostType.FACES);

        var refused = assertThrows(IllegalStateException.class, () -> second.publish(List.of()));

        assertTrue(refused.getMessage().contains("already published by another channel"), refused::getMessage);
        second.withdraw(); // of nothing it published
        assertTrue(asker.sync().complete());
        assertEquals(1, asker.ghosts().size(), "the first channel's publication stands");
        publisher.manager.shutdown();
        second.publish(List.of());
        assertTrue(asker.sync().complete());
        assertTrue(asker.ghosts().isEmpty());
    }

    /** What a rank answers with when its publication cannot be taken. */
    private enum Refusal {
        UNPUBLISHED, STALE, OVERSIZED
    }

    @ParameterizedTest
    @EnumSource(Refusal.class)
    void aBulkWriteRefusedByAPeersPublicationStoresNothingAndNoPeerSeesIt(Refusal refusal) throws Exception {
        var writer = writer(refusal);

        assertThrows(CompletionException.class,
                     () -> writer.octree.insertBatch(List.of(position(2, 0, 0), position(4, 0, 0)),
                                                     List.of("batch", "batch"), LEVEL));

        assertEquals(1, writer.octree.entityCount());
        var reader = node(2, new Text());
        reader.manager.addKnownProcess(0);
        assertTrue(reader.sync().complete());
        assertEquals(List.of("standing"), reader.manager.getGhostLayer()
                                                        .getAllGhostElements()
                                                        .stream()
                                                        .map(GhostElement::getContent)
                                                        .toList(), "what rank 0 publishes is what it holds");
    }

    @ParameterizedTest
    @EnumSource(Refusal.class)
    void insertAllThrowsItsEntrysFailureAheadOfAPeersRefusedPublication(Refusal refusal) throws Exception {
        var writer = writer(refusal);
        // Two entries are a batch that tells the ghost layer
        writer.octree.configureBulkOperations(new BulkOperationConfig().withBatchSize(2));

        var alone = assertThrows(CompletionException.class,
                                 () -> writer.octree.insertAll(List.of(entry(2, 2, position(2, 0, 0)),
                                                                       entry(3, 4, position(4, 0, 0)))));

        assertEquals(3, writer.octree.entityCount(), "insertAll keeps what it stored: " + alone.getMessage());
        var refused = assertThrows(IllegalArgumentException.class,
                                   () -> writer.octree.insertAll(List.of(entry(4, 5, position(5, 0, 0)),
                                                                         entry(5, 6, new Point3f(-1, -1, -1)))));
        assertEquals(List.of(CompletionException.class),
                     Arrays.stream(refused.getSuppressed()).map(Object::getClass).toList());
    }

    private static EntityData<LongEntityID, String> entry(long order, long id, Point3f position) {
        return new EntityData<>(new LongEntityID(id), position, LEVEL, "entry " + order, null);
    }

    /**
     * Rank 0 as an index with distributed ghosts and one entity, whose one other rank, rank 1, is as {@code refusal}
     * says.
     */
    private Writer writer(Refusal refusal) throws Exception {
        var asker = node(0, new Text(), refusal == Refusal.OVERSIZED ? 4_000
                                                                     : GrpcServerHardening.DEFAULT_MAX_INBOUND_MESSAGE_BYTES);
        var peer = node(1, new Text());
        peer.cell(1, 1);
        peer.ownedBy(0, 0);
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        octree.setGhostType(GhostType.FACES);
        octree.setupDistributedGhosts(asker.channel(), ContentSerializer.STRING_SERIALIZER, LongEntityID.class, 0, TREE);
        // Cells 0 and 3 are rank 1's, so what is at 1, 2 and 4 is on the boundary
        octree.setElementOwner(key(0, 0, 0), 1);
        octree.setElementOwner(key(3, 0, 0), 1);
        octree.insert(new LongEntityID(1_000), position(1, 0, 0), LEVEL, "standing");
        octree.addDistributedProcess(1);
        switch (refusal) {
            case UNPUBLISHED -> {
            }
            case STALE -> {
                peer.comm.setClock(new TestClock(10_000L));
                peer.manager.publish();
                octree.synchronizeDistributedGhosts();
                var restarted = node(1, new Text());
                restarted.comm.setClock(new TestClock(5_000L));
                restarted.ownedBy(0, 0);
                restarted.manager.publish();
                asker.comm.forgetRank(1); // reaches the one that started again
                // A synchronization that is refused is owed, so the next write runs one
                assertThrows(CompletionException.class, octree::synchronizeDistributedGhosts);
            }
            case OVERSIZED -> {
                peer.entity(1, 100, "x".repeat(5_000));
                peer.manager.publish();
            }
        }
        return new Writer(octree);
    }

    private record Writer(Octree<LongEntityID, String> octree) {
    }

    @Test
    void aReplyLargerThanTheAskersBoundFailsWholeAndNamesTheBound() throws Exception {
        var asker = node(0, new Text(), 4_000);
        var publisher = node(1, new Text());
        publisher.cell(1, 1);
        publisher.ownedBy(0, 0);
        publisher.manager.publish();
        asker.manager.addKnownProcess(1);
        assertTrue(asker.sync().complete());
        var held = asker.ghosts();
        publisher.entity(1, 100, "x".repeat(5_000));
        publisher.manager.publish();

        var outcome = asker.sync();

        assertEquals(List.of(1), outcome.failed());
        assertEquals(held, asker.ghosts());
        assertFetchFails(asker, 1, "accepts a reply of up to 4000 bytes");
    }

    @Test
    void aReplyFromAnotherRankThanTheOneAskedIsRefused() throws Exception {
        var pair = pair(new Text(), new Text());
        discovery.registerEndpoint(2, discovery.getEndpoint(1));

        assertFetchFails(pair.asker, 2, "the reply is from rank 1");
    }

    private static void assertFetchFails(Node asker, int rank, String why) {
        var failure = assertThrows(CompletionException.class, () -> asker.channel().fetch(rank).join());
        assertTrue(failure.getCause().getMessage().contains(why), failure.getCause()::getMessage);
    }

    /** Rank 0 holding rank 1's one ghost, both published through gRPC. */
    private Pair pair(Text askers, Text publishers) throws Exception {
        var asker = node(0, askers);
        var publisher = node(1, publishers);
        publisher.cell(1, 1);
        publisher.entity(1, 99, "older");
        publisher.ownedBy(0, 0);
        publisher.manager.publish();
        asker.manager.addKnownProcess(1);
        assertTrue(asker.sync().complete());
        assertEquals(2, asker.ghosts().size());
        return new Pair(asker, publisher);
    }

    /** Six columns of cells, two to each of three ranks. */
    private static Node grid(Node node) {
        for (var x = 0; x < 6; x++) {
            for (var y = 0; y < 3; y++) {
                for (var z = 0; z < 3; z++) {
                    var id = x * 100L + y * 10 + z;
                    if (x / 2 == node.rank) {
                        node.insert(id, x, y, z, "cell " + id);
                        if (y == 1 && z == 1) {
                            node.insert(1_000 + id, x, y, z, "second " + id);
                        }
                    } else {
                        node.manager.setElementOwner(key(x, y, z), x / 2);
                    }
                }
            }
        }
        for (var rank = 0; rank < 3; rank++) {
            if (rank != node.rank) {
                node.manager.addKnownProcess(rank);
            }
        }
        return node;
    }

    private static Point3f position(int x, int y, int z) {
        return new Point3f(10 * CELL + x * CELL + 100, 10 * CELL + y * CELL + 100, 10 * CELL + z * CELL + 100);
    }

    private static MortonKey key(int x, int y, int z) {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        octree.insert(new LongEntityID(1), position(x, y, z), LEVEL, "key");
        return octree.getSpatialKeys().iterator().next();
    }

    private Node node(int rank, Text serializer) throws Exception {
        return node(rank, serializer, GrpcServerHardening.DEFAULT_MAX_INBOUND_MESSAGE_BYTES);
    }

    private Node node(int rank, Text serializer, int maxReplyBytes) throws Exception {
        var comm = comm(rank, serializer, maxReplyBytes, discovery);
        comm.start();
        var node = new Node(rank, new Switchable(new GrpcGhostChannel<>(comm, rank, TREE, GhostType.FACES)));
        node.comm = comm;
        node.serializer = serializer;
        node.maxReplyBytes = maxReplyBytes;
        return node;
    }

    private GhostCommunicationManager<MortonKey, LongEntityID, String> comm(int rank, Text serializer,
                                                                            int maxReplyBytes,
                                                                            SimpleServiceDiscovery peers) {
        PeerVerifier pin = cert -> TestCertificates.fingerprint(cert).equals(identity.fingerprint())
                                   ? Optional.of(identity.fingerprint()) : Optional.empty();
        var comm = new GhostCommunicationManager<MortonKey, LongEntityID, String>(
        rank, "localhost", 0, serializer, LongEntityID.class, peers,
        GrpcCredentialFactory.serverAuth(identity.key(), identity.certificate(), pin),
        GrpcCredentialFactory.mtlsChannel(identity.key(), identity.certificate(), pin),
        GrpcServerHardening.DEFAULT_MAX_INBOUND_MESSAGE_BYTES, RankBounds.DEFAULT_MAX_RANK, maxReplyBytes);
        comms.add(comm);
        return comm;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private record Pair(Node asker, Node publisher) {
    }

    /** A rank: its index, and the manager that synchronizes it. */
    private final class Node {
        private final int                                                      rank;
        private final GhostChannel<MortonKey, LongEntityID, String>            channel;
        private final Octree<LongEntityID, String>                             octree;
        private final DistributedGhostManager<MortonKey, LongEntityID, String> manager;
        private GhostCommunicationManager<MortonKey, LongEntityID, String>     comm;
        private Text                                                           serializer;
        private int                                                            maxReplyBytes;

        private Node(int rank, GhostChannel<MortonKey, LongEntityID, String> channel) {
            this.rank = rank;
            this.channel = channel;
            this.octree = new Octree<>(new SequentialLongIDGenerator());
            var detector = new GhostBoundaryDetector<>(octree, octree.getNeighborDetector(), GhostType.FACES,
                                                       GhostAlgorithm.MINIMAL);
            detector.setCurrentRank(rank);
            this.manager = new DistributedGhostManager<>(octree, channel, detector);
        }

        /** An entity in cell (x, 0, 0), with an id and content of its own. */
        private void entity(int x, long id, String content) {
            insert(id, x, 0, 0, content);
        }

        /** The one entity of cell (x, 0, 0). */
        private void cell(int x, long id) {
            entity(x, id, "cell " + id);
        }

        private void insert(long id, int x, int y, int z, String content) {
            octree.insert(new LongEntityID(id), position(x, y, z), LEVEL, content);
        }

        /** Cell (x, 0, 0) belongs to another rank, which makes its neighbors here part of the boundary. */
        private void ownedBy(int other, int x) {
            manager.setElementOwner(key(x, 0, 0), other);
        }

        @SuppressWarnings("unchecked")
        private PublishingGhostChannel<MortonKey, LongEntityID, String> channel() {
            return (PublishingGhostChannel<MortonKey, LongEntityID, String>) channel;
        }

        /** Reach the other ranks over new connections from here on, as after they have started again. */
        private void reconnect() throws Exception {
            var again = comm(rank, serializer, maxReplyBytes, discovery);
            ((Switchable) channel).to.set(new GrpcGhostChannel<>(again, rank, TREE, GhostType.FACES));
        }

        private DistributedGhostManager.SyncOutcome sync() {
            return manager.synchronizeWithAllProcesses(WAIT);
        }

        /** The ghosts held, each as one line of all it carries. */
        private Set<String> ghosts() {
            return manager.getGhostLayer()
                          .getAllGhostElements()
                          .stream()
                          .map(g -> g.getOwnerRank() + " " + g.getGlobalTreeId() + " " + g.getSpatialKey() + " "
                                    + g.getEntityId().getValue() + " " + g.getPosition() + " " + g.getContent())
                          .collect(Collectors.toSet());
        }
    }

    /** Strings as bytes. A test can act while one is written, and can make one unreadable. */
    private static final class Text implements ContentSerializer<String> {
        private final AtomicReference<Consumer<String>> onSerialize = new AtomicReference<>(c -> {
        });
        private volatile String poison;

        @Override
        public byte[] serialize(String content) {
            onSerialize.get().accept(content);
            return content == null ? new byte[0] : content.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public String deserialize(byte[] bytes) {
            if (bytes.length == 0) {
                return null;
            }
            var content = new String(bytes, StandardCharsets.UTF_8);
            if (content.equals(poison)) {
                throw new IllegalStateException("cannot read " + content);
            }
            return content;
        }

        @Override
        public String getContentType() {
            return "string";
        }
    }

    /** A gRPC channel that a test can replace, keeping the manager and what it holds. */
    private static final class Switchable implements PublishingGhostChannel<MortonKey, LongEntityID, String> {
        private final AtomicReference<GrpcGhostChannel<MortonKey, LongEntityID, String>> to;

        private Switchable(GrpcGhostChannel<MortonKey, LongEntityID, String> channel) {
            this.to = new AtomicReference<>(channel);
        }

        @Override
        public void publish(List<GhostElement<MortonKey, LongEntityID, String>> boundary) {
            to.get().publish(boundary);
        }

        @Override
        public CompletableFuture<Publication<MortonKey, LongEntityID, String>> fetch(int targetRank) {
            return to.get().fetch(targetRank);
        }

        @Override
        public void withdraw() {
            to.get().withdraw();
        }

        @Override
        public void forget(int rank) {
            to.get().forget(rank);
        }

        @Override
        public void queueGhost(int targetRank, GhostElement<MortonKey, LongEntityID, String> ghostElement) {
            to.get().queueGhost(targetRank, ghostElement);
        }

        @Override
        public CompletableFuture<Void> flushToTarget(int targetRank) {
            return to.get().flushToTarget(targetRank);
        }

        @Override
        public int getTotalPendingCount() {
            return to.get().getTotalPendingCount();
        }

        @Override
        public void clear() {
            to.get().clear();
        }

        @Override
        public int getCurrentRank() {
            return to.get().getCurrentRank();
        }

        @Override
        public long getTreeId() {
            return to.get().getTreeId();
        }

        @Override
        public GhostType getGhostType() {
            return to.get().getGhostType();
        }
    }

    /** The exchange without a network: what a rank flushes is put into the other rank's ghost layer. */
    private static final class InProcessChannel implements GhostChannel<MortonKey, LongEntityID, String> {
        private final int                                     rank;
        private final Map<Integer, Node>                      nodes;
        private final Map<Integer, List<GhostElement<MortonKey, LongEntityID, String>>> queued =
        new ConcurrentHashMap<>();

        private InProcessChannel(int rank, Map<Integer, Node> nodes) {
            this.rank = rank;
            this.nodes = nodes;
        }

        @Override
        public void queueGhost(int targetRank, GhostElement<MortonKey, LongEntityID, String> ghostElement) {
            queued.computeIfAbsent(targetRank, r -> new ArrayList<>()).add(ghostElement);
        }

        @Override
        public CompletableFuture<Void> flushToTarget(int targetRank) {
            var batch = queued.remove(targetRank);
            if (batch != null) {
                var layer = nodes.get(targetRank).manager.getGhostLayer();
                batch.forEach(layer::addGhostElement);
            }
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public int getTotalPendingCount() {
            return queued.values().stream().mapToInt(List::size).sum();
        }

        @Override
        public void clear() {
            queued.clear();
        }

        @Override
        public int getCurrentRank() {
            return rank;
        }

        @Override
        public long getTreeId() {
            return TREE;
        }

        @Override
        public GhostType getGhostType() {
            return GhostType.FACES;
        }
    }
}
