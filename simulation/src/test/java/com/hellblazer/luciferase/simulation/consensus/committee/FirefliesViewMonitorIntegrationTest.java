/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase Simulation Framework.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program.  If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.simulation.consensus.committee;

import com.hellblazer.luciferase.simulation.causality.FirefliesViewMonitor;
import com.hellblazer.luciferase.simulation.delos.MembershipView;
import com.hellblazer.luciferase.simulation.delos.fireflies.FirefliesMembershipView;
import com.hellblazer.luciferase.simulation.delos.mock.DelosViewDouble;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Integration tests for FirefliesViewMonitor getCurrentViewId() wrapper.
 *
 * Tests cover:
 * - getCurrentViewId() returns the identifier of the last view change, and null before the first
 * - View ID changes on view change
 * - getCurrentViewId() thread safety
 *
 * @author hal.hildebrand
 */
class FirefliesViewMonitorIntegrationTest {

    private final DelosViewDouble delos = new DelosViewDouble();

    @Test
    void testGetCurrentViewId() {
        // Given: FirefliesViewMonitor with a FirefliesMembershipView over a Delos view
        var monitor = new FirefliesViewMonitor(new FirefliesMembershipView(delos.view()));
        assertNull(monitor.getCurrentViewId(), "no identifier before the first view change");

        // When: Delos delivers a view change
        var viewId = DigestAlgorithm.DEFAULT.random();
        delos.deliver(viewId);

        // Then: the identifier is the view change's, not the context's
        assertEquals(viewId, monitor.getCurrentViewId(), "getCurrentViewId() must return the view's identifier");
        assertNotEquals(delos.contextId(), monitor.getCurrentViewId());
    }

    @Test
    void testViewIdChangesOnViewChange() {
        // Given: FirefliesViewMonitor with a first view
        var monitor = new FirefliesViewMonitor(new FirefliesMembershipView(delos.view()));
        var viewId1 = DigestAlgorithm.DEFAULT.random();
        delos.deliver(viewId1);
        assertEquals(viewId1, monitor.getCurrentViewId());

        // When: the view changes
        var viewId2 = DigestAlgorithm.DEFAULT.random();
        delos.deliver(viewId2);

        // Then: so does the identifier
        assertEquals(viewId2, monitor.getCurrentViewId());
    }

    @Test
    void testGetCurrentViewIdThreadSafety() {
        // Given: FirefliesViewMonitor with a first view
        var monitor = new FirefliesViewMonitor(new FirefliesMembershipView(delos.view()));
        var views = java.util.stream.IntStream.range(0, 100)
                                              .mapToObj(i -> DigestAlgorithm.DEFAULT.digest("view-" + i))
                                              .toList();
        delos.deliver(views.getFirst());

        // When: threads read the identifier while view changes arrive on another
        var failures = new java.util.concurrent.ConcurrentLinkedQueue<Throwable>();
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        Runnable reader = () -> {
            try {
                var newest = 0;
                for (int i = 0; i < 100; i++) {
                    var seen = views.indexOf(monitor.getCurrentViewId());
                    assertTrue(seen >= newest, "read view " + seen + " after view " + newest);
                    newest = seen;
                    reads.incrementAndGet();
                }
            } catch (Throwable t) {
                failures.add(t);
            }
        };
        var thread1 = new Thread(reader);
        var thread2 = new Thread(reader);
        thread1.start();
        thread2.start();
        views.subList(1, views.size()).forEach(delos::deliver);

        // Then: every read sees a delivered view, never an older one than before
        for (var thread : new Thread[] { thread1, thread2 }) {
            try {
                thread.join(60_000);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            assertFalse(thread.isAlive(), "reader finished");
        }
        assertEquals(java.util.List.of(), java.util.List.copyOf(failures));
        assertEquals(200, reads.get());
        assertEquals(views.getLast(), monitor.getCurrentViewId());
    }

    @Test
    void testGetCurrentViewIdWithMockView() {
        // Given: FirefliesViewMonitor with mock MembershipView (not FirefliesMembershipView)
        MembershipView<Member> mockView = mock(MembershipView.class);
        when(mockView.getMembers()).thenReturn(java.util.stream.Stream.empty());
        var monitor = new FirefliesViewMonitor(mockView);

        // When: Getting current view ID
        var result = monitor.getCurrentViewId();

        // Then: Returns null (mock view doesn't expose ID)
        assertNull(result, "Mock views should return null for getCurrentViewId()");
    }
}
