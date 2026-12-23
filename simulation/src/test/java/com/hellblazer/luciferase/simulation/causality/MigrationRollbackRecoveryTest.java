// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.causality;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.delos.MembershipView;
import com.hellblazer.luciferase.simulation.persistence.MigrationRecoveryStateSink;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * A rolled-back migration ends OWNED, whatever rolled it back, and the entity can migrate again (Luciferase-8znoq.72).
 */
@Timeout(60)
class MigrationRollbackRecoveryTest {

    private final TestClock clock = new TestClock(1_000_000L);
    private EntityMigrationStateMachine fsm;

    private static final long TIMEOUT_MS = EntityMigrationStateMachine.Configuration.defaultConfig().migrationTimeoutMs;

    @BeforeEach
    void setUp() {
        fsm = new EntityMigrationStateMachine(new FirefliesViewMonitor(mock(MembershipView.class), 3),
                                              EntityMigrationStateMachine.Configuration.defaultConfig(), clock);
    }

    private UUID migratingOut() {
        var id = UUID.randomUUID();
        fsm.initializeOwned(id);
        assertTrue(fsm.transition(id, EntityMigrationState.MIGRATING_OUT).success);
        return id;
    }

    @Test
    void aViewChangeRollbackEndsOwnedAndTheEntityCanMigrateAgain() {
        var id = migratingOut();

        fsm.onViewChange();

        assertEquals(EntityMigrationState.OWNED, fsm.getState(id));
        assertTrue(fsm.transition(id, EntityMigrationState.MIGRATING_OUT).success, "The entity must be able to leave");
    }

    @Test
    void theNextInboundMigrationAfterAViewChangeGetsItsOwnDeadline() {
        var id = migratingOut();
        assertTrue(fsm.transition(id, EntityMigrationState.DEPARTED).success);
        assertTrue(fsm.transition(id, EntityMigrationState.GHOST).success);
        assertTrue(fsm.transition(id, EntityMigrationState.MIGRATING_IN).success);
        fsm.onViewChange();
        assertEquals(EntityMigrationState.GHOST, fsm.getState(id));
        clock.advance(EntityMigrationStateMachine.Configuration.defaultConfig().migrationTimeoutMs);

        assertTrue(fsm.transition(id, EntityMigrationState.MIGRATING_IN).success);

        assertEquals(List.of(), fsm.checkTimeouts(), "A migration that just started has not timed out");
    }

    @Test
    void listenersSeeTheRollbackBeforeTheEntityIsOwnedAgain() {
        var id = migratingOut();
        assertTrue(fsm.transition(id, EntityMigrationState.DEPARTED).success);
        var seen = new ArrayList<String>();
        fsm.addListener(new MigrationStateListener() {
            @Override
            public void onEntityStateTransition(Object entityId, EntityMigrationState from, EntityMigrationState to,
                                                EntityMigrationStateMachine.TransitionResult result) {
                seen.add(from + ">" + to);
            }

            @Override
            public void onViewChangeRollback(int rolledBackCount, int ghostCount) {
            }
        });

        // The commit-phase compensation: DEPARTED back to the source
        assertTrue(fsm.transition(id, EntityMigrationState.ROLLBACK_OWNED).success);

        assertEquals(List.of("DEPARTED>ROLLBACK_OWNED", "ROLLBACK_OWNED>OWNED"), seen);
        assertEquals(EntityMigrationState.OWNED, fsm.getState(id));
    }

