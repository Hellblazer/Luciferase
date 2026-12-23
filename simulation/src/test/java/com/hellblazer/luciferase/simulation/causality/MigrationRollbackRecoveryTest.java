// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.causality;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.delos.MembershipView;
import com.hellblazer.luciferase.simulation.persistence.MigrationRecoveryStateSink;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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

    /**
     * The acknowledgement is being applied, and holds the entry, when the view change comes to it. A view change that
     * decided on the state it read before the entry was free would report a rollback of a migration that committed.
     */
    @Test
    void aCommitThatLandsAsTheViewChangesIsNotReportedAsRolledBack() throws Exception {
        var holding = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var view = mock(FirefliesViewMonitor.class);
        when(view.checkStability()).thenAnswer(invocation -> {
            holding.countDown();
            assertTrue(release.await(30, TimeUnit.SECONDS));
            return new FirefliesViewMonitor.ViewStabilityCheck(true, null);
        });
        fsm = new EntityMigrationStateMachine(view, EntityMigrationStateMachine.Configuration.defaultConfig(), clock);
        var id = migratingOut();
        var seen = new CopyOnWriteArrayList<String>();
        onTransition((entity, from, to) -> seen.add(from + ">" + to));

        var commit = new FutureTask<>(() -> fsm.transition(id, EntityMigrationState.DEPARTED).success);
        var viewChange = new FutureTask<Void>(fsm::onViewChange, null);
        var viewChanger = new Thread(viewChange, "view-change");
        new Thread(commit, "commit").start();
        try {
            assertTrue(holding.await(30, TimeUnit.SECONDS), "The commit has the entry");
            viewChanger.start();
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (viewChanger.getState() != Thread.State.BLOCKED) {
                assertTrue(System.nanoTime() < deadline, "The view change must wait for the entry");
                Thread.onSpinWait();
            }
        } finally {
            release.countDown();
        }

        assertTrue(commit.get(30, TimeUnit.SECONDS));
        viewChange.get(30, TimeUnit.SECONDS);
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
    void aRecoveredOutboundEntityLeftAloneIsReportedOnce() {
        var id = UUID.randomUUID().toString();
        new MigrationRecoveryStateSink(fsm).onEntityDeparture(id, "source", "target");
        var logger = (Logger) LoggerFactory.getLogger(EntityMigrationStateMachine.class);
        var logged = new ListAppender<ILoggingEvent>();
        logged.start();
        logger.addAppender(logged);
        try {
            fsm.onViewChange();
            fsm.onViewChange();
        } finally {
            logger.detachAppender(logged);
        }

        var warnings = logged.list.stream()
                                  .filter(line -> line.getLevel() == Level.WARN)
                                  .map(ILoggingEvent::getFormattedMessage)
                                  .filter(line -> line.contains(id))
                                  .toList();
        assertEquals(1, warnings.size(), "" + logged.list);
    }

    @Test
    void aDepartureThatAListenerMovesStraightOnStartsTheRetryCountAfresh() {
        fsm = withRetries(1);
        var id = UUID.randomUUID();
        fsm.initializeOwned(id);
        failOneMigration(id);
        onTransition((entity, from, to) -> {
            if (to == EntityMigrationState.DEPARTED) {
                assertTrue(fsm.transition(entity, EntityMigrationState.GHOST).success);
            }
        });
        assertTrue(fsm.transition(id, EntityMigrationState.MIGRATING_OUT).success);
        assertTrue(fsm.transition(id, EntityMigrationState.DEPARTED).success);
        assertTrue(fsm.transition(id, EntityMigrationState.MIGRATING_IN).success);
        assertTrue(fsm.transition(id, EntityMigrationState.OWNED).success);

        failOneMigration(id);

        assertFalse(fsm.retriesExhausted(id), "The failure before the departure no longer counts");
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
