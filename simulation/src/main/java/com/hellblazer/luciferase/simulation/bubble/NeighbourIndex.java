/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.geometry.MortonCurve;
import com.hellblazer.luciferase.simulation.behavior.Perception;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A {@link BubbleSnapshot} that also finds the nearest few entities of one type without fetching everyone in range.
 * <p>
 * A schooling prey attends to its few nearest neighbours, but in a dense school hundreds are within its sensing radius,
 * and fetching those to drop most of them is the larger part of a tick. Here the entities of that type are held along the
 * Morton curve, as a linear octree at one level: the box around them is cut into {@code 2^level} cubes to a side, the
 * positions are stored cube by cube in curve order, and a table says where each cube's begin. A search takes the cubes in
 * rings around the point's own and stops when no further ring can hold a nearer one. The level gives a few entities to a
 * cube, so a dense school makes smaller cubes and not longer searches.
 * <p>
 * The entities of any other type, the few hunters, are a snapshot of their own, searched by radius.
 * <p>
 * <b>The same answers.</b> Distances are computed in single precision as {@link Perception} computes them, and a tie goes
 * to the lower id, so an answer is the one a scan of every record gives; the cubes only decide which are tested. The ring
 * bound allows for rounding, so no nearer entity is left out.
 * <p>
 * Built once for a tick from a snapshot, whose records it shares. Immutable, and safe to read from any number of threads.
 *
 * @author hal.hildebrand
 */
public final class NeighbourIndex implements Perception.NearestSource {

    /** Entities to a cube to aim for, were they spread evenly. */
    private static final int PER_CUBE  = 2;
    /** The finest level: 64 cubes to a side, a table of a megabyte. */
    private static final int MAX_LEVEL = 6;

    private final BubbleSnapshot all;
    private final EntityType     type;
    /** Cubes along each axis. */
    private final int            cubes;
    private final double         side;
    private final double         originX;
    private final double         originY;
    private final double         originZ;
    /** Slack on a ring's distance, above the rounding of a cube number and of a distance here. */
    private final double         pad;
    /** The entities of the cube with Morton code {@code m} are those from {@code start[m]} up to {@code start[m + 1]}. */
    private final int[]          start;
    /** In curve order: the positions, three floats to an entity, and the rank of each in {@link #all}. */
    private final float[]        xyz;
    private final int[]          ranks;
    /** Those of any other type, and the rank in {@link #all} of each by its rank among them. */
    private final BubbleSnapshot others;
    private final int[]          otherRanks;

    /**
     * An index over the records of {@code all} that finds the nearest of {@code type}, which is what a record's content is
     * compared with, as the behaviours do.
     */
    public NeighbourIndex(BubbleSnapshot all, EntityType type) {
        this.all = all;
        this.type = type;
        int n = all.size();
        var members = new int[n];
        var rest = new int[n];
        var restRecords = new ArrayList<EntityRecord>();
        int count = 0;
        for (int rank = 0; rank < n; rank++) {
            var record = all.atRank(rank);
            if (record.content() == type) {
                members[count++] = rank;
            } else {
                rest[rank - count] = rank;
                restRecords.add(record);
            }
        }
        // They are in id order already, and the sort of a snapshot is stable, so the ranks correspond.
        others = BubbleSnapshot.ofOwned(restRecords, all.cellSide());
        otherRanks = Arrays.copyOf(rest, n - count);

        int level = 0;
        while (level < MAX_LEVEL && (long) PER_CUBE << (3 * level) < count) {
            level++;
        }
        cubes = 1 << level;
        var box = all.entityBox();
        double span = 0d;
        if (n > 0) {
            var low = box.min();
            var high = box.max();
            originX = low.x;
            originY = low.y;
            originZ = low.z;
            span = Math.max((double) high.x - low.x, Math.max((double) high.y - low.y, (double) high.z - low.z));
        } else {
            originX = originY = originZ = 0d;
        }
        side = span > 0d ? span / cubes : 1d;
        pad = 1e-6 * (span + Math.max(Math.abs(originX), Math.max(Math.abs(originY), Math.abs(originZ))));

        start = new int[cubes * cubes * cubes + 1];
        var codes = new int[count];
        for (int i = 0; i < count; i++) {
            var p = all.atRank(members[i]).position();
            codes[i] = (int) MortonCurve.encode(cube(p.x, originX), cube(p.y, originY), cube(p.z, originZ));
            start[codes[i] + 1]++;
        }
        for (int m = 1; m < start.length; m++) {
            start[m] += start[m - 1];
        }
        var next = start.clone();
        xyz = new float[3 * count];
        ranks = new int[count];
        for (int i = 0; i < count; i++) {
            int at = next[codes[i]]++;
            var p = all.atRank(members[i]).position();
            xyz[3 * at] = p.x;
            xyz[3 * at + 1] = p.y;
            xyz[3 * at + 2] = p.z;
            ranks[at] = members[i];
        }
    }

