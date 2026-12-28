/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.balancing;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ForestConfig;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Domain tests for CrossPartitionBalancePhase.applyRefinementResponses() after the grpc
 * inversion (Inc3-C4). Deserialization of proto ghost elements has moved to GrpcBalanceExchange;
 * this test works entirely with already-deserialized domain {@link GhostElement} instances.
 *
 * <p>Test 5 "skip invalid" semantics now live in GrpcBalanceExchangeTest. This file covers
 * the domain contract: domain ghost elements in a response are added to the ghost layer;
 * null responses and empty responses are no-ops; a per-element exception does not abort
 * the rest.
 *
 * @author hal.hildebrand
 */
public class CrossPartitionBalancePhaseResponseHandlingTest {

    private static final Logger log = LoggerFactory.getLogger(CrossPartitionBalancePhaseResponseHandlingTest.class);

    private CrossPartitionBalancePhase<MortonKey, LongEntityID, String> phase;
    private GhostLayer<MortonKey, LongEntityID, String> ghostLayer;
    private Forest<MortonKey, LongEntityID, String> forest;
    private MockRefinementExchange exchange;
    private MockPartitionRegistry registry;
    private RefinementCoordinator<MortonKey, LongEntityID, String> coordinator;

    @BeforeEach
    public void setUp() {
        forest = new Forest<>(ForestConfig.defaultConfig());
        ghostLayer = new GhostLayer<>(GhostType.FACES);
        exchange = new MockRefinementExchange();
        registry = new MockPartitionRegistry(4);

        phase = new CrossPartitionBalancePhase<>(exchange, registry, BalanceConfiguration.defaultConfig());
        phase.setForestContext(forest, ghostLayer);

        // Create coordinator (passed to applyRefinementResponses)
        coordinator = new RefinementCoordinator<>(exchange, new RefinementRequestManager(), 0, 4);
    }

    // TEST 1: Null response - should handle gracefully
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testApplyRefinementResponses_Null() {
        var initialGhostCount = ghostLayer.getNumGhostElements();

        // Call with null - should not throw
        assertDoesNotThrow(() -> phase.applyRefinementResponses(null, coordinator),
                          "Should handle null response gracefully");

        // Verify ghost layer unchanged
        assertEquals(initialGhostCount, ghostLayer.getNumGhostElements(),
                    "Ghost layer should be unchanged after null response");
    }

    // TEST 2: Empty domain response - should return without adding anything
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testApplyRefinementResponses_EmptyResponse() {
        var emptyResponse = new RefinementResponse<MortonKey, LongEntityID, String>(
            0, 1, 0L, 1, List.of(), false, System.currentTimeMillis()
        );

        var initialGhostCount = ghostLayer.getNumGhostElements();

        phase.applyRefinementResponses(emptyResponse, coordinator);

        assertEquals(initialGhostCount, ghostLayer.getNumGhostElements(),
                    "Ghost layer should be unchanged after empty response");
    }

    // TEST 3: Single domain ghost element - should add correctly
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testApplyRefinementResponses_SingleGhostElement() {
        var ghostKey = new MortonKey(100L, (byte) 3);
        var entityId = new LongEntityID(1001L);
        var content = "ghost-content-1";
        var position = new Point3f(10.0f, 20.0f, 30.0f);

        var ghost = new GhostElement<>(ghostKey, entityId, content, position, 1, 0L);

        var response = new RefinementResponse<>(0, 1, 0L, 1, List.of(ghost), false, System.currentTimeMillis());

        var initialGhostCount = ghostLayer.getNumGhostElements();

        phase.applyRefinementResponses(response, coordinator);

        assertEquals(initialGhostCount + 1, ghostLayer.getNumGhostElements(),
                    "Should add exactly 1 ghost element");

        var ghostElements = ghostLayer.getAllGhostElements();
        assertNotNull(ghostElements, "Ghost elements should not be null");
        assertEquals(1, ghostElements.size(), "Should have exactly 1 ghost element");

        var addedElement = ghostElements.get(0);
        assertEquals(ghostKey, addedElement.getSpatialKey(), "Spatial key should match");
        assertEquals(entityId, addedElement.getEntityId(), "Entity ID should match");
        assertEquals(content, addedElement.getContent(), "Content should match");
        assertEquals(1, addedElement.getOwnerRank(), "Owner rank should match");
    }

