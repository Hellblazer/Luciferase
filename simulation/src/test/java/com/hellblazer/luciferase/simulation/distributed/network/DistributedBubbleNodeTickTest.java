/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 * Part of Luciferase Simulation Framework. Licensed under AGPL v3.0.
 */

package com.hellblazer.luciferase.simulation.distributed.network;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubbleMigrationIntegration;
import com.hellblazer.luciferase.simulation.bubble.RealTimeController;
import com.hellblazer.luciferase.simulation.causality.EntityMigrationState;
import com.hellblazer.luciferase.simulation.causality.EntityMigrationStateMachine;
import com.hellblazer.luciferase.simulation.causality.FirefliesViewMonitor;
import com.hellblazer.luciferase.simulation.delos.MembershipView;
import com.hellblazer.luciferase.simulation.distributed.migration.MigrationOracleImpl;
import com.hellblazer.luciferase.simulation.distributed.migration.OptimisticMigratorImpl;
import com.hellblazer.luciferase.simulation.events.EntityDepartureEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * The node's tick: migration timeouts on the state machine's clock (Luciferase-8znoq.72) and delivery of the
 * channel's queued messages through {@link BubbleNetworkChannel#deliverPending()} (Luciferase-8znoq.75).
 */
@Timeout(60)
@DisplayName("DistributedBubbleNode tick")
class DistributedBubbleNodeTickTest {

    private final TestClock clock = new TestClock(5_000_000L);
    private final UUID nodeId = UUID.randomUUID();
    private final UUID otherNodeId = UUID.randomUUID();

    private RealTimeController controller;
    private EnhancedBubble bubble;
    private EntityMigrationStateMachine fsm;
    private OptimisticMigratorImpl migrator;
    private EnhancedBubbleMigrationIntegration integration;
    private FakeNetworkChannel channel;
    private DistributedBubbleNode node;

    @BeforeEach
    void setUp() {
        FakeNetworkChannel.clearNetwork();
        controller = new RealTimeController(nodeId, "tick-test", 100);
        bubble = new EnhancedBubble(nodeId, (byte) 10, 100L, controller);

        var viewMonitor = new FirefliesViewMonitor(mock(MembershipView.class), 3);
        fsm = new EntityMigrationStateMachine(viewMonitor, EntityMigrationStateMachine.Configuration.defaultConfig(),
                                              clock);
        migrator = new OptimisticMigratorImpl();
        integration = new EnhancedBubbleMigrationIntegration(bubble, fsm, new MigrationOracleImpl(2, 2, 2),
                                                             migrator, viewMonitor, 3);
        channel = new FakeNetworkChannel(nodeId);
        channel.setClock(clock);
        channel.initialize(nodeId, "localhost:1");
        node = new DistributedBubbleNode(nodeId, bubble, channel, integration, fsm);
    }

    @AfterEach
    void tearDown() {
        node.stopTicking();
        controller.stop();
        bubble.close();
        FakeNetworkChannel.clearNetwork();
    }

    private UUID stallMigration() {
        var entityId = UUID.randomUUID();
        fsm.initializeOwned(entityId);
        assertTrue(fsm.transition(entityId, EntityMigrationState.MIGRATING_OUT).success);
        migrator.initiateOptimisticMigration(entityId, otherNodeId);
        return entityId;
    }

    private long migrationTimeoutMs(UUID entityId) {
        var context = fsm.getMigrationContext(entityId);
        return context.timeoutMs - context.startTimeMs;
    }

    @Test
    @DisplayName("processTick times out a stalled migration once the state machine's clock passes its deadline")
    void processTickTimesOutStalledMigration() {
        var entityId = stallMigration();
        var timeoutMs = migrationTimeoutMs(entityId);

        clock.advance(timeoutMs - 1);
        node.processTick();
        assertEquals(EntityMigrationState.MIGRATING_OUT, fsm.getState(entityId),
                     "One millisecond inside the deadline the migration must stand");

        clock.advance(1);
        node.processTick();
        assertEquals(EntityMigrationState.OWNED, fsm.getState(entityId),
                     "A migration that stalled past its deadline must be rolled back by the tick");
        assertEquals(1, fsm.getTotalTimeoutRollbacks(), "The tick's timeouts are counted by the state machine");
        assertTrue(fsm.transition(entityId, EntityMigrationState.MIGRATING_OUT).success,
                   "A rolled-back entity must be able to migrate again");
    }

