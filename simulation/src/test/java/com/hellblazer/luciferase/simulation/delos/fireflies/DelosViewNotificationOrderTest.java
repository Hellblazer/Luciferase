/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 * <p>
 * This file is part of the Luciferase Simulation Framework.
 * <p>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package com.hellblazer.luciferase.simulation.delos.fireflies;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.fireflies.View;
import com.hellblazer.luciferase.simulation.integration.TestClusterBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A limit of Delos 0.5.1 that the view identifier inherits (RDR-025 phase 0): of two view changes installed one right
 * after the other, a listener can receive the older one last, and {@link FirefliesMembershipView#getCurrentViewId()} is
 * then the older identifier until the next change.
 * <p>
 * Real view changes cannot be made to follow each other this closely from outside, so the test calls the view's own
 * dispatch, {@code View.notifyListeners}, twice in a row, with the view's identifier changed in between as an install
 * would change it. It reaches both through reflection. Delos starts one virtual thread per listener per change, and
 * those take turns on a semaphore that is not fair.
 * <p>
 * If this test fails after a Delos upgrade, Delos delivers these in order (or no longer has these members): take the
 * limit out of {@code FirefliesMembershipView}'s documentation and remove the test.
 *
 * @author hal.hildebrand
 */
class DelosViewNotificationOrderTest {

    private static final int PAIRS = 20_000;

    @Test
    @Timeout(60)
    void theOlderOfTwoQuickViewChangesCanArriveLast() throws Exception {
        try (var cluster = new TestClusterBuilder().cardinality(4).build();
             var adapter = new FirefliesMembershipView(cluster.getView(0))) {
            var view = cluster.getView(0);
            var delivered = new Semaphore(0);
            adapter.addListener(change -> delivered.release());
            var up = new CountDownLatch(1);
            view.start(up::countDown, Duration.ofMillis(5), List.of());
            assertTrue(up.await(30, TimeUnit.SECONDS), "the view did not start");
            assertTrue(delivered.tryAcquire(30, TimeUnit.SECONDS), "no first view");

            var identifier = viewIdentifier(view);
            Method notifyListeners = View.class.getDeclaredMethod("notifyListeners", List.class, List.class);
            notifyListeners.setAccessible(true);
            var installed = identifier.get();
            var olderLast = false;
            var pair = 0;
            try {
                for (; !olderLast && pair < PAIRS; pair++) {
                    var older = DigestAlgorithm.DEFAULT.digest("older-" + pair);
                    identifier.set(older);
                    notifyListeners.invoke(view, List.of(), List.of());
                    identifier.set(DigestAlgorithm.DEFAULT.digest("newer-" + pair));
                    notifyListeners.invoke(view, List.of(), List.of());
                    assertTrue(delivered.tryAcquire(2, 30, TimeUnit.SECONDS), "a notification was lost, pair " + pair);
                    olderLast = older.equals(adapter.getCurrentViewId());
                }
            } finally {
                identifier.set(installed);
            }
            assertTrue(olderLast, "the older view never arrived last in " + pair + " pairs");
        }
    }

    @SuppressWarnings("unchecked")
    private static AtomicReference<Digest> viewIdentifier(View view) throws ReflectiveOperationException {
        var management = View.class.getDeclaredField("viewManagement");
        management.setAccessible(true);
        var viewManagement = management.get(view);
        var current = viewManagement.getClass().getDeclaredField("currentView");
        current.setAccessible(true);
        return (AtomicReference<Digest>) current.get(viewManagement);
    }
}