    // TEST 4: Multiple domain ghost elements - should add all
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testApplyRefinementResponses_MultipleGhostElements() {
        var ghosts = new java.util.ArrayList<GhostElement<MortonKey, LongEntityID, String>>();
        for (int i = 0; i < 5; i++) {
            var ghostKey = new MortonKey(100L + i, (byte) 3);
            var entityId = new LongEntityID(1000L + i);
            var content = "ghost-content-" + i;
            var position = new Point3f(10.0f + i, 20.0f + i, 30.0f + i);
            ghosts.add(new GhostElement<>(ghostKey, entityId, content, position, 1 + (i % 3), 0L));
        }

        var response = new RefinementResponse<>(0, 1, 0L, 1, ghosts, false, System.currentTimeMillis());

        var initialGhostCount = ghostLayer.getNumGhostElements();

        phase.applyRefinementResponses(response, coordinator);

        assertEquals(initialGhostCount + 5, ghostLayer.getNumGhostElements(),
                    "Should add all 5 ghost elements");

        var ghostElements = ghostLayer.getAllGhostElements();
        assertEquals(5, ghostElements.size(), "Should have exactly 5 ghost elements");

        for (int i = 0; i < 5; i++) {
            var element = ghostElements.get(i);
            assertEquals(new MortonKey(100L + i, (byte) 3), element.getSpatialKey(),
                        "Element " + i + " should have correct spatial key");
            assertEquals(new LongEntityID(1000L + i), element.getEntityId(),
                        "Element " + i + " should have correct entity ID");
            assertEquals("ghost-content-" + i, element.getContent(),
                        "Element " + i + " should have correct content");
        }
    }

    // TEST 5: SIG-1 — empty/sentinel response does NOT flip convergence to true.
    // We test via the execute() path: configure the exchange to return RefinementResponse.empty()
    // and verify that subsequent calls still behave as not-converged.
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testSig1_EmptyResponseDoesNotFlipConvergence() {
        // Configure exchange to always return empty sentinel
        exchange.setResponseFactory((rank, treeId, round, level, keys) ->
            CompletableFuture.completedFuture(RefinementResponse.empty()));

        // Execute a single round — with all-empty responses lastRoundIndicatedConvergence
        // must remain false (its initial value), so isConverged() stays false.
        var result = phase.execute(forest, 0, 2); // 2 partitions = 1 round

        // The result should succeed (no exceptions), but convergence must NOT have been
        // prematurely flagged true. We verify by checking the round completed without
        // converged=true being asserted as the termination cause: in execute() convergence
        // triggers "break" only after the last round, so with 1 round and no real responses
        // the loop finishes normally without converged=true.
        assertTrue(result.successful(), "Should succeed even when all responses are empty");

        // Additionally verify the isEmpty() sentinel itself
        var empty = RefinementResponse.<MortonKey, LongEntityID, String>empty();
        assertTrue(empty.isEmpty(), "RefinementResponse.empty() should report isEmpty()==true");

        // A non-empty response should not report isEmpty()
        var ghost = new GhostElement<>(new MortonKey(1L, (byte) 1), new LongEntityID(1L), "x",
                                        new Point3f(0, 0, 0), 0, 0L);
        var real = new RefinementResponse<MortonKey, LongEntityID, String>(
            1, 2, 0L, 1, List.of(ghost), false, System.currentTimeMillis());
        assertFalse(real.isEmpty(), "Real response with ghost elements should not report isEmpty()");
    }