    @Test
    @DisplayName("processTick times out a stalled inbound migration to GHOST, once")
    void processTickTimesOutStalledInboundMigrationToGhost() {
        var entityId = UUID.randomUUID();
        fsm.initializeOwned(entityId);
        assertTrue(fsm.transition(entityId, EntityMigrationState.MIGRATING_OUT).success);
        assertTrue(fsm.transition(entityId, EntityMigrationState.DEPARTED).success);
        assertTrue(fsm.transition(entityId, EntityMigrationState.GHOST).success);
        assertTrue(fsm.transition(entityId, EntityMigrationState.MIGRATING_IN).success);
        var timeoutMs = migrationTimeoutMs(entityId);

        // The view needs 3 stable ticks to commit, so the deadline passes with the migration still inbound
        clock.advance(timeoutMs - 1);
        node.processTick();
        assertEquals(EntityMigrationState.MIGRATING_IN, fsm.getState(entityId),
                     "One millisecond inside the deadline the migration must stand");

        clock.advance(1);
        node.processTick();
        assertEquals(EntityMigrationState.GHOST, fsm.getState(entityId),
                     "A stalled inbound migration must be abandoned: the source still owns the entity");

        node.processTick();
        assertTrue(integration.getMetrics().contains("timeouts=1,"),
                   "One stalled migration is one timeout, not one per tick: " + integration.getMetrics());
        assertEquals(0, fsm.getTotalFailedTransitions(), "The timeout must ask only for a transition the FSM allows");
        assertEquals(1, fsm.getTotalTimeoutRollbacks());
    }

    @Test
    @DisplayName("startTicking drives processTick from the bubble's controller, so a stalled migration times out unattended")
    void startTickingTimesOutStalledMigrationFromControllerTicks() {
        var entityId = stallMigration();
        clock.advance(migrationTimeoutMs(entityId));

        node.startTicking();
        controller.start();

        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(10))
               .untilAsserted(() -> assertEquals(EntityMigrationState.OWNED, fsm.getState(entityId),
                                                 "The controller's ticks must reach the node and roll the migration back"));
    }

    @Test
    @DisplayName("startTicking is idempotent and stopTicking removes the listener")
    void startAndStopTickingRegisterAndRemoveOneListener() {
        var baseline = controller.getTickListenerCount();

        node.startTicking();
        node.startTicking();
        assertEquals(baseline + 1, controller.getTickListenerCount(), "Two starts must register one listener");

        node.stopTicking();
        node.stopTicking();
        assertEquals(baseline, controller.getTickListenerCount(), "Stopping must remove the listener, twice is safe");
    }

    @Test
    @DisplayName("processTick delivers a queued message once the clock reaches its delivery time")
    void processTickDeliversPendingMessagesThroughTheChannel() {
        var receiverId = UUID.randomUUID();
        var receiver = new FakeNetworkChannel(receiverId);
        receiver.setClock(clock);
        receiver.initialize(receiverId, "localhost:2");
        channel.registerNode(receiverId, "localhost:2");
        var delivered = new CopyOnWriteArrayList<UUID>();
        receiver.setEntityDepartureListener((source, event) -> delivered.add(event.getEntityId()));

        var latencyMs = 60_000L; // far past the test's run time, so only the clock moves delivery
        node.setNetworkLatency(latencyMs);
        var entityId = UUID.randomUUID();
        assertTrue(node.sendEntityDeparture(receiverId, new EntityDepartureEvent(
            entityId, nodeId, receiverId, EntityMigrationState.MIGRATING_OUT, 0L)));
        assertEquals(1, node.getPendingMessageCount());

        clock.advance(latencyMs - 1);
        node.processTick();
        assertTrue(delivered.isEmpty(), "The message must wait for its delivery time");
        assertEquals(1, node.getPendingMessageCount());

        clock.advance(1);
        node.processTick();
        assertEquals(List.of(entityId), delivered, "The tick must deliver the message that came due");
        assertEquals(0, node.getPendingMessageCount());
    }

    @Test
    @DisplayName("processTick calls deliverPending on the channel once per tick, whatever the channel is")
    void processTickCallsDeliverPendingOnTheInterface() {
        var mockChannel = mock(BubbleNetworkChannel.class);
        var viewMonitor = new FirefliesViewMonitor(mock(MembershipView.class), 3);
        var localFsm = new EntityMigrationStateMachine(viewMonitor);
        var integration = new EnhancedBubbleMigrationIntegration(bubble, localFsm, new MigrationOracleImpl(2, 2, 2),
                                                                 new OptimisticMigratorImpl(), viewMonitor, 3);
        var localNode = new DistributedBubbleNode(UUID.randomUUID(), bubble, mockChannel, integration, localFsm);

        localNode.processTick();
        localNode.processTick();

        verify(mockChannel, times(2)).deliverPending();
    }
}
