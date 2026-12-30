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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@link FirefliesMembershipView} takes from Delos without checking it (RDR-025 phase 0): one registration is given
 * the view changes one at a time, in the order the views were installed. The adapter keeps the last one it was given as
 * the installed view, so an older one delivered last would stay until the next change. Delos 0.5.1 did not do this;
 * 0.5.2 and later do.
 * <p>
 * Real view changes cannot be made to follow each other closely from outside, so the test calls the view's own dispatch,
 * {@code View.notifyListeners}, many times in a row, through reflection. If it stops compiling or fails after a Delos
 * upgrade, the adapter needs a look.
 *
 * @author hal.hildebrand
 */
class DelosViewNotificationOrderTest {

    private static final int VIEWS = 2_000;

    @Test
    @Timeout(60)
    void viewChangesThatFollowEachOtherCloselyArriveOneAtATimeAndInOrder() throws Exception {
        try (var cluster = new TestClusterBuilder().cardinality(4).build();
             var adapter = new FirefliesMembershipView(cluster.getView(0))) {
            var view = cluster.getView(0);
            var received = new CopyOnWriteArrayList<Digest>();
            var inside = new AtomicInteger();
            var overlapped = new AtomicBoolean();
            var first = new CountDownLatch(1);
            adapter.addListener(change -> {
                if (inside.incrementAndGet() > 1) {
                    overlapped.set(true);
                }
                received.add(change.viewId());
                Thread.yield();
                inside.decrementAndGet();
                first.countDown();
            });
            view.start(() -> {
            }, Duration.ofMillis(5), List.of());
            assertTrue(first.await(30, TimeUnit.SECONDS), "no first view");

            Method notifyListeners = View.class.getDeclaredMethod("notifyListeners", Digest.class, List.class,
                                                                  List.class);
            notifyListeners.setAccessible(true);
            var installed = new ArrayList<Digest>(received);
            var deliveries = new ArrayList<CompletableFuture<?>>();
            for (var i = 0; i < VIEWS; i++) {
                var id = DigestAlgorithm.DEFAULT.digest("view-" + i);
                installed.add(id);
                var queued = (List<?>) notifyListeners.invoke(view, id, List.of(), List.of());
                assertFalse(queued.isEmpty(), "nothing was announced");
                queued.forEach(f -> deliveries.add((CompletableFuture<?>) f));
            }
            CompletableFuture.allOf(deliveries.toArray(CompletableFuture[]::new)).get(30, TimeUnit.SECONDS);

            assertFalse(overlapped.get(), "two notifications of one registration ran at once");
            assertEquals(installed, received, "not every view, or not in install order");
            assertEquals(installed.getLast(), adapter.getCurrentViewId());
            assertEquals(installed.getLast(), adapter.installedView().viewId());
        }
    }
}
