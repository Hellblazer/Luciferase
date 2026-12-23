// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.causality.EntityMigrationState;
import com.hellblazer.luciferase.simulation.causality.EntityMigrationStateMachine;
import com.hellblazer.luciferase.simulation.causality.FirefliesViewMonitor;
import com.hellblazer.luciferase.simulation.causality.MigrationStateListener;
import com.hellblazer.luciferase.simulation.distributed.migration.MigrationOracleImpl;
import com.hellblazer.luciferase.simulation.distributed.migration.OptimisticMigratorImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What the integration does when the state machine refuses what it asks: a commit that is blocked stays pending, and a
 * migration that moved on is not timed out (Luciferase-8znoq.72).
 */
@Timeout(60)
class MigrationCommitAndTimeoutTest {

    private static final FirefliesViewMonitor.ViewStabilityCheck STABLE =
        new FirefliesViewMonitor.ViewStabilityCheck(true, null);

    private final TestClock clock = new TestClock(1_000_000L);
    private final FirefliesViewMonitor fsmView = mock(FirefliesViewMonitor.class);
    private final FirefliesViewMonitor integrationView = mock(FirefliesViewMonitor.class);
    private final OptimisticMigratorImpl migrator = new OptimisticMigratorImpl();
    private EnhancedBubble bubble;
    private EntityMigrationStateMachine fsm;
    private EnhancedBubbleMigrationIntegration integration;

    @BeforeEach
    void setUp() {
        when(fsmView.checkStability()).thenReturn(STABLE);
        when(integrationView.checkStability()).thenReturn(STABLE);
        bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 100L);
        fsm = new EntityMigrationStateMachine(fsmView, EntityMigrationStateMachine.Configuration.defaultConfig(), clock);
        integration = new EnhancedBubbleMigrationIntegration(bubble, fsm, new MigrationOracleImpl(2, 2, 2), migrator,
                                                             integrationView, 1);
    }

    @AfterEach
    void tearDown() {
        bubble.close();
    }

    @Test
    void aBlockedCommitIsNotCountedAndStaysPending() {
        var id = inbound();
        // The view moves between the integration's check and the state machine's
        when(fsmView.checkStability()).thenReturn(new FirefliesViewMonitor.ViewStabilityCheck(false, null));

        integration.processMigrations();

        assertEquals(EntityMigrationState.MIGRATING_IN, fsm.getState(id));
        assertMetrics("completed=0,", "pending=1}");
        assertEquals(1, migrator.getDeferredQueueSize(id), "Updates stay queued until the commit");

        when(fsmView.checkStability()).thenReturn(STABLE);
        integration.processMigrations();

        assertEquals(EntityMigrationState.OWNED, fsm.getState(id));
        assertMetrics("completed=1,", "pending=0}");
        assertEquals(0, migrator.getDeferredQueueSize(id));
    }

    @Test
    void aViewChangeBetweenCheckAndCommitKeepsTheEntityPending() {
        var id = inbound();
        var before = DigestAlgorithm.DEFAULT.digest("before");
        when(integrationView.checkStability()).thenReturn(new FirefliesViewMonitor.ViewStabilityCheck(true, before));
        when(integrationView.getCurrentViewId()).thenReturn(DigestAlgorithm.DEFAULT.digest("after"));

        integration.processMigrations();

        assertEquals(EntityMigrationState.MIGRATING_IN, fsm.getState(id));
        assertMetrics("completed=0,", "pending=1}");

        when(integrationView.getCurrentViewId()).thenReturn(before);
        integration.processMigrations();

        assertEquals(EntityMigrationState.OWNED, fsm.getState(id), "The commit is retried in the settled view");
        assertMetrics("completed=1,", "pending=0}");
    }

    @Test
    void anEntityCommittedByAnotherCallerIsDroppedAndNotCounted() {
        var id = inbound();
        assertTrue(fsm.transition(id, EntityMigrationState.OWNED).success);

        integration.processMigrations();

        assertMetrics("completed=0,", "pending=0}");
        assertEquals(0, migrator.getDeferredQueueSize(id), "Its queued updates are still flushed");
    }

    @Test
    void theTimeoutPathLeavesAMigrationThatDepartedMeanwhile() {
        var first = outbound();
        var second = outbound();
        // Rolling either one back coincides with the other's acknowledgement arriving
        fsm.addListener(new MigrationStateListener() {
            @Override
            public void onEntityStateTransition(Object entityId, EntityMigrationState from, EntityMigrationState to,
                                                EntityMigrationStateMachine.TransitionResult result) {
                if (result.success && to == EntityMigrationState.ROLLBACK_OWNED) {
                    var other = entityId.equals(first) ? second : first;
                    if (fsm.getState(other) == EntityMigrationState.MIGRATING_OUT) {
                        fsm.transition(other, EntityMigrationState.DEPARTED);
                    }
                }
            }

            @Override
            public void onViewChangeRollback(int rolledBackCount, int ghostCount) {
            }
        });
        clock.advance(EntityMigrationStateMachine.Configuration.defaultConfig().migrationTimeoutMs);

        integration.processMigrations();

        var departed = fsm.getState(first) == EntityMigrationState.DEPARTED ? first : second;
        var rolledBack = departed.equals(first) ? second : first;
        assertEquals(EntityMigrationState.DEPARTED, fsm.getState(departed),
                     "A migration that succeeded must not be taken back: the target owns the entity");
        assertEquals(EntityMigrationState.OWNED, fsm.getState(rolledBack));
        assertEquals(1, migrator.getDeferredQueueSize(departed), "Only the rolled-back migration is discarded");
        assertEquals(1, fsm.getTotalTimeoutRollbacks());
        assertMetrics("timeouts=1,");
    }

    private void assertMetrics(String... expected) {
        var metrics = integration.getMetrics();
        for (var part : expected) {
            assertTrue(metrics.contains(part), () -> part + " not in " + metrics);
        }
    }

    private UUID outbound() {
        var id = UUID.randomUUID();
        fsm.initializeOwned(id);
        assertTrue(fsm.transition(id, EntityMigrationState.MIGRATING_OUT).success);
        queueUpdate(id);
        return id;
    }

    private UUID inbound() {
        var id = UUID.randomUUID();
        fsm.initializeOwned(id);
        assertTrue(fsm.transition(id, EntityMigrationState.MIGRATING_OUT).success);
        assertTrue(fsm.transition(id, EntityMigrationState.DEPARTED).success);
        assertTrue(fsm.transition(id, EntityMigrationState.GHOST).success);
        assertTrue(fsm.transition(id, EntityMigrationState.MIGRATING_IN).success);
        queueUpdate(id);
        return id;
    }

    private void queueUpdate(UUID id) {
        migrator.initiateOptimisticMigration(id, UUID.randomUUID());
        migrator.queueDeferredUpdate(id, new float[] { 1, 2, 3 }, new float[3]);
        assertEquals(1, migrator.getDeferredQueueSize(id));
    }
}