    /** The cube number of a coordinate along one axis; a point outside the box is taken to the nearest cube. */
    private int cube(float v, double origin) {
        return (int) Math.max(0d, Math.min(cubes - 1d, Math.floor((v - origin) / side)));
    }

    @Override
    public EntityType nearestType() {
        return type;
    }

    @Override
    public List<EntityRecord> nearestAndOthers(Point3f center, String self, int k, float reach, float radius) {
        var best = new int[k];
        int count = nearest(center, self, reach, best);
        var found = others.withinRanks(center, radius);
        var both = Arrays.copyOf(best, count + found.length);
        for (int i = 0; i < found.length; i++) {
            both[count + i] = otherRanks[found[i]];
        }
        // By rank, which is by id
        Arrays.sort(both);
        var records = new ArrayList<EntityRecord>(both.length);
        for (int rank : both) {
            records.add(all.atRank(rank));
        }
        return records;
    }

    /** Fills {@code best} with the ranks of the nearest, nearest first, and returns how many there are. */
    private int nearest(Point3f c, String self, float reach, int[] best) {
        var bestSq = new float[best.length];
        int count = 0;
        float reachSq = reach * reach;
        int cx = cube(c.x, originX), cy = cube(c.y, originY), cz = cube(c.z, originZ);
        // How far the point is from the nearest face of its cube; less than zero when it is outside the box.
        double inside = Math.min(fromFace(c.x, cx, originX), Math.min(fromFace(c.y, cy, originY), fromFace(c.z, cz, originZ)));
        for (int ring = 0; ring < cubes; ring++) {
            // Nothing in this ring, or a further one, is nearer than this.
            double bound = ring == 0 ? 0d : inside + (ring - 1) * side - pad;
            if (bound > 0d && (bound >= reach || (count == best.length && bound * bound > bestSq[count - 1]))) {
                break;
            }
            int loZ = Math.max(0, cz - ring), hiZ = Math.min(cubes - 1, cz + ring);
            int loY = Math.max(0, cy - ring), hiY = Math.min(cubes - 1, cy + ring);
            for (int z = loZ; z <= hiZ; z++) {
                for (int y = loY; y <= hiY; y++) {
                    // A row on a face of the ring is taken whole, any other only at its two ends.
                    boolean face = Math.abs(z - cz) == ring || Math.abs(y - cy) == ring;
                    int step = face ? 1 : 2 * ring;
                    for (int x = cx - ring; x <= cx + ring; x += step) {
                        if (x < 0 || x >= cubes) {
                            continue;
                        }
                        int code = (int) MortonCurve.encode(x, y, z);
                        for (int i = start[code], end = start[code + 1]; i < end; i++) {
                            float dx = xyz[3 * i] - c.x;
                            float dy = xyz[3 * i + 1] - c.y;
                            float dz = xyz[3 * i + 2] - c.z;
                            float distSq = dx * dx + dy * dy + dz * dz;
                            int rank = ranks[i];
                            if (distSq >= reachSq
                                || (count == best.length && !before(distSq, rank, bestSq[count - 1], best[count - 1]))
                                || all.atRank(rank).id().equals(self)) {
                                continue;
                            }
                            int slot = count < best.length ? count++ : count - 1;
                            while (slot > 0 && before(distSq, rank, bestSq[slot - 1], best[slot - 1])) {
                                bestSq[slot] = bestSq[slot - 1];
                                best[slot] = best[slot - 1];
                                slot--;
                            }
                            bestSq[slot] = distSq;
                            best[slot] = rank;
                        }
                    }
                }
            }
        }
        return count;
    }

    private static boolean before(float distSq, int rank, float otherSq, int otherRank) {
        return distSq < otherSq || (distSq == otherSq && rank < otherRank);
    }

    private double fromFace(float v, int cube, double origin) {
        double at = v - origin - cube * side;
        return Math.min(at, side - at);
    }

    @Override
    public List<EntityRecord> within(Point3f center, float radius) {
        return all.within(center, radius);
    }

    @Override
    public List<EntityRecord> withinInIdOrder(Point3f center, float radius) {
        return all.withinInIdOrder(center, radius);
    }

    /** The answers by radius are the snapshot's. */
    @Override
    public boolean filtersByRadius() {
        return all.filtersByRadius();
    }
}