    // TEST 6: Integration with real GhostLayer — diverse elements from different ranks
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testApplyRefinementResponses_IntegrationWithGhostLayer() {
        var ghosts = List.of(
            new GhostElement<>(new MortonKey(100L, (byte) 2), new LongEntityID(1001L), "content-1",
                               new Point3f(1, 2, 3), 1, 0L),
            new GhostElement<>(new MortonKey(200L, (byte) 4), new LongEntityID(2001L), "content-2",
                               new Point3f(10, 20, 30), 2, 0L),
            new GhostElement<>(new MortonKey(300L, (byte) 3), new LongEntityID(3001L), "content-3",
                               new Point3f(100, 200, 300), 3, 0L)
        );

        var response = new RefinementResponse<>(0, 1, 0L, 1, ghosts, false, System.currentTimeMillis());

        phase.applyRefinementResponses(response, coordinator);

        assertEquals(3, ghostLayer.getNumGhostElements(), "Should have all 3 ghost elements");

        var allGhosts = ghostLayer.getAllGhostElements();
        assertEquals(3, allGhosts.size(), "getAllGhostElements should return 3 elements");

        assertTrue(allGhosts.stream().anyMatch(g -> g.getOwnerRank() == 1), "Should have element from rank 1");
        assertTrue(allGhosts.stream().anyMatch(g -> g.getOwnerRank() == 2), "Should have element from rank 2");
        assertTrue(allGhosts.stream().anyMatch(g -> g.getOwnerRank() == 3), "Should have element from rank 3");

        assertTrue(allGhosts.stream().anyMatch(g -> "content-1".equals(g.getContent())), "Should have content-1");
        assertTrue(allGhosts.stream().anyMatch(g -> "content-2".equals(g.getContent())), "Should have content-2");
        assertTrue(allGhosts.stream().anyMatch(g -> "content-3".equals(g.getContent())), "Should have content-3");
    }

    // TEST 7: Per-element guard — one element whose add() throws must not abort the rest of the batch.
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testApplyRefinementResponses_PerElementGuardSkipsThrowingElement() {
        var poisonKey = new MortonKey(999L, (byte) 3);
        // A ghost layer that throws when adding the poison element, to exercise the per-element guard.
        var throwingLayer = new GhostLayer<MortonKey, LongEntityID, String>(GhostType.FACES) {
            @Override
            public void addGhostElement(GhostElement<MortonKey, LongEntityID, String> element) {
                if (element.getSpatialKey().equals(poisonKey)) {
                    throw new RuntimeException("simulated add failure");
                }
                super.addGhostElement(element);
            }
        };
        var localPhase = new CrossPartitionBalancePhase<MortonKey, LongEntityID, String>(
            exchange, registry, BalanceConfiguration.defaultConfig());
        localPhase.setForestContext(forest, throwingLayer);

        var good1 = new GhostElement<>(new MortonKey(100L, (byte) 3), new LongEntityID(1L), "g1",
                                       new Point3f(1, 1, 1), 1, 0L);
        var poison = new GhostElement<>(poisonKey, new LongEntityID(2L), "bad",
                                        new Point3f(2, 2, 2), 1, 0L);
        var good2 = new GhostElement<>(new MortonKey(200L, (byte) 3), new LongEntityID(3L), "g2",
                                       new Point3f(3, 3, 3), 1, 0L);
        var response = new RefinementResponse<>(0, 1, 0L, 1, List.of(good1, poison, good2), false,
                                                System.currentTimeMillis());

        assertDoesNotThrow(() -> localPhase.applyRefinementResponses(response, coordinator),
            "Per-element guard must not let one throwing element abort the batch");
        assertEquals(2, throwingLayer.getNumGhostElements(),
            "The two good elements must be added; the throwing one skipped (per-element guard)");
    }

