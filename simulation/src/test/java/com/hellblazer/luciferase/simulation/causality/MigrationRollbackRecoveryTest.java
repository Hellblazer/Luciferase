// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.causality;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.delos.MembershipView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * A rolled-back migration ends OWNED, whatever rolled it back, and the entity can migrate again (Luciferase-8znoq.72).
 */
@Timeout(60)
class MigrationRollbackRecoveryTest {

    private final TestClock clock = new TestClock(1_000_000L);
    private EntityMigrationStateMachine fsm;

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
}
