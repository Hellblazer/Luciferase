// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.animals.local;

import com.hellblazer.primeMover.annotations.Entity;
import com.hellblazer.primeMover.api.Event;
import com.hellblazer.primeMover.api.Kronos;
import com.hellblazer.primeMover.api.SimulationException;
import com.hellblazer.primeMover.controllers.SimulationController;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Local D8 admission and resolution. Prime-Mover owns the queue. The key index holds cancellation
 * handles and snapshot data. Between runs the caller can submit external inputs for later instants.
 * During a run only the resolver may change the schedule.
 */
public final class Agenda<T> implements AutoCloseable {
    public record Key(long origin, int purpose, long occurrence) {}

    public record Item<T>(long time, int phase, long target, Key key, T payload) {
        public Item {
            Objects.requireNonNull(key);
            // SimulationController's end time is exclusive.
            if (time < 1 || time == Long.MAX_VALUE) {
                throw new IllegalArgumentException("Unreachable event time " + time);
            }
        }
    }

    @Entity
    public static class Target {
        private final Consumer<Key> admit;
        private int outstanding;

        Target(Consumer<Key> admit) {
            this.admit = admit;
        }

        public void wake(Key key) {
            admit.accept(key);
        }
    }

    private final class Entry {
        final Item<T> item;
        Event handle; // absent until Prime-Mover processes a submitted input

        Entry(Item<T> item) {
            this.item = item;
        }

        void schedule() {
            if (entries.get(item.key()) != this) {
                return; // cancelled before the controller took the submission
            }
            var target = targets.computeIfAbsent(item.target(), id -> new Target(Agenda.this::admit));
            handle = Kronos.eventOf(item.time() - Kronos.currentTime(), () -> target.wake(item.key()));
            target.outstanding++;
        }

        void remove() {
            entries.remove(item.key());
            if (handle != null && --targets.get(item.target()).outstanding == 0) {
                targets.remove(item.target());
            }
        }
    }

    private final SimulationController controller = new SimulationController();
    private final Consumer<List<Item<T>>> resolve;
    private final Comparator<Item<T>> order;
    private final Map<Key, Entry> entries = new HashMap<>();
    private final Map<Long, Target> targets = new HashMap<>();
    private final List<Item<T>> admitted = new ArrayList<>();
    private long now;
    private int peak;
    private boolean running;
    private boolean closed;

    public Agenda(long seed, long start, Consumer<List<Item<T>>> resolve) {
        this(seed,start,resolve,Item::key);
    }

    Agenda(long seed, long start, Consumer<List<Item<T>>> resolve, Function<Item<T>,Key> logical) {
        this.resolve = Objects.requireNonNull(resolve);
        controller.setStartTime(start);
        now = start;
        order = Comparator.comparingLong(Item<T>::time)
                          .thenComparingInt(Item::phase)
                          .thenComparingLong(Item::target)
                          .thenComparingLong(item -> tie(seed, logical.apply(item)))
                          .thenComparingLong(item -> logical.apply(item).origin())
                          .thenComparingInt(item -> logical.apply(item).purpose())
                          .thenComparingLong(item -> logical.apply(item).occurrence())
                          .thenComparingLong(item -> item.key().origin())
                          .thenComparingInt(item -> item.key().purpose())
                          .thenComparingLong(item -> item.key().occurrence());
    }

    public synchronized void post(Item<T> item) {
        requireAccess();
        var entry = reserve(item);
        controller.run(entry::schedule);
    }

    /** The submission runs at the completed horizon, before any future wake. */
    public synchronized void submit(Item<T> item) {
        requireIdle();
        controller.submit(reserve(item)::schedule);
    }

    private Entry reserve(Item<T> item) {
        if (item.time() <= now) {
            throw new IllegalArgumentException("Event must be later than " + now);
        }
        var entry = new Entry(item);
        if (entries.putIfAbsent(item.key(), entry) != null) {
            throw new IllegalArgumentException("Duplicate pending key " + item.key());
        }
        peak = Math.max(peak, entries.size());
        return entry;
    }

    public synchronized boolean cancel(Key key) {
        requireAccess();
        var entry = entries.get(key);
        if (entry == null || entry.handle != null && !entry.handle.cancel()) {
            return false;
        }
        entry.remove();
        return true;
    }

    /** Advance across idle intervals too. A failed run cannot resume at a partially resolved instant. */
    public void runThrough(long inclusive) throws SimulationException {
        synchronized (this) {
            requireIdle();
            if (inclusive < now || inclusive == Long.MAX_VALUE) {
                throw new IllegalArgumentException("Unreachable horizon " + inclusive);
            }
            controller.setEndTime(inclusive + 1);
            running = true;
        }
        boolean complete = false;
        try {
            controller.eventLoop();
            controller.setCurrentTime(inclusive);
            now = inclusive;
            complete = true;
        } finally {
            synchronized (this) {
                running = false;
                if (!complete) {
                    close();
                }
            }
        }
    }

    private void admit(Key key) {
        var entry = entries.get(key);
        entry.remove();
        now = Kronos.currentTime();
        if (admitted.isEmpty()) {
            // Wakes for this instant are already queued. FIFO puts this call behind every one of them.
            Kronos.run(this::resolveBatch);
        }
        admitted.add(entry.item);
    }

    private void resolveBatch() {
        admitted.sort(order);
        var batch = List.copyOf(admitted);
        admitted.clear();
        resolve.accept(batch);
    }

    public synchronized List<Item<T>> pending() {
        requireAccess();
        return entries.values().stream().map(entry -> entry.item).sorted(order).toList();
    }

    public synchronized long now() {
        requireAccess();
        return now;
    }

    synchronized void restorePeak(int savedPeak) {
        requireIdle();
        if (savedPeak<entries.size()) throw new IllegalArgumentException("Peak below pending count");
        peak = savedPeak;
    }

    public synchronized int peak() {
        requireAccess();
        return peak;
    }

    private void requireAccess() {
        if (!controller.isCalledFromEvent()) {
            requireIdle();
        }
    }

    private void requireIdle() {
        if (running || closed) {
            throw new IllegalStateException(running ? "Agenda running" : "Agenda closed");
        }
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        requireIdle();
        closed = true;
        try {
            controller.close();
        } catch (Exception e) {
            throw new IllegalStateException("Closing Prime-Mover", e);
        }
    }

    private static long tie(long seed, Key key) {
        return mix(mix(mix(seed ^ key.origin()) ^ key.purpose()) ^ key.occurrence());
    }

    // SplitMix64 finalizer. Derive each draw independently of arrival order.
    private static long mix(long x) {
        x = (x ^ (x >>> 30)) * 0xbf58476d1ce4e5b9L;
        x = (x ^ (x >>> 27)) * 0x94d049bb133111ebL;
        return x ^ (x >>> 31);
    }
}