    @Test
    void aDepartureBetweenTheStateReadAndTheRollbackIsKept() {
        var departInBetween = new AtomicBoolean();
        var racing = new EntityMigrationStateMachine(new FirefliesViewMonitor(mock(MembershipView.class), 3),
                                                     EntityMigrationStateMachine.Configuration.defaultConfig(), clock) {
            @Override
            public EntityMigrationState getState(Object entityId) {
                var read = super.getState(entityId);
                if (departInBetween.compareAndSet(true, false)) {
                    assertTrue(transition(entityId, EntityMigrationState.DEPARTED).success);
                }
                return read;
            }
        };
        var id = UUID.randomUUID();
        racing.initializeOwned(id);
        assertTrue(racing.transition(id, EntityMigrationState.MIGRATING_OUT).success);
        clock.advance(TIMEOUT_MS);
        departInBetween.set(true);

        var result = racing.rollbackTimedOut(id);

        assertFalse(result.success, "The acknowledgement got there first");
        assertEquals(EntityMigrationState.DEPARTED, racing.getState(id));
        assertEquals(0, racing.getTotalTimeoutRollbacks());
    }

    @Test
    void aMigrationNotYetPastItsDeadlineIsNotTakenBack() {
        var id = migratingOut();
        clock.advance(TIMEOUT_MS - 1);

        assertFalse(fsm.rollbackTimedOut(id).success);
        assertEquals(EntityMigrationState.MIGRATING_OUT, fsm.getState(id));
        assertEquals(0, fsm.getTotalTimeoutRollbacks());

        clock.advance(1);
        assertTrue(fsm.rollbackTimedOut(id).success);
        assertEquals(EntityMigrationState.OWNED, fsm.getState(id));
        assertEquals(1, fsm.getTotalTimeoutRollbacks());
    }

    @Test
    void aMigrationRestartedDuringAViewChangeKeepsItsDeadline() {
        var first = inbound();
        var second = inbound();
        var restarted = new HashSet<Object>();
        // As soon as either is abandoned, both are brought in again
        onTransition((id, from, to) -> {
            if (from == EntityMigrationState.MIGRATING_IN && to == EntityMigrationState.GHOST) {
                for (var entity : List.of(first, second)) {
                    if (fsm.getState(entity) == EntityMigrationState.GHOST && restarted.add(entity)) {
                        assertTrue(fsm.transition(entity, EntityMigrationState.MIGRATING_IN).success);
                    }
                }
            }
        });

        fsm.onViewChange();
        clock.advance(TIMEOUT_MS);

        assertEquals(Set.of(first, second), Set.copyOf(fsm.checkTimeouts()), "Both still have a deadline");
    }

    @Test
    void aCommitThatLandsAsTheViewChangesIsNotReportedAsRolledBack() {
        // The acknowledgement arrives the first time the view change looks the entity up
        var onLookup = new AtomicReference<Runnable>();
        var id = new Object() {
            @Override
            public int hashCode() {
                var hook = onLookup.getAndSet(null);
                if (hook != null) {
                    hook.run();
                }
                return 17;
            }
        };
        fsm.initializeOwned(id);
        assertTrue(fsm.transition(id, EntityMigrationState.MIGRATING_OUT).success);
        var seen = new ArrayList<String>();
        onTransition((entity, from, to) -> seen.add(from + ">" + to));
        onLookup.set(() -> assertTrue(fsm.transition(id, EntityMigrationState.DEPARTED).success));

        fsm.onViewChange();

        assertEquals(EntityMigrationState.DEPARTED, fsm.getState(id));
        assertEquals(List.of("MIGRATING_OUT>DEPARTED"), seen);
        assertEquals(0, fsm.getTotalRollbacks());
    }

    @Test
    void aViewChangeLeavesARecoveredOutboundEntityAlone() {
        var id = UUID.randomUUID().toString();
        // What a log replay leaves: the departure was written and no commit, so the destination may hold the entity
        new MigrationRecoveryStateSink(fsm).onEntityDeparture(id, "source", "target");

        fsm.onViewChange();

        assertEquals(EntityMigrationState.MIGRATING_OUT, fsm.getState(id));
        assertEquals(0, fsm.getTotalRollbacks());
    }

