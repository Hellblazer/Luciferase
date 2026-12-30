/*
 * Copyright (c) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.lucien.balancing.fault;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.function.Consumer;

/**
 * The events of one partition, delivered in the order of its transitions with no lock of the partition's held. A
 * transition queues its event under the partition's lock, which is what orders the queue, and delivers after releasing
 * it. One thread delivers at a time: a thread that finds another delivering leaves its event to that thread and returns,
 * so a listener may wait for such a thread, or make a transition of its own, without deadlock.
 */
final class PartitionEventDelivery {

    private final Queue<PartitionChangeEvent> pending = new ArrayDeque<>();
    private boolean delivering;

    /** Queue an event; the caller holds the partition's lock. */
    synchronized void queue(PartitionChangeEvent event) {
        pending.add(event);
    }

    /**
     * Give each queued event to {@code listeners}, unless that is being done already. The caller holds no lock of the
     * partition's.
     */
    void deliver(Consumer<PartitionChangeEvent> listeners) {
        synchronized (this) {
            if (delivering) {
                return;
            }
            delivering = true;
        }
        var drained = false;
        try {
            for (var event = next(); event != null; event = next()) {
                listeners.accept(event);
            }
            drained = true;
        } finally {
            if (!drained) {
                synchronized (this) {
                    delivering = false;
                }
            }
        }
    }

    /** The next event, or null with this delivery ended. */
    private synchronized PartitionChangeEvent next() {
        var event = pending.poll();
        if (event == null) {
            delivering = false;
        }
        return event;
    }
}
