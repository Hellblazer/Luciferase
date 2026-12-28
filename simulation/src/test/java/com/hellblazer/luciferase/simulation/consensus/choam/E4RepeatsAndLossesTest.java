/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.choam.support.TransactionFailed;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-025 phase 1, E4: what a client's timeout says about a transaction. The submissions use
 * {@code Session.submit(message, timeout)}, which offers one signed transaction, again if a member refuses it for the
 * moment, and signs it anew for the next view if the view it was of ends without it (Delos 0.5.4). It is executed once at
 * most. A submission that no member may have taken ends with {@code TransactionFailed}, one that a member may have with
 * {@code TimeoutException}. The counts under load are in {@code LoadMeasurementTest}.
 *
 * @author hal.hildebrand
 */
class E4RepeatsAndLossesTest {

    private static final Logger        log           = LoggerFactory.getLogger(E4RepeatsAndLossesTest.class);
    private static final Duration      WAIT          = Duration.ofSeconds(20);
    private static final Duration      GIVE_UP       = Duration.ofMillis(1);
    /** The most submissions made to get as many as a test wants that a member may have. */
    private static final int           ATTEMPTS      = 200;

    /**
     * A submission that the client gave up on with a {@code TimeoutException} can be queued at a member and applied
     * later. Not every one: what is still queued when its view ends is not offered again, as the client no longer waits.
     * One that ends with {@code TransactionFailed} is never applied. Here that takes the timer beating the first offer,
     * which no run has shown; the next test has one end so.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aSubmissionTheClientGaveUpOnIsStillApplied(@WorkDirectory Path dir) throws Exception {
        try (var cluster = ChoamCluster.builder(dir).start()) {
            var node = cluster.node(0);
            var timedOut = new ArrayList<Long>();
            var failed = new ArrayList<Long>();
            for (long id = 0; timedOut.size() < 20 && id < ATTEMPTS; id++) {
                var end = gaveUp(node.submit(id, 64, GIVE_UP));
                if (end instanceof TimeoutException) {
                    timedOut.add(id);
                } else if (end instanceof TransactionFailed) {
                    failed.add(id);
                }
            }
            assertTrue(!timedOut.isEmpty(), "no submission that a member may have timed out; failed: " + failed.size());

            cluster.awaitApplied(cluster.nodes(), timedOut, Duration.ofSeconds(10));
            var applied = timedOut.stream().filter(node.ledger()::contains).count();
            log.info("E4 gave up on {} submissions a member may have, {} of them applied afterwards, and on {} none can",
                     timedOut.size(), applied, failed.size());
            assertTrue(applied > 0, "no submission the client gave up on was applied: " + cluster.states());
            assertEquals(List.of(), failed.stream().filter(node.ledger()::contains).toList(),
                         "a submission no member can have taken was applied");
        }
    }

    /**
     * A submission that no member was offered ends with {@code TransactionFailed} and not {@code TimeoutException}, and
     * is not applied. Its node is given no permit to submit, so this does not depend on which of two threads is first.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aSubmissionNoMemberWasOfferedEndsWithTransactionFailed(@WorkDirectory Path dir) throws Exception {
        try (var cluster = ChoamCluster.builder(dir).submitsNothing(0).start()) {
            var end = gaveUp(cluster.node(0).submit(0, 64, Duration.ofMillis(100)));
            assertInstanceOf(TransactionFailed.class, end);

            // a later transaction, through another node, is applied by all: this one by none
            var later = cluster.firstDecided(cluster.node(1), WAIT);
            assertTrue(later >= 0 && cluster.awaitApplied(cluster.nodes(), List.of(later), WAIT), cluster.states());
            assertTrue(cluster.nodes().stream().noneMatch(n -> n.ledger().contains(0L)), cluster.states());
        }
    }

    /**
     * What a source does that submits a batch again with the same identifier until it is recorded: the batch can be
     * applied twice.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aBatchSubmittedAgainAfterATimeoutIsAppliedTwice(@WorkDirectory Path dir) throws Exception {
        try (var cluster = ChoamCluster.builder(dir).start()) {
            var node = cluster.node(0);
            var again = new ArrayList<Long>();
            for (long id = 0; again.size() < 5 && id < ATTEMPTS; id++) {
                // only one that a member may have can be applied twice
                if (gaveUp(node.submit(id, 64, GIVE_UP)) instanceof TimeoutException) {
                    node.submit(id, 64, WAIT);
                    again.add(id);
                }
            }
            assertTrue(!again.isEmpty(), "no submission timed out");

            assertTrue(Utils.waitForCondition((int) WAIT.toMillis(), 20, () -> {
                var applications = node.ledger().applications();
                return again.stream().anyMatch(id -> applications.getOrDefault(id, List.of()).size() == 2);
            }), "nothing was applied twice: " + node.ledger().applications());
        }
    }

    /**
     * How a submission ended that the client gave up on: with {@code TimeoutException} if a member may have it, with
     * {@code TransactionFailed} if none can. Null if it was applied.
     */
    private static Throwable gaveUp(java.util.concurrent.CompletableFuture<Long> future) throws InterruptedException {
        try {
            future.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
            return null;
        } catch (java.util.concurrent.ExecutionException e) {
            var cause = e.getCause();
            if (cause instanceof TimeoutException || cause instanceof TransactionFailed) {
                return cause;
            }
            throw new AssertionError("the submission ended otherwise", cause);
        } catch (TimeoutException e) {
            throw new AssertionError("the client's timeout did not fire", e);
        }
    }
}
