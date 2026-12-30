/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.entity.StringEntityID;
import com.hellblazer.luciferase.simulation.entity.StringEntityIDGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A move leaves the store's spatial index as it was, and the next search files whatever moved before it answers. These
 * tests hold the store to both halves: no index work for moves nobody searches for, and no search that answers from an
 * old position.
 */
@Timeout(60)
class BubbleEntityStoreLazyIndexTest {

    private static final byte LEVEL = 10;

    /** An index that counts what it is asked to write, and can be told to refuse. */
    private static final class CountingIndex extends Tetree<StringEntityID, BubbleEntityStore.BubbleEntityData> {
        private int inserts;
        private int removes;
        private volatile boolean refuse;

        CountingIndex() {
            super(new StringEntityIDGenerator(), 10, LEVEL);
        }

        @Override
        public void insert(StringEntityID id, Point3f position, byte level, BubbleEntityStore.BubbleEntityData content) {
            if (refuse) {
                throw new IllegalStateException("index refuses insert of " + id);
            }
            inserts++;
            super.insert(id, position, level, content);
        }

        @Override
        public boolean removeEntity(StringEntityID id) {
            removes++;
            return super.removeEntity(id);
        }
    }

    private static BubbleEntityStore store(CountingIndex index) {
        return new BubbleEntityStore(LEVEL, new RealTimeController(UUID.randomUUID(), "lazy-index", 100), index);
    }

    private static List<String> ids(List<BubbleEntityStore.BubbleEntityRecord> records) {
        return records.stream().map(BubbleEntityStore.BubbleEntityRecord::id).sorted().toList();
    }

    @Test
    void movesDoNotTouchTheIndexUntilASearchFilesEachMovedEntityOnce() {
        var index = new CountingIndex();
        var store = store(index);
        for (int i = 0; i < 5; i++) {
            store.addEntity("e" + i, new Point3f(100f + i, 100f, 100f), "c");
        }
        assertEquals(5, index.inserts);

        for (int move = 1; move <= 10; move++) {
            for (int i = 0; i < 3; i++) {
                store.updateEntityPosition("e" + i, new Point3f(100f + i, 100f + 50f * move, 100f));
            }
        }
        assertEquals(5, index.inserts, "a move files nothing");
        assertEquals(0, index.removes);
        assertEquals(5, store.entityCount());
        for (var r : store.getAllEntityRecords()) {
            assertEquals(r.id().compareTo("e3") < 0 ? 600f : 100f, r.position().y, "a read by id sees the move: " + r.id());
        }

        assertEquals(List.of("e0", "e1", "e2"), ids(store.queryRange(new Point3f(101f, 600f, 100f), 10f)));
        assertEquals(8, index.inserts, "thirty moves of three entities are three index entries");
        assertEquals(3, index.removes);
        assertEquals(List.of("e3", "e4"), ids(store.queryRange(new Point3f(101f, 100f, 100f), 10f)));
        assertEquals(3, store.kNearestNeighbors(new Point3f(101f, 600f, 100f), 3).size());
        assertEquals(8, index.inserts, "nothing moved since");
    }

    @Test
    void rememberingWithoutMovingFilesNothing() {
        var index = new CountingIndex();
        var store = store(index);
        store.addEntity("e", new Point3f(100f, 100f, 100f), "c");
        var memory = BehaviourMemory.NONE.withEnergy(7);

        store.remember("e", memory);

        assertEquals(memory, store.queryRange(new Point3f(100f, 100f, 100f), 5f).get(0).memory(), "a search returns it");
        assertEquals(1, index.inserts);
    }

