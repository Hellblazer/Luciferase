/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 * <p>
 * This file is part of the Luciferase Simulation Framework.
 * <p>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package com.hellblazer.luciferase.simulation.causality;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubbleMigrationIntegration;
import com.hellblazer.luciferase.simulation.delos.MembershipView;
import com.hellblazer.luciferase.simulation.delos.fireflies.FirefliesMembershipView;
import com.hellblazer.luciferase.simulation.delos.mock.DelosViewDouble;
import com.hellblazer.luciferase.simulation.delos.mock.MockFirefliesView;
import com.hellblazer.luciferase.simulation.distributed.migration.MigrationOracle;
import com.hellblazer.luciferase.simulation.distributed.migration.OptimisticMigratorImpl;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A real Fireflies view has no identifier until it has delivered a view change, and no transfer is committed while it
 * has none (RDR-025 phase 0). Membership views that carry no identifiers, such as test mocks, are not affected.
 *
 * @author hal.hildebrand
 */
class NoViewRefusesTransferTest {

    private static final int THRESHOLD = 3;

    private final DelosViewDouble         delos   = new DelosViewDouble();
    private final FirefliesMembershipView view    = new FirefliesMembershipView(delos.view());
    private final FirefliesViewMonitor    monitor = new FirefliesViewMonitor(view, THRESHOLD);

    private EntityMigrationStateMachine stateMachine(FirefliesViewMonitor viewMonitor) {
        return new EntityMigrationStateMachine(viewMonitor, EntityMigrationStateMachine.Configuration.defaultConfig(),
                                               new TestClock(1_000L));
    }

    private void deliverAndSettle(String viewName) {
        delos.deliver(DigestAlgorithm.DEFAULT.digest(viewName));
        monitor.onTick(2_000L);  // the tests tick to 1_000 before the delivery, so this is past the threshold
    }

    @Test
    void theViewIsNotStableWhileItHasNoIdentifier() {
        monitor.onTick(1_000L);

        var check = monitor.checkStability();

        assertNull(check.viewId());
        assertFalse(check.stable(), "no view has been received");
        assertFalse(monitor.isViewStable());
    }

    @Test
    void theStateMachineCommitsNoDepartureBeforeTheFirstView() {
        var fsm = stateMachine(monitor);
        var entity = UUID.randomUUID();
        fsm.initializeOwned(entity);
        assertTrue(fsm.transition(entity, EntityMigrationState.MIGRATING_OUT).success);
        monitor.onTick(1_000L);

        var refused = fsm.transition(entity, EntityMigrationState.DEPARTED);

        assertFalse(refused.success, "a departure with no view");
        assertEquals("View not stable", refused.reason);
        assertEquals(EntityMigrationState.MIGRATING_OUT, fsm.getState(entity));

        deliverAndSettle("first");

        assertTrue(fsm.transition(entity, EntityMigrationState.DEPARTED).success, "the first view allows it");
    }

    @Test
    void theBubbleCommitsNoArrivalBeforeTheFirstView() {
        // The state machine gets a view that is always stable, so the refusal under test is the integration's own
        var fsmView = mock(FirefliesViewMonitor.class);
        when(fsmView.checkStability()).thenReturn(new FirefliesViewMonitor.ViewStabilityCheck(true, null));
        var fsm = stateMachine(fsmView);
        var bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 100L);
        try {
            var integration = new EnhancedBubbleMigrationIntegration(bubble, fsm, mock(MigrationOracle.class),
                                                                     new OptimisticMigratorImpl(), monitor, 1);
            var entity = UUID.randomUUID();
            fsm.initializeOwned(entity);
            assertTrue(fsm.transition(entity, EntityMigrationState.MIGRATING_OUT).success);
            assertTrue(fsm.transition(entity, EntityMigrationState.DEPARTED).success);
            assertTrue(fsm.transition(entity, EntityMigrationState.GHOST).success);
            assertTrue(fsm.transition(entity, EntityMigrationState.MIGRATING_IN).success);
            monitor.onTick(1_000L);

            integration.processMigrations();
            integration.processMigrations();

            assertEquals(EntityMigrationState.MIGRATING_IN, fsm.getState(entity), "an arrival with no view");

            deliverAndSettle("first");
            integration.processMigrations();

            assertEquals(EntityMigrationState.OWNED, fsm.getState(entity), "the first view allows it");
        } finally {
            bubble.close();
        }
    }

    @Test
    void aWrapperOfAViewWithIdentifiersIsRefusedToo() {
        var wrapped = new FirefliesViewMonitor(wrapping(view), THRESHOLD);
        wrapped.onTick(1_000L);

        assertFalse(wrapped.checkStability().stable(), "no view has been received");

        delos.deliver(DigestAlgorithm.DEFAULT.digest("first"));
        wrapped.onTick(2_000L);

        assertTrue(wrapped.checkStability().stable());
        assertEquals(DigestAlgorithm.DEFAULT.digest("first"), wrapped.getCurrentViewId());
    }

    /** A membership view that passes on to another, as a decorator does. */
    private static <M> MembershipView<M> wrapping(MembershipView<M> inner) {
        return new MembershipView<>() {
            @Override
            public Stream<M> getMembers() {
                return inner.getMembers();
            }

            @Override
            public Stream<M> activeMembers() {
                return inner.activeMembers();
            }

            @Override
            public void addListener(Consumer<ViewChange<M>> listener) {
                inner.addListener(listener);
            }

            @Override
            public InstalledView<M> installedView() {
                return inner.installedView();
            }
        };
    }

    @Test
    void aMembershipViewWithoutIdentifiersIsNotRefused() {
        var unidentified = new FirefliesViewMonitor(new MockFirefliesView<String>(), THRESHOLD);
        var fsm = stateMachine(unidentified);
        var entity = UUID.randomUUID();
        fsm.initializeOwned(entity);
        assertTrue(fsm.transition(entity, EntityMigrationState.MIGRATING_OUT).success);

        assertNull(unidentified.getCurrentViewId());
        assertTrue(fsm.transition(entity, EntityMigrationState.DEPARTED).success);
    }
}
