// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.causality.EntityMigrationState;
import com.hellblazer.luciferase.simulation.causality.EntityMigrationStateMachine;
import com.hellblazer.luciferase.simulation.causality.FirefliesViewMonitor;
import com.hellblazer.luciferase.simulation.causality.MigrationStateListener;
import com.hellblazer.luciferase.simulation.distributed.migration.MigrationOracle;
import com.hellblazer.luciferase.simulation.distributed.migration.OptimisticMigratorImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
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
    private final MigrationOracle oracle = mock(MigrationOracle.class);
    private EnhancedBubble bubble;
    private EntityMigrationStateMachine fsm;
    private EnhancedBubbleMigrationIntegration integration;

    @BeforeEach
    void setUp() {
        when(fsmView.checkStability()).thenReturn(STABLE);
        when(integrationView.checkStability()).thenReturn(STABLE);
        bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 100L);
        integrate(1);
    }

    private void integrate(int stabilityTicks) {
        fsm = new EntityMigrationStateMachine(fsmView, EntityMigrationStateMachine.Configuration.defaultConfig(), clock);
        integration = new EnhancedBubbleMigrationIntegration(bubble, fsm, oracle, migrator, integrationView,
                                                             stabilityTicks);
    }

    private void tick(int ticks) {
        for (var i = 0; i < ticks; i++) {
            integration.processMigrations();
        }
    }

    /** One entity of the bubble is reported across the boundary, every tick. */
    private UUID crossing() {
        var id = UUID.randomUUID();
        bubble.addEntity(id.toString(), new Point3f(0.5f, 0.5f, 0.5f), "content");
        when(oracle.getEntitiesCrossingBoundaries()).thenReturn(Set.of(id.toString()));
        when(oracle.getTargetBubble(any())).thenReturn(UUID.randomUUID());
        return id;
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
        integrate(3);
        var id = inbound();
        var before = DigestAlgorithm.DEFAULT.digest("before");
        when(integrationView.checkStability()).thenReturn(new FirefliesViewMonitor.ViewStabilityCheck(true, before));
        when(integrationView.getCurrentViewId()).thenReturn(DigestAlgorithm.DEFAULT.digest("after"));

        tick(3);

        assertEquals(EntityMigrationState.MIGRATING_IN, fsm.getState(id));
        assertMetrics("completed=0,", "pending=1}");

        when(integrationView.getCurrentViewId()).thenReturn(before);
        tick(2);
        assertEquals(EntityMigrationState.MIGRATING_IN, fsm.getState(id), "The new view starts its own count");
        tick(1);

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
        assertEquals(1, migrator.getTotalMigrationsRolledBack(), "Only the rolled-back migration is discarded as one");
        assertEquals(1, fsm.getTotalTimeoutRollbacks());
        assertMetrics("timeouts=1,");
    }

    @Test
    void aViewChangeRollbackDiscardsTheQueuedUpdates() {
        var leaving = outbound();
        var arriving = inbound();

        fsm.onViewChange();

        assertEquals(0, migrator.getDeferredQueueSize(arriving), "An abandoned arrival keeps nothing");
        migrator.initiateOptimisticMigration(leaving, UUID.randomUUID());
        assertEquals(0, migrator.getDeferredQueueSize(leaving), "The next migration must not inherit them");
    }

    @Test
    void onlyAMigrationTheMigratorHeldIsCountedAsRolledBackByIt() {
        outbound();
        // An arrival the migrator was never told of
        var id = UUID.randomUUID();
        fsm.initializeOwned(id);
        assertTrue(fsm.transition(id, EntityMigrationState.MIGRATING_OUT).success);
        assertTrue(fsm.transition(id, EntityMigrationState.DEPARTED).success);
        assertTrue(fsm.transition(id, EntityMigrationState.GHOST).success);
        assertTrue(fsm.transition(id, EntityMigrationState.MIGRATING_IN).success);

        fsm.onViewChange();

        assertEquals(1, migrator.getTotalMigrationsRolledBack());
    }

    @Test
    void anArrivalBroughtBackDuringAViewChangeStillCommits() {
        var first = inbound();
        var second = inbound();
        var restarted = new HashSet<Object>();
        fsm.addListener(new MigrationStateListener() {
            @Override
            public void onEntityStateTransition(Object entityId, EntityMigrationState from, EntityMigrationState to,
                                                EntityMigrationStateMachine.TransitionResult result) {
                if (from == EntityMigrationState.MIGRATING_IN && to == EntityMigrationState.GHOST) {
                    for (var entity : List.of(first, second)) {
                        if (fsm.getState(entity) == EntityMigrationState.GHOST && restarted.add(entity)) {
                            fsm.transition(entity, EntityMigrationState.MIGRATING_IN);
                        }
                    }
                }
            }

            @Override
            public void onViewChangeRollback(int rolledBackCount, int ghostCount) {
            }
        });

        fsm.onViewChange();
        tick(1);

        assertEquals(EntityMigrationState.OWNED, fsm.getState(first));
        assertEquals(EntityMigrationState.OWNED, fsm.getState(second));
    }

    @Test
    void aMigrationTakenBackAsItStartsIsNeitherSentNorCounted() {
        failEveryDispatch();
        var id = crossing();

        tick(1);

        assertEquals(EntityMigrationState.OWNED, fsm.getState(id));
        assertNull(integration.getLastDepartureEvent(), "Nothing to announce");
        assertMetrics("initiated=0,");
    }

    @Test
    void aMigrationThatHasDepartedByTheTimeItStartsIsCounted() {
        fsm.addListener(new MigrationStateListener() {
            @Override
            public void onEntityStateTransition(Object entityId, EntityMigrationState from, EntityMigrationState to,
                                                EntityMigrationStateMachine.TransitionResult result) {
                if (to == EntityMigrationState.MIGRATING_OUT) {
                    fsm.transition(entityId, EntityMigrationState.DEPARTED);
                }
            }

            @Override
            public void onViewChangeRollback(int rolledBackCount, int ghostCount) {
            }
        });
        var id = crossing();

        tick(1);

        assertEquals(EntityMigrationState.DEPARTED, fsm.getState(id));
        assertNull(integration.getLastDepartureEvent(), "Nothing is left to announce");
        assertMetrics("initiated=1,");
    }

    @Test
    void aDepartureThatSucceedsKeepsNoQueuedUpdates() {
        var id = outbound();

        assertTrue(fsm.transition(id, EntityMigrationState.DEPARTED).success);

        assertEquals(0, migrator.getDeferredQueueSize(id));
        assertEquals(0, migrator.getTotalDeferredEventsFlushed(), "They were dropped, not applied");
    }

    /** A receiver takes two departures of one entity with one stamp for a departure and its retry. */
    @Test
    void aLaterDepartureOfTheSameEntityCarriesALaterStamp() {
        var id = crossing();
        tick(1);
        var first = integration.getLastDepartureEvent();
        assertTrue(fsm.transition(id, EntityMigrationState.ROLLBACK_OWNED).success);

        tick(1);

        var second = integration.getLastDepartureEvent();
        assertEquals(id, second.getEntityId());
        assertNotSame(first, second);
        assertTrue(second.getLamportClock() > first.getLamportClock(),
                   first.getLamportClock() + " then " + second.getLamportClock());
    }

    @Test
    void anEntityThatKeepsFailingStopsBeingRetried() {
        var attempts = failEveryDispatch();
        var id = crossing();

        tick(10);

        assertEquals(1 + EntityMigrationStateMachine.Configuration.defaultConfig().maxRetries, attempts.get());
        assertEquals(attempts.get(), migrator.getTotalMigrationsInitiated(), "Nothing is opened for a refused entity");
        assertEquals(EntityMigrationState.OWNED, fsm.getState(id));
    }

    /** As MigrationCoordinator does when it cannot dispatch: take the migration back from inside the notification. */
    private AtomicInteger failEveryDispatch() {
        var attempts = new AtomicInteger();
        fsm.addListener(new MigrationStateListener() {
            @Override
            public void onEntityStateTransition(Object entityId, EntityMigrationState from, EntityMigrationState to,
                                                EntityMigrationStateMachine.TransitionResult result) {
                if (to == EntityMigrationState.MIGRATING_OUT) {
                    attempts.incrementAndGet();
                    fsm.transition(entityId, EntityMigrationState.ROLLBACK_OWNED);
                }
            }

            @Override
            public void onViewChangeRollback(int rolledBackCount, int ghostCount) {
            }
        });
        return attempts;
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