    @Test
    void aListenerMayStartTheNextMigrationFromTheRollback() {
        var id = migratingOut();
        onTransition((entity, from, to) -> {
            if (to == EntityMigrationState.ROLLBACK_OWNED) {
                assertTrue(fsm.transition(entity, EntityMigrationState.OWNED).success);
                assertTrue(fsm.transition(entity, EntityMigrationState.MIGRATING_OUT).success);
            }
        });

        assertTrue(fsm.transition(id, EntityMigrationState.ROLLBACK_OWNED).success);

        assertEquals(EntityMigrationState.MIGRATING_OUT, fsm.getState(id), "The rollback must not take it back again");
    }

    @Test
    void anEntityIsRefusedAfterItsRetriesUntilTheViewChangesOrItIsReset() {
        fsm = withRetries(1);
        var id = UUID.randomUUID();
        fsm.initializeOwned(id);
        failOneMigration(id);
        failOneMigration(id);

        assertFalse(fsm.transition(id, EntityMigrationState.MIGRATING_OUT).success, "One migration and one retry");
        assertEquals(EntityMigrationState.OWNED, fsm.getState(id));
        assertTrue(fsm.retriesExhausted(id));

        fsm.onViewChange();
        failOneMigration(id);
        failOneMigration(id);
        assertFalse(fsm.transition(id, EntityMigrationState.MIGRATING_OUT).success);

        fsm.resetRetries(id);
        assertTrue(fsm.transition(id, EntityMigrationState.MIGRATING_OUT).success);
    }

    @Test
    void aDepartureThatHoldsStartsTheRetryCountAfresh() {
        fsm = withRetries(1);
        var id = UUID.randomUUID();
        fsm.initializeOwned(id);
        failOneMigration(id);
        assertTrue(fsm.transition(id, EntityMigrationState.MIGRATING_OUT).success);
        assertTrue(fsm.transition(id, EntityMigrationState.DEPARTED).success);
        assertTrue(fsm.transition(id, EntityMigrationState.ROLLBACK_OWNED).success);

        failOneMigration(id);
    }

    @Test
    void aDepartureTakenBackAtOnceDoesNotStartTheRetryCountAfresh() {
        fsm = withRetries(1);
        var id = UUID.randomUUID();
        fsm.initializeOwned(id);
        failOneMigration(id);
        onTransition((entity, from, to) -> {
            if (to == EntityMigrationState.DEPARTED) {
                assertTrue(fsm.transition(entity, EntityMigrationState.ROLLBACK_OWNED).success);
            }
        });
        assertTrue(fsm.transition(id, EntityMigrationState.MIGRATING_OUT).success);
        assertTrue(fsm.transition(id, EntityMigrationState.DEPARTED).success);

        assertFalse(fsm.transition(id, EntityMigrationState.MIGRATING_OUT).success);
    }

    private EntityMigrationStateMachine withRetries(int retries) {
        var config = new EntityMigrationStateMachine.Configuration.Builder().maxRetries(retries).build();
        return new EntityMigrationStateMachine(new FirefliesViewMonitor(mock(MembershipView.class), 3), config, clock);
    }

    private void failOneMigration(UUID id) {
        assertTrue(fsm.transition(id, EntityMigrationState.MIGRATING_OUT).success);
        assertTrue(fsm.transition(id, EntityMigrationState.ROLLBACK_OWNED).success);
    }

    private UUID inbound() {
        var id = migratingOut();
        assertTrue(fsm.transition(id, EntityMigrationState.DEPARTED).success);
        assertTrue(fsm.transition(id, EntityMigrationState.GHOST).success);
        assertTrue(fsm.transition(id, EntityMigrationState.MIGRATING_IN).success);
        return id;
    }

    private interface Observer {
        void saw(Object entityId, EntityMigrationState from, EntityMigrationState to);
    }

    private void onTransition(Observer observer) {
        fsm.addListener(new MigrationStateListener() {
            @Override
            public void onEntityStateTransition(Object entityId, EntityMigrationState from, EntityMigrationState to,
                                                EntityMigrationStateMachine.TransitionResult result) {
                observer.saw(entityId, from, to);
            }

            @Override
            public void onViewChangeRollback(int rolledBackCount, int ghostCount) {
            }
        });
    }
}
