// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import java.util.Arrays;

/**
 * The sides of a set of rings of corners, and which rings have each. A side is named by its two corners, the lower
 * first. The places of a side run from {@link #from} to {@link #to}: at each is a ring that has the side and the way it
 * goes along it, 1 from the lower corner to the higher, else -1. Sides are numbered in the order the set names them.
 */
final class Sides {

    private final long[] keys;
    private final int    count;
    private final int[]  start;
    private final int[]  ring;
    private final int[]  way;
    private final int[]  slot;
    private final int    mask;

    Sides(int[] set, int[][] rings) {
        var total = 0;
        for (var i : set) {
            total += rings[i].length;
        }
        var capacity = Integer.highestOneBit(Math.max(4, total * 2)) << 1;
        slot = new int[capacity];
        Arrays.fill(slot, -1);
        mask = capacity - 1;
        var found = new long[total];
        var many = new int[total];
        var side = new int[total];
        var sides = 0;
        var z = 0;
        for (var i : set) {
            var r = rings[i];
            for (var k = 0; k < r.length; k++) {
                var key = key(r[k], r[(k + 1) % r.length]);
                var h = hash(key);
                while (slot[h] >= 0 && found[slot[h]] != key) {
                    h = h + 1 & mask;
                }
                if (slot[h] < 0) {
                    slot[h] = sides;
                    found[sides++] = key;
                }
                many[slot[h]]++;
                side[z++] = slot[h];
            }
        }
        count = sides;
        keys = Arrays.copyOf(found, sides);
        start = new int[sides + 1];
        for (var e = 0; e < sides; e++) {
            start[e + 1] = start[e] + many[e];
        }
        ring = new int[total];
        way = new int[total];
        var fill = Arrays.copyOf(start, sides);
        z = 0;
        for (var i : set) {
            var r = rings[i];
            for (var k = 0; k < r.length; k++) {
                var e = side[z++];
                ring[fill[e]] = i;
                way[fill[e]++] = r[k] < r[(k + 1) % r.length] ? 1 : -1;
            }
        }
    }

    static long key(int a, int b) {
        return (long) Math.min(a, b) << 32 | Math.max(a, b);
    }

    static int low(long key) {
        return (int) (key >>> 32);
    }

    static int high(long key) {
        return (int) key;
    }

    private int hash(long key) {
        return (int) (key * 0x9E3779B97F4A7C15L >>> 32) & mask;
    }

    int count() {
        return count;
    }

    long keyOf(int side) {
        return keys[side];
    }

    /** The side with this key, or -1. */
    int find(long key) {
        var h = hash(key);
        while (slot[h] >= 0) {
            if (keys[slot[h]] == key) {
                return slot[h];
            }
            h = h + 1 & mask;
        }
        return -1;
    }

    int many(int side) {
        return start[side + 1] - start[side];
    }

    int from(int side) {
        return start[side];
    }

    int to(int side) {
        return start[side + 1];
    }

    int ring(int place) {
        return ring[place];
    }

    int way(int place) {
        return way[place];
    }
}