    // TEST 8: push mode converges. Nothing fetches the owner's ghosts again, so a response has to retire the ghost of a
    // cell it reports finer cells of, or the violation against that ghost stands until the rounds run out.
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testPushModeRetiresTheGhostsARefinedResponseSupersedes() {
        var local = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var fineKey = new MortonKey(Constants.calculateMortonIndex(new Point3f(4097, 2060, 2060), (byte) 13), (byte) 13);
        local.insert(new Point3f(4097, 2060, 2060), (byte) 13, "fine");
        forest.addTree(local);

        // Rank 1's tree: two entities in one level-10 cell, [2048, 4096) on each axis, one of them beside the fine cell
        var owner = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var beside = owner.insert(new Point3f(4000, 2060, 2060), (byte) 10, "beside");
        var apart = owner.insert(new Point3f(2100, 2060, 2060), (byte) 10, "apart");
        ghostsOf(owner, owner.getSpatialKeys(), 1).forEach(ghostLayer::addGhostElement);
        var coarseKey = owner.getSpatialKeys().iterator().next();

        var requests = new AtomicInteger();
        exchange.setResponseFactory((rank, treeId, round, level, keys) -> {
            requests.incrementAndGet();
            var asked = keys.stream().filter(owner::containsSpatialKey).toList();
            asked.stream().filter(key -> !owner.hasChildren(key)).forEach(owner::subdivide);
            var held = owner.nodes()
                            .map(node -> node.sfcIndex())
                            .filter(key -> asked.stream().anyMatch(cell -> within(key, cell)))
                            .toList();
            return CompletableFuture.completedFuture(
            new RefinementResponse<>(0, rank, treeId, round, ghostsOf(owner, held, 1), false, 1L));
        });

        var result = phase.execute(forest, 0, 2);

        assertTrue(result.successful(), result.message());
        assertEquals(3, result.finalMetrics().roundCount(), "two splits of the owner's cell, then a balanced round");
        assertEquals(2, requests.get());
        assertEquals(0, result.refinementsApplied(), "the local cell is the fine one");
        assertFalse(ghostLayer.getAllGhostElements().stream().anyMatch(g -> within(fineKey, g.getSpatialKey())));
        var held = ghostLayer.getAllGhostElements()
                             .stream()
                             .collect(Collectors.toMap(GhostElement::getEntityId, g -> (int) g.getSpatialKey().getLevel()));
        assertEquals(Map.of(beside, 12, apart, 11), held, "one ghost an entity, at the level the owner holds it");
        assertFalse(ghostLayer.getAllGhostElements().stream().anyMatch(g -> g.getSpatialKey().equals(coarseKey)));
    }

    // The owner no longer holds the entity whose coarse ghost makes the violation. Its answer for the cell carries
    // nothing, and the ghost has to go, or the violation stands until the rounds run out.
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testPushModeRetiresTheGhostOfAnEntityTheOwnerNoLongerHolds() {
        var local = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        local.insert(new Point3f(4097, 2060, 2060), (byte) 13, "fine");
        forest.addTree(local);
        var coarseKey = new MortonKey(Constants.calculateMortonIndex(new Point3f(4000, 2060, 2060), (byte) 10),
                                      (byte) 10);
        ghostLayer.addGhostElement(ghost(coarseKey, 7L, 1));
        exchange.setResponseFactory((rank, treeId, round, level, keys) -> CompletableFuture.completedFuture(
        RefinementResponse.ofAllHeld(0, rank, treeId, round, List.of(), false, 1L)));

        var result = phase.execute(forest, 0, 2);

        assertTrue(result.successful(), result.message());
        assertEquals(2, result.finalMetrics().roundCount(), "one round to ask, one to find it balanced");
        assertEquals(List.of(), ghostLayer.getAllGhostElements());
    }

