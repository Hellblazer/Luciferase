/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.internal;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.function.IntConsumer;

/**
 * Throughput of single inserts, updates and removes made straight to an index that no forest holds, on one thread and on
 * four that share it: what the write gate costs a user without a forest. It uses nothing but the public API of an index,
 * so that the same class runs against the classes of two builds; {@link #main} is the entry for that.
 */
class WriteGateCostTest {

    private static final int  ENTITIES = 100_000;
    private static final int  WARMUPS  = 3;
    private static final int  ROUNDS   = 5;
    private static final byte LEVEL    = 10;

    @Test
    @Tag("performance")
    void printsThroughputOfSingleWrites() throws InterruptedException {
        main(new String[0]);
    }

    public static void main(String[] args) throws InterruptedException {
        for (var threads : new int[] { 1, 4 }) {
            var rates = new double[3][ROUNDS];
            for (var round = -WARMUPS; round < ROUNDS; round++) {
                var measured = round(threads, round);
                if (round >= 0) {
                    for (var phase = 0; phase < 3; phase++) {
                        rates[phase][round] = measured[phase];
                    }
                }
            }
            var names = new String[] { "insert", "update", "remove" };
            for (var phase = 0; phase < 3; phase++) {
                java.util.Arrays.sort(rates[phase]);
                System.out.printf("threads=%d %s median ops/s=%.0f%n", threads, names[phase], rates[phase][ROUNDS / 2]);
            }
        }
    }

    private static double[] round(int threads, int seed) throws InterruptedException {
        var index = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var random = new Random(seed);
        var ids = new ArrayList<LongEntityID>(ENTITIES);
        var first = points(random);
        var second = points(random);
        for (var i = 0; i < ENTITIES; i++) {
            ids.add(new LongEntityID(i));
        }
        var rates = new double[3];
        rates[0] = rate(threads, i -> index.insert(ids.get(i), first.get(i), LEVEL, "c"));
        rates[1] = rate(threads, i -> index.updateEntity(ids.get(i), second.get(i), LEVEL));
        rates[2] = rate(threads, i -> index.removeEntity(ids.get(i)));
        if (index.entityCount() != 0) {
            throw new AssertionError("left " + index.entityCount());
        }
        return rates;
    }

    private static List<Point3f> points(Random random) {
        var points = new ArrayList<Point3f>(ENTITIES);
        for (var i = 0; i < ENTITIES; i++) {
            points.add(new Point3f(random.nextFloat() * 100_000, random.nextFloat() * 100_000,
                                   random.nextFloat() * 100_000));
        }
        return points;
    }

    private static double rate(int threads, IntConsumer write) throws InterruptedException {
        var start = new CountDownLatch(1);
        var workers = new ArrayList<Thread>();
        for (var t = 0; t < threads; t++) {
            var from = t;
            var worker = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                for (var i = from; i < ENTITIES; i += threads) {
                    write.accept(i);
                }
            });
            workers.add(worker);
            worker.start();
        }
        var began = System.nanoTime();
        start.countDown();
        for (var worker : workers) {
            worker.join();
        }
        return ENTITIES / ((System.nanoTime() - began) / 1e9);
    }
}
