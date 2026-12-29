/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.simulation.consensus.choam.EntityHistory.Incarnation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3d;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * That {@link EntityHistory} sees what {@link MultiNodeOwnershipTest} relies on it to see.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class EntityHistoryTest {

    private static final Digest NODE_A = DigestAlgorithm.DEFAULT.digest("A");
    private static final Digest NODE_B = DigestAlgorithm.DEFAULT.digest("B");

    private final Incarnation   a       = new Incarnation(NODE_A, 0);
    private final Incarnation   b       = new Incarnation(NODE_B, 0);
    private final EntityHistory history = new EntityHistory();

    @Test
    void aHandoverThatGoesOnWhereTheSourceStoppedIsSound() {
        step(a, 0, 0, 1, 10);
        step(a, 0, 1, 2, 20);
        step(b, 1, 2, 3, 50);
        step(a, 2, 3, 4, 90);
        assertEquals(List.of(), history.violations());
        assertEquals(List.of(30L, 40L), history.pauses());
        assertTrue(history.moved("e"));
    }

    @Test
    void twoNodesAtOneVersionAreAViolation() {
        step(a, 0, 0, 1, 10);
        step(b, 0, 1, 2, 20);
        violated("ran twice");
    }

    @Test
    void theSourceRunningOnAfterTheTargetIsAViolation() {
        step(a, 0, 0, 1, 10);
        step(b, 1, 1, 2, 20);
        step(a, 0, 2, 3, 30);
        violated("ran twice");
    }

    /** As when the target starts from the snapshot in the log, without the state that the source has sent. */
    @Test
    void motionThatTheTargetDoesNotHaveIsAViolation() {
        step(a, 0, 0, 1, 10);
        step(a, 0, 1, 2, 20);
        step(b, 1, 1, 2, 30);
        violated("jumped");
    }

    @Test
    void whatIsTakenOverGoesOnAtTheSameVersionFromAPlaceWhereItWas() {
        history.opened(a, 7);
        step(a, 0, 0, 1, 10);
        step(a, 0, 1, 2, 20);
        history.over(NODE_A, 7);
        step(b, 0, 1, 2, 50);
        assertEquals(List.of(), history.violations());
        assertEquals(1, history.rewound());
        assertEquals(List.of(10L), history.undone());
    }

    @Test
    void whatIsTakenOverMayNotGoOnFromAnywhereElse() {
        history.opened(a, 7);
        step(a, 0, 0, 1, 10);
        history.over(NODE_A, 7);
        step(b, 0, 3, 4, 50);
        violated("jumped");
    }

    @Test
    void aNodeThatRunsOnAfterTheLogHasEvictedItIsAViolation() {
        history.opened(a, 7);
        step(a, 0, 0, 1, 10);
        history.over(NODE_A, 7);
        step(a, 0, 1, 2, 20);
        violated("after the log had evicted it");
    }

    @Test
    void aNodeThatHasStartedAgainMayBeginEarlierAndIsCounted() {
        step(a, 1, 0, 1, 10);
        step(a, 1, 1, 2, 20);
        step(new Incarnation(NODE_A, 1), 1, 0, 1, 30);
        assertEquals(List.of(), history.violations());
        assertEquals(1, history.rewound());
    }

    @Test
    void aNodeThatHasStartedAgainMayNotBeginAnywhereElse() {
        step(a, 1, 0, 1, 10);
        step(a, 1, 1, 2, 20);
        step(new Incarnation(NODE_A, 1), 1, 1, 2, 30);
        violated("wrong place");
        assertEquals(0, history.rewound());
    }

    @Test
    void theTargetMayBeginAtTheSnapshotOnceTheLogHasReleasedTheEntity() {
        step(a, 0, 0, 1, 10);
        step(a, 0, 1, 2, 20);
        history.moved("e", 1, new Point3d(1, 0, 0), true);
        history.settled("e", 1, true);
        step(b, 1, 1, 2, 30);
        assertEquals(List.of(), history.violations());
        assertEquals(1, history.rewound());
        assertEquals(List.of(10L), history.pauses());
    }

    @Test
    void theTargetMayNotBeginAtTheSnapshotWhileTheLogWaitsForTheState() {
        step(a, 0, 0, 1, 10);
        step(a, 0, 1, 2, 20);
        history.moved("e", 1, new Point3d(1, 0, 0), true);
        step(b, 1, 1, 2, 30);
        violated("jumped");
    }

    @Test
    void theTargetMayNotBeginAtTheSnapshotOnceTheStateHasCome() {
        step(a, 0, 0, 1, 10);
        step(a, 0, 1, 2, 20);
        history.moved("e", 1, new Point3d(1, 0, 0), true);
        history.settled("e", 1, false);
        step(b, 1, 1, 2, 30);
        violated("jumped");
    }

    @Test
    void aTargetThatHasStartedAgainMayBeginAtTheSnapshotOnceTheLogNoLongerWaits() {
        step(a, 0, 0, 1, 10);
        step(a, 0, 1, 2, 20);
        history.moved("e", 1, new Point3d(1, 0, 0), true);
        step(b, 1, 2, 3, 30);
        history.settled("e", 1, false);
        step(new Incarnation(NODE_B, 1), 1, 1, 2, 40);
        assertEquals(List.of(), history.violations());
        assertEquals(1, history.rewound());
    }

    @Test
    void aReleaseCountsAfterACheckpointThatDidNotTellOfIt() {
        step(a, 0, 0, 1, 10);
        step(a, 0, 1, 2, 20);
        history.moved("e", 1, new Point3d(1, 0, 0), true);
        history.settled("e", 1, false);
        history.settled("e", 1, true);
        step(b, 1, 1, 2, 30);
        assertEquals(List.of(), history.violations());
        assertEquals(1, history.rewound());
    }

    /** It had nothing of this version to lose when it started again: the source's state is what it starts from. */
    @Test
    void aNodeThatStartedAgainEarlierMayNotBeginAtTheSnapshotOfALaterHandover() {
        step(a, 0, 0, 1, 10);
        step(a, 0, 1, 2, 20);
        history.moved("e", 1, new Point3d(1, 0, 0), true);
        history.settled("e", 1, false);
        step(new Incarnation(NODE_B, 1), 1, 1, 2, 30);
        violated("jumped");
        assertEquals(0, history.rewound());
    }

    /** A checkpoint tells of the moves again, and cannot tell a release from an arrival. */
    @Test
    void aReleaseIsNotForgottenWhenACheckpointTellsOfTheMoveAgain() {
        step(a, 0, 0, 1, 10);
        step(a, 0, 1, 2, 20);
        history.moved("e", 1, new Point3d(1, 0, 0), true);
        history.settled("e", 1, true);
        history.moved("e", 1, new Point3d(1, 0, 0), false);
        history.settled("e", 1, false);
        step(b, 1, 1, 2, 30);
        assertEquals(List.of(), history.violations());
        assertEquals(1, history.rewound());
    }

    @Test
    void aNodeThatRunsOnMayNotGoBackToTheSnapshotOfItsWithdrawal() {
        step(a, 0, 0, 1, 10);
        step(a, 0, 1, 2, 20);
        history.moved("e", 1, new Point3d(1, 0, 0), false);
        step(a, 1, 1, 2, 30);
        violated("jumped");
    }

    @Test
    void aNodeThatRunsOnAfterItHasStartedAgainIsAViolation() {
        step(new Incarnation(NODE_A, 1), 1, 0, 1, 10);
        step(a, 1, 1, 2, 20);
        violated("started again");
    }

    private void step(Incarnation by, long version, double from, double to, long nanos) {
        history.step("e", by, version, new Point3d(from, 0, 0), new Point3d(to, 0, 0), nanos);
    }

    private void violated(String how) {
        assertEquals(1, history.violations().size(), () -> history.violations().toString());
        assertTrue(history.violations().getFirst().contains(how), () -> history.violations().toString());
    }
}