    /** Adds, moves, removes, takes and searches in a random order, against a map that is searched by brute force. */
    @Test
    void everySearchAnswersFromTheCurrentPositions() {
        var random = new Random(7L);
        var store = store(new CountingIndex());
        Map<String, Point3f> expected = new TreeMap<>();
        int searches = 0;
        for (int step = 0; step < 4000; step++) {
            var id = "e" + random.nextInt(80);
            var p = new Point3f(random.nextFloat() * 1000f, random.nextFloat() * 1000f, random.nextFloat() * 1000f);
            switch (random.nextInt(10)) {
                case 0 -> {
                    store.addEntity(id, p, "c");
                    expected.put(id, p);
                }
                case 1 -> {
                    store.removeEntity(id);
                    expected.remove(id);
                }
                case 2 -> {
                    var taken = store.takeRecord(id);
                    var held = expected.remove(id);
                    assertEquals(held, taken == null ? null : taken.position(), "the record leaves with its last position");
                }
                case 3 -> {
                    searches++;
                    float radius = 50f + random.nextFloat() * 400f;
                    var inside = new TreeSet<String>();
                    expected.forEach((e, at) -> {
                        if (at.distanceSquared(p) <= radius * radius) {
                            inside.add(e);
                        }
                    });
                    assertEquals(new ArrayList<>(inside), ids(store.queryRange(p, radius)), "step " + step);
                }
                case 4 -> {
                    // The k nearest search of the index is its own; the store owes it current positions
                    for (var r : store.kNearestNeighbors(p, 5)) {
                        assertEquals(expected.get(r.id()), r.position(), "step " + step);
                    }
                    var nearest = expected.entrySet().stream()
                                          .min(Comparator.comparingDouble(e -> e.getValue().distanceSquared(p)));
                    nearest.ifPresent(n -> assertEquals(n.getValue(), store.kNearestNeighbors(n.getValue(), 1).get(0).position()));
                }
                default -> {
                    store.updateEntityPosition(id, p);
                    expected.computeIfPresent(id, (e, old) -> p);
                }
            }
            assertEquals(expected.size(), store.entityCount());
        }
        assertTrue(searches > 200, "the run searches: " + searches);
    }

    /**
     * The store defers only moves its index has no reason to refuse. Should one be refused all the same, no search
     * leaves the entity out without a word: each throws until the index takes it.
     */
    @Test
    void aSearchThatCannotFileAMovedEntityThrowsAndTheNextTriesAgain() {
        var index = new CountingIndex();
        var store = store(index);
        store.addEntity("e", new Point3f(100f, 100f, 100f), "c");
        store.updateEntityPosition("e", new Point3f(500f, 100f, 100f));
        index.refuse = true;

        assertThrows(IllegalStateException.class, () -> store.queryRange(new Point3f(500f, 100f, 100f), 5f));
        assertThrows(IllegalStateException.class, () -> store.kNearestNeighbors(new Point3f(500f, 100f, 100f), 1));
        assertEquals(new Point3f(500f, 100f, 100f), store.getAllEntityRecords().get(0).position());

        index.refuse = false;
        assertEquals(List.of("e"), ids(store.queryRange(new Point3f(500f, 100f, 100f), 5f)));
    }

    /** One thread moves an entity back and forth while others search a sphere that holds both places. */
    @Test
    void aSearchDuringMovesNeverMissesTheEntity() throws Exception {
        var store = store(new CountingIndex());
        var here = new Point3f(100f, 100f, 100f);
        var there = new Point3f(300f, 100f, 100f);
        store.addEntity("e", here, "c");
        var failure = new AtomicReference<Throwable>();
        var found = new AtomicInteger();
        var readers = new ArrayList<Thread>();
        for (int i = 0; i < 3; i++) {
            readers.add(new Thread(() -> {
                try {
                    for (int n = 0; n < 2000; n++) {
                        var hits = store.queryRange(new Point3f(200f, 100f, 100f), 150f);
                        assertEquals(1, hits.size(), "search " + n);
                        found.incrementAndGet();
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }, "reader-" + i));
        }
        readers.forEach(Thread::start);
        for (int n = 0; readers.stream().anyMatch(Thread::isAlive); n++) {
            store.updateEntityPosition("e", n % 2 == 0 ? there : here);
        }
        for (var reader : readers) {
            reader.join();
        }
        assertNull(failure.get(), () -> "a reader failed: " + failure.get());
        assertEquals(6000, found.get());
    }
}