    // A responder that does not say it answers every cell never has the ghost of a departed entity retired here. The
    // ghost stays, and the balance names it.
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testAPushedGhostNoAnswerListsIsReportedAsUnconfirmedAndKept() {
        var coarseKey = aViolatingPushedGhost().getSpatialKey();
        exchange.setResponseFactory((rank, treeId, round, level, keys) -> CompletableFuture.completedFuture(
        new RefinementResponse<>(0, rank, treeId, round, List.of(), false, 1L)));

        var result = phase.execute(forest, 0, 2);

        assertFalse(result.successful(), "the violation against the ghost stands");
        assertEquals(List.of(new BalanceResult.UnconfirmedGhost(1, 0L, new LongEntityID(7L), coarseKey,
                                                                BalanceConfiguration.DEFAULT_MAX_ROUNDS)),
                     result.unconfirmedGhosts());
        assertTrue(result.message().contains("1 pushed ghost(s) not confirmed"), result.message());
        assertEquals(List.of(ghost(coarseKey, 7L, 1)), ghostLayer.getAllGhostElements(), "it is not removed");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testAPushedGhostTheAnswersListIsNotReportedAsUnconfirmed() {
        // An exchange in one process can answer with the very element held, so nothing takes its place
        var held = aViolatingPushedGhost();
        exchange.setResponseFactory((rank, treeId, round, level, keys) -> CompletableFuture.completedFuture(
        new RefinementResponse<>(0, rank, treeId, round, List.of(held), false, 1L)));

        var result = phase.execute(forest, 0, 2);

        assertFalse(result.successful(), "the violation stands");
        assertEquals(List.of(), result.unconfirmedGhosts());
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testAGhostIsUnconfirmedOnlyAfterTheConfiguredRounds() {
        aViolatingPushedGhost();
        var patient = new CrossPartitionBalancePhase<MortonKey, LongEntityID, String>(
        exchange, registry, BalanceConfiguration.defaultConfig().withMaxRounds(4).withUnconfirmedGhostRounds(5));
        patient.setForestContext(forest, ghostLayer);

        assertEquals(List.of(), patient.execute(forest, 0, 2).unconfirmedGhosts());
    }

    // A round in which the request never reached its rank has asked nothing
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testARequestThatCouldNotBeSentIsNotARoundThatAsked() {
        aViolatingPushedGhost();
        exchange.setResponseFactory((rank, treeId, round, level, keys) -> {
            throw new IllegalStateException("cannot send");
        });

        assertEquals(List.of(), phase.execute(forest, 0, 2).unconfirmedGhosts());
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testAFailedRequestIsNotARoundThatAsked() {
        aViolatingPushedGhost();
        exchange.setResponseFactory((rank, treeId, round, level, keys) -> CompletableFuture.failedFuture(
        new IllegalStateException("rank unreachable")));

        assertEquals(List.of(), phase.execute(forest, 0, 2).unconfirmedGhosts());
    }

    // The empty response stands for a rank that was not reached
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testARankAnsweringWithTheEmptyResponseIsNotARoundThatAsked() {
        var pushed = aViolatingPushedGhost();
        var requests = new AtomicInteger();
        exchange.setResponseFactory((rank, treeId, round, level, keys) -> {
            requests.incrementAndGet();
            return CompletableFuture.completedFuture(RefinementResponse.empty());
        });

        assertEquals(List.of(), phase.execute(forest, 0, 2).unconfirmedGhosts());
        assertTrue(requests.get() >= BalanceConfiguration.defaultConfig().unconfirmedGhostRounds(),
                   () -> "asked often enough to be named, had the rounds counted: " + requests.get());
        assertEquals(List.of(pushed), ghostLayer.getAllGhostElements());
    }

    /** A pushed ghost of rank 1, coarser than a local element beside it, so that every round asks rank 1 of it. */
    private GhostElement<MortonKey, LongEntityID, String> aViolatingPushedGhost() {
        var local = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        local.insert(new Point3f(4097, 2060, 2060), (byte) 13, "fine");
        forest.addTree(local);
        var coarseKey = new MortonKey(Constants.calculateMortonIndex(new Point3f(4000, 2060, 2060), (byte) 10),
                                      (byte) 10);
        var pushed = ghost(coarseKey, 7L, 1);
        ghostLayer.addGhostElement(pushed);
        return pushed;
    }

    // A response retires only of what was held when its request was sent: a ghost that arrives while the request is
    // out was not part of what was asked about, and stays.
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testExecuteKeepsAGhostThatArrivesWhileTheRequestIsOut() {
        var local = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        local.insert(new Point3f(4097, 2060, 2060), (byte) 13, "fine");
        forest.addTree(local);
        var coarseKey = new MortonKey(Constants.calculateMortonIndex(new Point3f(4000, 2060, 2060), (byte) 10),
                                      (byte) 10);
        var lateKey = new MortonKey(Constants.calculateMortonIndex(new Point3f(4000, 2060, 2060), (byte) 12),
                                    (byte) 12); // in the asked cell, and in balance with the local one
        ghostLayer.addGhostElement(ghost(coarseKey, 7L, 1));
        var requests = new AtomicInteger();
        exchange.setResponseFactory((rank, treeId, round, level, keys) -> {
            if (requests.incrementAndGet() == 1) {
                ghostLayer.addGhostElement(ghost(lateKey, 8L, 1));
            }
            return CompletableFuture.completedFuture(
            RefinementResponse.ofAllHeld(0, rank, treeId, round, List.of(), false, 1L));
        });

        var result = phase.execute(forest, 0, 2);

        assertTrue(result.successful(), result.message());
        assertEquals(List.of(ghost(lateKey, 8L, 1)), ghostLayer.getAllGhostElements());
    }

    // TEST 9: what a response retires. Only the responder's ghosts, and not those of a cell the response names too:
    // the owner still holds something in it.
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testAResponseRetiresOnlyTheRespondersSupersededCells() {
        var cell = new MortonKey(0L, (byte) 3);
        var finer = new MortonKey(0L, (byte) 4);
        var other = new MortonKey(Constants.calculateMortonIndex(new Point3f(1 << 20, 0, 0), (byte) 3), (byte) 3);
        ghostLayer.addGhostElement(ghost(cell, 1L, 1));
        ghostLayer.addGhostElement(ghost(cell, 2L, 2));
        ghostLayer.addGhostElement(ghost(other, 3L, 1));

        phase.applyRefinementResponses(
        RefinementResponse.ofAllHeld(0, 1, 0L, 1, List.of(ghost(finer, 1L, 1)), false, 1L), List.of(cell), coordinator);
        assertEquals(Set.of(ghost(finer, 1L, 1), ghost(cell, 2L, 2), ghost(other, 3L, 1)),
                     Set.copyOf(ghostLayer.getAllGhostElements()));

        phase.applyRefinementResponses(
        new RefinementResponse<>(0, 1, 0L, 2, List.of(ghost(other, 3L, 1), ghost(
        new MortonKey(other.getMortonCode(), (byte) 4), 4L, 1)), false, 1L), List.of(other), coordinator);
        assertTrue(ghostLayer.getAllGhostElements().contains(ghost(other, 3L, 1)),
                   "a cell the response names is one the owner still holds");
    }

    // TEST 10: where ghosts are pushed, a ghost of an entity its rank already has one of in that cell replaces it
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testAPushedGhostReplacesTheOneHeldOfTheSameEntity() {
        var cell = new MortonKey(0L, (byte) 3);
        ghostLayer.addGhostElement(ghost(cell, 1L, 1));
        ghostLayer.addGhostElement(ghost(cell, 2L, 1));
        ghostLayer.addGhostElement(ghost(cell, 1L, 2));
        var newer = new GhostElement<MortonKey, LongEntityID, String>(cell, new LongEntityID(1L), "newer",
                                                                      new Point3f(1, 1, 1), 1, 0L);

        for (var round = 1; round <= 3; round++) {
            phase.applyRefinementResponses(
            new RefinementResponse<>(0, 1, 0L, round, List.of(newer), false, 1L), coordinator);
        }

        var held = ghostLayer.getGhostElements(cell);
        assertEquals(3, held.size(), () -> "one a rank and entity: " + held);
        assertEquals(List.of("newer"), held.stream()
                                           .filter(g -> g.getOwnerRank() == 1
                                                        && g.getEntityId().equals(new LongEntityID(1L)))
                                           .map(GhostElement::getContent)
                                           .toList());
        assertEquals(3, ghostLayer.getNumGhostElements());
    }

    // TEST 11: a ghost is retired only for an entity the response places in a finer cell. A response answers for the
    // cells asked and no cell above them, and a tree holds entities at more than one level of one branch.
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testAResponseKeepsACoarserGhostOfAnEntityItDoesNotPlaceBelowIt() {
        var coarse = new MortonKey(0L, (byte) 3);
        var asked = new MortonKey(0L, (byte) 4);
        ghostLayer.addGhostElement(ghost(coarse, 9L, 1)); // held above the asked cell, and unchanged
        ghostLayer.addGhostElement(ghost(asked, 1L, 1));

        phase.applyRefinementResponses(
        new RefinementResponse<>(0, 1, 0L, 1, List.of(ghost(asked, 1L, 1)), false, 1L), List.of(asked), coordinator);

        assertEquals(Set.of(ghost(coarse, 9L, 1), ghost(asked, 1L, 1)),
                     Set.copyOf(ghostLayer.getAllGhostElements()),
                     "an answer for the cell below says nothing about the entity held above it");
    }

    // TEST 12: a response that gives only part of what was split, as one whose unreadable elements were skipped does,
    // retires the coarse ghosts it has finer cells for and no other
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testAnIncompleteResponseRetiresOnlyWhatItSupersedes() {
        var coarse = new MortonKey(0L, (byte) 3);
        var child = new MortonKey(0L, (byte) 4);
        var grandchild = new MortonKey(0L, (byte) 5);
        ghostLayer.addGhostElement(ghost(coarse, 1L, 1));
        ghostLayer.addGhostElement(ghost(coarse, 2L, 1));
        ghostLayer.addGhostElement(ghost(coarse, 3L, 1));

        phase.applyRefinementResponses(
        new RefinementResponse<>(0, 1, 0L, 1, List.of(ghost(child, 1L, 1), ghost(grandchild, 3L, 1)), false, 1L, false),
        List.of(coarse), coordinator);

        assertEquals(Set.of(ghost(child, 1L, 1), ghost(coarse, 2L, 1), ghost(grandchild, 3L, 1)),
                     Set.copyOf(ghostLayer.getAllGhostElements()));
    }

    // An answer that does not claim to carry all its responder holds says nothing of a ghost it leaves out, and one
    // built without saying which claims nothing.
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testOnlyAResponseOfAllHeldRetiresAGhostItLeavesOut() {
        var cell = new MortonKey(0L, (byte) 3);
        ghostLayer.addGhostElement(ghost(cell, 1L, 1));
        var unsaid = new RefinementResponse<MortonKey, LongEntityID, String>(0, 1, 0L, 1, List.of(), false, 1L);

        phase.applyRefinementResponses(unsaid, List.of(cell), coordinator);

        assertFalse(unsaid.complete());
        assertEquals(List.of(ghost(cell, 1L, 1)), ghostLayer.getAllGhostElements());

        phase.applyRefinementResponses(
        RefinementResponse.ofAllHeld(0, 1, 0L, 2, List.of(), false, 1L), List.of(cell), coordinator);

        assertEquals(List.of(), ghostLayer.getAllGhostElements());
    }

    // TEST 13: two trees of one rank can each hold an entity of one ID in one cell. They are two ghosts.
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testGhostsOfDifferentTreesAreDistinct() {
        var cell = new MortonKey(0L, (byte) 3);
        var finer = new MortonKey(0L, (byte) 4);
        ghostLayer.addGhostElement(treeGhost(cell, 7L));

        phase.applyRefinementResponses(
        new RefinementResponse<>(0, 1, 0L, 1, List.of(treeGhost(cell, 7L), treeGhost(cell, 8L)), false, 1L),
        List.of(cell), coordinator);
        assertEquals(Set.of(treeGhost(cell, 7L), treeGhost(cell, 8L)), Set.copyOf(ghostLayer.getAllGhostElements()));

        // Tree 8 split its cell; tree 7 still holds its entity where it was
        phase.applyRefinementResponses(
        new RefinementResponse<>(0, 1, 0L, 2, List.of(treeGhost(cell, 7L), treeGhost(finer, 8L)), false, 1L),
        List.of(cell), coordinator);
        assertEquals(Set.of(treeGhost(cell, 7L), treeGhost(finer, 8L)),
                     Set.copyOf(ghostLayer.getAllGhostElements()));
    }

    private static GhostElement<MortonKey, LongEntityID, String> treeGhost(MortonKey key, long tree) {
        return new GhostElement<>(key, new LongEntityID(1L), "ghost", new Point3f(0, 0, 0), 1, tree);
    }

    private static GhostElement<MortonKey, LongEntityID, String> ghost(MortonKey key, long entity, int rank) {
        return new GhostElement<>(key, new LongEntityID(entity), "ghost", new Point3f(0, 0, 0), rank, 0L);
    }

    /** A ghost of {@code rank} for each entity {@code tree} holds in one of {@code cells}. */
    private static List<GhostElement<MortonKey, LongEntityID, String>> ghostsOf(Octree<LongEntityID, String> tree,
                                                                               Collection<MortonKey> cells, int rank) {
        return cells.stream()
                    .flatMap(key -> tree.getEntityIdsAt(key)
                                        .stream()
                                        .map(id -> new GhostElement<>(key, id, tree.getEntity(id),
                                                                      tree.getEntityPosition(id), rank, 0L)))
                    .toList();
    }

    private static boolean within(MortonKey key, MortonKey cell) {
        for (var k = key; k != null; k = k.parent()) {
            if (k.equals(cell)) {
                return true;
            }
        }
        return false;
    }

    // Mock implementations

    @FunctionalInterface
    interface ResponseFactory {
        CompletableFuture<RefinementResponse<MortonKey, LongEntityID, String>> create(
            int targetRank, long treeId, int roundNumber, int treeLevel, List<MortonKey> boundaryKeys);
    }

    private static class MockRefinementExchange
            implements RefinementExchange<MortonKey, LongEntityID, String> {

        private volatile ResponseFactory factory = (rank, treeId, round, level, keys) ->
            CompletableFuture.completedFuture(new RefinementResponse<>(0, rank, 0L, round, List.of(), false,
                                                                        System.currentTimeMillis()));

        public void setResponseFactory(ResponseFactory factory) {
            this.factory = factory;
        }

        @Override
        public CompletableFuture<RefinementResponse<MortonKey, LongEntityID, String>> requestRefinementAsync(
                int targetRank, long treeId, int roundNumber, int treeLevel, List<MortonKey> boundaryKeys) {
            return factory.create(targetRank, treeId, roundNumber, treeLevel, boundaryKeys);
        }
    }

    private static class MockPartitionRegistry implements ParallelBalancer.PartitionRegistry {
        private final int partitionCount;

        public MockPartitionRegistry(int partitionCount) {
            this.partitionCount = partitionCount;
        }

        @Override
        public int getCurrentPartitionId() { return 0; }

        @Override
        public int getPartitionCount() { return partitionCount; }

        @Override
        public void barrier(int round) {}

        @Override
        public void requestRefinement(Object elementKey) {}

        @Override
        public int getPendingRefinements() { return 0; }
    }
}
