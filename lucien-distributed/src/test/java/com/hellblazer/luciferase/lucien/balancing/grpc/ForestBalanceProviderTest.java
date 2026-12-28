/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing.grpc;

import com.hellblazer.luciferase.common.grpc.GrpcCredentialFactory;
import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.balancing.BalanceConfiguration;
import com.hellblazer.luciferase.lucien.balancing.CrossPartitionBalancePhase;
import com.hellblazer.luciferase.lucien.balancing.DistributedForestImpl;
import com.hellblazer.luciferase.lucien.balancing.ParallelBalancer;
import com.hellblazer.luciferase.lucien.balancing.RefinementExchange;
import com.hellblazer.luciferase.lucien.balancing.proto.RefinementRequest;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ForestConfig;
import com.hellblazer.luciferase.lucien.forest.ghost.ContentSerializer;
import com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.forest.ghost.grpc.ProtobufConverters;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The provider that answers refinement requests from a partition's own forest, alone and behind the gRPC service a
 * requesting partition reaches it through.
 */
class ForestBalanceProviderTest {

    private static final long TREE_ID = 7L;

    private static final ContentSerializer<String> SERIALIZER = new ContentSerializer<>() {
        @Override
        public byte[] serialize(String content) {
            return content == null ? new byte[0] : content.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public String deserialize(byte[] bytes) {
            return bytes == null || bytes.length == 0 ? null : new String(bytes, StandardCharsets.UTF_8);
        }

        @Override
        public String getContentType() {
            return "string";
        }
    };

    private Server server;
    private BalanceCoordinatorClient client;

    @AfterEach
    void tearDown() throws InterruptedException {
        if (client != null) {
            client.shutdown();
        }
        if (server != null) {
            server.shutdownNow();
            server.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void answersWithEverythingHeldAtOrBelowTheAskedCells() throws Exception {
        var tree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var coarse = tree.insert(new Point3f(2100, 2060, 2060), (byte) 10, "coarse");
        var fine = tree.insert(new Point3f(4000, 2060, 2060), (byte) 12, "fine");
        tree.insert(new Point3f(8200, 2060, 2060), (byte) 10, "outside");

        var answered = provider(tree).getGhostElementsForRefinement(request(cell(2100, 10)))
                                     .stream()
                                     .map(ForestBalanceProviderTest::domain)
                                     .collect(Collectors.toSet());

        assertEquals(Set.of(new GhostElement<>(cell(2100, 10), coarse, "coarse", new Point3f(), 1, TREE_ID),
                            new GhostElement<>(cell(4000, 12), fine, "fine", new Point3f(), 1, TREE_ID)), answered);
    }

    /** Content is what an entity carries: one without it is held all the same. */
    @Test
    void answersWithAnEntityThatHasNoContent() {
        var tree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var bare = tree.insert(new Point3f(2100, 2060, 2060), (byte) 10, null);

        var answered = provider(tree).getGhostElementsForRefinement(request(cell(2100, 10)))
                                     .stream()
                                     .map(ForestBalanceProviderTest::domain)
                                     .toList();

        assertEquals(List.of(new GhostElement<>(cell(2100, 10), bare, null, new Point3f(), 1, TREE_ID)), answered);
    }

    @Test
    void stopsOnePastTheCapItIsTold() {
        var tree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        for (var i = 0; i < 6; i++) {
            tree.insert(new Point3f(2100 + i, 2060, 2060), (byte) 10, "e" + i);
        }

        assertEquals(3, provider(tree).getGhostElementsForRefinement(request(cell(2100, 10)), 2).size());
    }

    /**
     * Rank 0 holds a fine cell beside a coarse cell of rank 1, whose ghost it was pushed. Rank 1 subdivides for its own
     * ghost of the fine cell; rank 0 then asks over gRPC, and what rank 1's forest holds takes the coarse ghost's
     * place.
     */
    @Test
    void aCoarseGhostIsRefinedByAskingTheOwnersForest() throws Exception {
        askingTheOwnerRefinesItsCoarseGhost("beside", "apart", true);
    }

    @Test
    void aViolationAgainstEntitiesWithoutContentConverges() throws Exception {
        askingTheOwnerRefinesItsCoarseGhost(null, null, true);
    }

    @Test
    void aProviderThatDoesNotSayItAnswersEveryCellStillRefinesACoarseGhost() throws Exception {
        askingTheOwnerRefinesItsCoarseGhost("beside", "apart", false);
    }

    private void askingTheOwnerRefinesItsCoarseGhost(String besideContent, String apartContent,
                                                     boolean answersEveryCell) throws Exception {
        var local = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var fine = local.insert(new Point3f(4097, 2060, 2060), (byte) 13, "fine");
        var owner = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var beside = owner.insert(new Point3f(4000, 2060, 2060), (byte) 10, besideContent);
        var apart = owner.insert(new Point3f(2100, 2060, 2060), (byte) 10, apartContent);

        var localGhosts = new GhostLayer<MortonKey, LongEntityID, String>(GhostType.FACES);
        for (var id : List.of(beside, apart)) {
            localGhosts.addGhostElement(new GhostElement<>(cell(2100, 10), id, owner.getEntity(id),
                                                           owner.getEntityPosition(id), 1, TREE_ID));
        }
        var ownerGhosts = new GhostLayer<MortonKey, LongEntityID, String>(GhostType.FACES);
        var fineKey = local.getSpatialKeys().iterator().next();
        ownerGhosts.addGhostElement(new GhostElement<>(fineKey, fine, "fine", local.getEntityPosition(fine), 0,
                                                       TREE_ID));

        // Rank 1 balances first: its cell is the coarse side, so it asks nobody
        var ownerForest = forest(owner);
        var ownerPhase = phase(1, (rank, tree, round, level, keys) -> {
            throw new AssertionError("rank 1 has nothing to ask of rank 0");
        }, ownerForest, ownerGhosts);
        assertTrue(ownerPhase.execute(ownerForest, 0, 2).successful());

        var localForest = forest(local);
        var result = phase(0, exchangeWith(ownerForest, answersEveryCell), localForest,
                           localGhosts).execute(localForest, 0, 2);

        assertTrue(result.successful(), result.message());
        assertEquals(2, result.finalMetrics().roundCount(), "one round to ask, one to find it balanced");
        assertEquals(Map.of(beside, 12, apart, 11), levels(localGhosts));
    }

    @Test
    void itsAnswerSaysItIsComplete() throws Exception {
        var owner = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        owner.insert(new Point3f(4000, 2060, 2060), (byte) 12, "held");

        var answer = exchangeWith(forest(owner)).requestRefinementAsync(1, TREE_ID, 1, 10, List.of(cell(2100, 10)))
                                                .get(60, TimeUnit.SECONDS);

        assertTrue(answer.complete());
        assertEquals(1, answer.ghostElements().size());
    }

    @Test
    void aDistributedForestTakesTheOwnersAnswerIntoItsGhostLayer() throws Exception {
        var owner = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var held = owner.insert(new Point3f(4000, 2060, 2060), (byte) 12, "held");
        var layer = new GhostLayer<MortonKey, LongEntityID, String>(GhostType.FACES);
        @SuppressWarnings("unchecked")
        DistributedGhostManager<MortonKey, LongEntityID, String> manager = mock(DistributedGhostManager.class);
        when(manager.getGhostLayer()).thenReturn(layer);
        var local = forest(new Octree<>(new SequentialLongIDGenerator()));
        var distributed = new DistributedForestImpl<>(local, manager, registry(0), 0, 2, exchangeWith(forest(owner)));

        distributed.submitRefinementRequest(cell(2100, 10), 10).get(60, TimeUnit.SECONDS);

        assertEquals(Map.of(held, 12), levels(layer));
    }

    private static Map<LongEntityID, Integer> levels(GhostLayer<MortonKey, LongEntityID, String> ghosts) {
        return ghosts.getAllGhostElements()
                     .stream()
                     .collect(Collectors.toMap(GhostElement::getEntityId, g -> (int) g.getSpatialKey().getLevel()));
    }

    /** The exchange a requester uses, over gRPC to a server whose provider answers from {@code owner}. */
    private RefinementExchange<MortonKey, LongEntityID, String> exchangeWith(Forest<MortonKey, LongEntityID, String> owner)
    throws IOException {
        return exchangeWith(owner, true);
    }

    private RefinementExchange<MortonKey, LongEntityID, String> exchangeWith(Forest<MortonKey, LongEntityID, String> owner,
                                                                            boolean answersEveryCell)
    throws IOException {
        var provider = new ForestBalanceProvider<MortonKey, LongEntityID, String>(1, owner, tree -> TREE_ID,
                                                                                 SERIALIZER) {
            @Override
            public boolean answersEveryAskedCell(RefinementRequest request) {
                return answersEveryCell && super.answersEveryAskedCell(request);
            }
        };
        server = ServerBuilder.forPort(0).addService(new BalanceCoordinatorServer(provider)).build().start();
        client = new BalanceCoordinatorClient(0, discovery(server.getPort()), 1, 100L,
                                              GrpcCredentialFactory.insecureChannel());
        return new GrpcBalanceExchange<>(client, SERIALIZER, LongEntityID.class, MortonKey.class);
    }

    private static ForestBalanceProvider<MortonKey, LongEntityID, String> provider(
    Octree<LongEntityID, String> tree) {
        return new ForestBalanceProvider<>(1, forest(tree), t -> TREE_ID, SERIALIZER);
    }

    private static Forest<MortonKey, LongEntityID, String> forest(Octree<LongEntityID, String> tree) {
        var forest = new Forest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig());
        forest.addTree(tree);
        return forest;
    }

    private static CrossPartitionBalancePhase<MortonKey, LongEntityID, String> phase(
    int rank, RefinementExchange<MortonKey, LongEntityID, String> exchange,
    Forest<MortonKey, LongEntityID, String> forest, GhostLayer<MortonKey, LongEntityID, String> ghosts) {
        var phase = new CrossPartitionBalancePhase<>(exchange, registry(rank), BalanceConfiguration.defaultConfig());
        phase.setForestContext(forest, ghosts);
        return phase;
    }

    /** A partition of two whose barrier is met at once and whose own vote is the whole one. */
    private static ParallelBalancer.PartitionRegistry registry(int rank) {
        return new ParallelBalancer.PartitionRegistry() {
            @Override
            public int getCurrentPartitionId() {
                return rank;
            }

            @Override
            public int getPartitionCount() {
                return 2;
            }

            @Override
            public void barrier(int round) {
            }

            @Override
            public void requestRefinement(Object elementKey) {
            }

            @Override
            public int getPendingRefinements() {
                return 0;
            }
        };
    }

    private static MortonKey cell(int x, int level) {
        return new MortonKey(Constants.calculateMortonIndex(new Point3f(x, 2060, 2060), (byte) level), (byte) level);
    }

    private static RefinementRequest request(MortonKey cell) {
        return RefinementRequest.newBuilder()
                                .setRequesterRank(0)
                                .setRoundNumber(1)
                                .addBoundaryKeys(ProtobufConverters.spatialKeyToProtobuf(cell))
                                .build();
    }

    private static GhostElement<MortonKey, LongEntityID, String> domain(
    com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostElement proto) {
        try {
            return ProtobufConverters.ghostElementFromProtobuf(proto, SERIALIZER, LongEntityID.class);
        } catch (ContentSerializer.SerializationException e) {
            throw new AssertionError(e);
        }
    }

    private static BalanceCoordinatorClient.ServiceDiscovery discovery(int port) {
        return new BalanceCoordinatorClient.ServiceDiscovery() {
            @Override
            public String getEndpoint(int rank) {
                return "localhost:" + port;
            }

            @Override
            public void registerEndpoint(int rank, String endpoint) {
            }

            @Override
            public Map<Integer, String> getAllEndpoints() {
                return Map.of();
            }
        };
    }
}
