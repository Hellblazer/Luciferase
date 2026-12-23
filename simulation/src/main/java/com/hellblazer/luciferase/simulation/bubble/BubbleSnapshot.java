/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.simulation.behavior.Perception;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.ghost.EntityBox;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A bubble's records frozen at the start of a tick, with a uniform grid index over their positions (RDR-024 step
 * 1d, Luciferase-rfxk9.4).
 * <p>
 * <b>Frozen.</b> The snapshot holds its own copies of every record, so nothing the bubble does afterwards (a move,
 * an owner change, a split) changes what it answers. Every entity of a tick senses the same snapshot, whichever
 * entity is visited first, and a result is therefore the same in any visiting order. The records a query returns
 * are the snapshot's own, shared and read-only: a caller does not modify their positions or velocities.
 * <p>
 * <b>Grid index.</b> Space is cut into cubes of side {@link #cellSide()}, anchored at the lowest corner of the
 * records, and each record sits in the cube that holds its position. A range query visits the cubes its sphere
 * can touch and tests each record in them against the sphere. With a cell side no smaller than the query radius that
 * is 3 cubes along an axis, 27 in all, and 4 along an axis (64 in all) when the sphere's slack (below) reaches
 * over a face. The index bounds the work to the records near the query point, and nothing more: a query whose sphere
 * covers a large part of the snapshot still tests those records, and a query that does so costs what the scan it
 * replaces costs. Whether the demo's queries are that kind was measured only in part
 * ({@code PredatorPreyGridTickMeasurementTest} and the ablation of its review). With one cube for the whole leaf in
 * place of the grid, the sense time was the same at 5,000 and 10,000 uniform entities in the world of edge 256
 * (grid against one cube: 27.2 against 27.0 ms, and 123.5 against 123.2 ms), and a prey query there returns about half of its leaf. At edge
 * 512 the whole tick was 13.9 against 17.4 ms, 41.9 against 42.9 ms and 142 against 136 ms at 5,000, 10,000 and
 * 19,000 entities (grid against one cube, one run each). 1,120 entities was never ablated. So the grid was not shown to
 * be the reason the tick got faster (all of these figures are from before Luciferase-ewa3t removed the per-query id sort); it is here for a leaf whose queries cover a small part of it, which these runs
 * did not isolate, and it costs one pass over the records when the snapshot is built.
 * <p>
 * <b>Cell side.</b> The side asked for is the run's largest sensing radius, R_max. It is raised to
 * {@link #MIN_CELL_SIDE} when it is smaller (R_max is zero when every behaviour senses its own bubble only, and a
 * grid needs a positive side), and further when the records are so far apart that a smaller side would need 2^21
 * cubes along one axis. A query of any radius answers correctly with any cell side; the side only decides how
 * many cubes it visits. When the cubes a query would visit outnumber the records, it tests the records directly.
 * <p>
 * <b>Distance.</b> A record is in the answer when its squared distance from the query point, computed in single
 * precision as {@link Perception} computes it, is at most the squared radius. The grid only decides which records
 * are tested; its range is widened by a few units in the last place, so no record that passes the test falls
 * outside the cubes visited, a radius that ends exactly on a cube face included.
 * <p>
 * <b>Positions and velocities</b> must be finite: a record with a NaN or infinite coordinate in its position or its
 * velocity is refused when the snapshot is built, with an {@link IllegalArgumentException} that names the entity
 * id. (The bubble's store does not check them on entry, so a bad position would otherwise reach the cube numbers.)
 * This stays fail-loud on purpose, behind the demo's guard on what its apply phase writes: the guard keeps one
 * bad value from stopping the run, and a bad value that gets past it, written by another path, is stopped here, at
 * the start of the next tick and before any entity senses it, instead of spreading through the neighbours' sums.
 * <p>
 * <b>Rank.</b> When the snapshot is built it orders its records by id once, with the comparison {@link String#compareTo}
 * on {@link EntityRecord#id()} that {@link Perception} used to apply to every query result, and gives each record an
 * int rank, its place in that order (records with equal ids keep the order they were given in). The cubes hold ranks,
 * not records, so a query marks the rank of each hit in a set of bits, one bit per record, and reads the records out by
 * sweeping the set from the lowest bit up: a result is in id order without one string compare and without a sort.
 * {@link #within(Point3f, float)} and {@link #withinRanks} return in rank order, and
 * {@link #atRank(int)} reads a record by rank.
 * <p>
 * <b>Positions tested.</b> The distance test reads the positions from one array, three floats to a record in rank order,
 * filled when the snapshot is built, so a query does not follow a record to its point for every record it tests.
 * <b>A record's point must not be changed after the snapshot is built.</b> The point is a mutable object that
 * {@link #records()}, {@link #atRank(int)} and every query hand out. If it is changed, queries still answer from the
 * positions as they were, while whoever reads {@code position()} on the record sees the new one.
 * <p>
 * <b>Entity box.</b> The snapshot holds the tight axis-aligned box around its records' positions
 * ({@link #entityBox()}), found in the same pass that checks the positions, so it costs nothing extra to ask for.
 * <p>
 * Immutable, and safe to read from any number of threads.
 *
 * @author hal.hildebrand
 */
public final class BubbleSnapshot implements Perception.Source {

    /**
     * The smallest cell side, in world units, used when the requested side is smaller (including zero, which is
     * R_max when no behaviour senses beyond its own bubble). One unit is the scale entities are placed at; with
     * cubes this small a query of any real radius finds more cubes than records and tests the records directly,
     * which is what the store did before the index.
     */
    public static final float MIN_CELL_SIDE = 1.0f;

    /** Cubes along one axis are numbered in 21 bits, so three numbers pack into one long. */
    private static final int AXIS_BITS = 21;
    private static final long AXIS_LIMIT = 1L << AXIS_BITS;
    private static final long AXIS_MASK = AXIS_LIMIT - 1L;

    private final UUID ownerId;
    private final List<EntityRecord> records;
    private final EntityBox entityBox;
    private final float sensingReach;
    private final float cellSide;
    private final double originX;
    private final double originY;
    private final double originZ;
    private final int cellsX;
    private final int cellsY;
    private final int cellsZ;
    private final Map<Long, Cell> cells;
    /** The records in id order: {@code byRank[r]} is the record of rank {@code r}. */
    private final EntityRecord[] byRank;
    /** The positions by rank: x, y, z of the record of rank {@code r} at {@code 3r}, {@code 3r + 1}, {@code 3r + 2}. */
    private final float[] xyz;

    /** The ranks of the records in one cube, ascending. */
    private static final class Cell {
        int[] ranks = new int[4];
        int count;

        void add(int rank) {
            if (count == ranks.length) {
                ranks = Arrays.copyOf(ranks, count * 2);
            }
            ranks[count++] = rank;
        }
    }

    /**
     * What one query found: the set of the ranks of its hits ({@code marks}, bit {@code r % 64} of word {@code r / 64}
     * for rank {@code r}), the number of hits, and the number of records the query tested. Made for each query, so a
     * snapshot is safe to query from any number of threads.
     */
    private record Gathered(long[] marks, int count, int tested) {}

    private static final Gathered NOTHING = new Gathered(new long[0], 0, 0);

    private BubbleSnapshot(UUID ownerId, List<EntityRecord> records, float requestedCellSide) {
        this.ownerId = ownerId;
        this.records = Collections.unmodifiableList(records);
        double lowX = Double.POSITIVE_INFINITY, lowY = Double.POSITIVE_INFINITY, lowZ = Double.POSITIVE_INFINITY;
        double highX = Double.NEGATIVE_INFINITY, highY = Double.NEGATIVE_INFINITY, highZ = Double.NEGATIVE_INFINITY;
        float reach = 0f;
        for (var r : records) {
            var p = r.position();
            if (!Float.isFinite(p.x) || !Float.isFinite(p.y) || !Float.isFinite(p.z)) {
                throw new IllegalArgumentException("Entity " + r.id() + " has a position that is not finite: " + p);
            }
            var v = r.velocity();
            if (!Float.isFinite(v.x) || !Float.isFinite(v.y) || !Float.isFinite(v.z)) {
                throw new IllegalArgumentException("Entity " + r.id() + " has a velocity that is not finite: " + v);
            }
            lowX = Math.min(lowX, p.x);
            lowY = Math.min(lowY, p.y);
            lowZ = Math.min(lowZ, p.z);
            highX = Math.max(highX, p.x);
            highY = Math.max(highY, p.y);
            highZ = Math.max(highZ, p.z);
            reach = Math.max(reach, r.sensingRadius());
        }
        this.sensingReach = reach;
        this.byRank = recordsInIdOrder(records);
        this.xyz = new float[byRank.length * 3];
        for (int rank = 0; rank < byRank.length; rank++) {
            var p = byRank[rank].position();
            xyz[3 * rank] = p.x;
            xyz[3 * rank + 1] = p.y;
            xyz[3 * rank + 2] = p.z;
        }
        this.entityBox = records.isEmpty() ? EntityBox.EMPTY
                                           : EntityBox.of(new Point3f((float) lowX, (float) lowY, (float) lowZ),
                                                          new Point3f((float) highX, (float) highY, (float) highZ));
        double side = Math.max(requestedCellSide, MIN_CELL_SIDE);
        if (records.isEmpty()) {
            this.cellSide = (float) side;
            originX = originY = originZ = 0d;
            cellsX = cellsY = cellsZ = 0;
            cells = Map.of();
            return;
        }
        double span = Math.max(highX - lowX, Math.max(highY - lowY, highZ - lowZ));
        while (span / side >= AXIS_LIMIT - 1) {
            side *= 2d;
        }
        this.cellSide = (float) side;
        // The cell numbers are computed in double from the float side, so a cube's faces are the same numbers
        // when a record is placed and when a query is ranged.
        double s = this.cellSide;
        originX = lowX;
        originY = lowY;
        originZ = lowZ;
        cellsX = (int) Math.floor((highX - lowX) / s) + 1;
        cellsY = (int) Math.floor((highY - lowY) / s) + 1;
        cellsZ = (int) Math.floor((highZ - lowZ) / s) + 1;
        cells = new HashMap<>(Math.max(16, records.size() * 2));
        // Records are visited in rank order, so each cube's ranks come out ascending.
        for (int rank = 0; rank < byRank.length; rank++) {
            var p = byRank[rank].position();
            cells.computeIfAbsent(key(cell(p.x, originX), cell(p.y, originY), cell(p.z, originZ)), k -> new Cell())
                 .add(rank);
        }
    }

    /** The records sorted by id: a stable sort, so records with equal ids keep the order they were given in. */
    private static EntityRecord[] recordsInIdOrder(List<EntityRecord> records) {
        var sorted = records.toArray(new EntityRecord[0]);
        Arrays.sort(sorted, Comparator.comparing(EntityRecord::id));
        return sorted;
    }

    /**
     * A snapshot of {@code records}, copied: a later change to the given records or their vectors does not reach it.
     * The order of {@code records} is kept in {@link #records()}.
     *
     * @param requestedCellSide the cell side to ask for, normally R_max; zero or more (NaN and negative are refused)
     */
    public static BubbleSnapshot of(List<EntityRecord> records, float requestedCellSide) {
        checkSide(requestedCellSide);
        var copies = new ArrayList<EntityRecord>(records.size());
        for (var r : records) {
            copies.add(new EntityRecord(r.id(), new Point3f(r.position()), r.content(), r.addedBucket(),
                                        new Vector3f(r.velocity()), r.type(), r.sensingRadius(), r.memory()));
        }
        return new BubbleSnapshot(null, copies, requestedCellSide);
    }

    /**
     * As {@link #of}, without the copy: the snapshot takes the list and its records over, and the caller keeps
     * neither and modifies none of them afterwards. For records a bubble has just returned, which are copies
     * nothing else holds ({@link EnhancedBubble#getAllEntityRecords()}).
     */
    public static BubbleSnapshot ofOwned(List<EntityRecord> records, float requestedCellSide) {
        checkSide(requestedCellSide);
        return new BubbleSnapshot(null, records, requestedCellSide);
    }

    /**
     * As {@link #ofOwned}, for the records of the bubble {@code bubbleId}: the snapshot remembers the id
     * ({@link #ownerId()}), and {@link EnhancedBubble#recordSnapshot} accepts only a snapshot taken from that bubble.
     * The demo's tick takes its snapshots this way.
     */
    public static BubbleSnapshot forBubble(UUID bubbleId, List<EntityRecord> records, float requestedCellSide) {
        if (bubbleId == null) {
            throw new IllegalArgumentException("bubbleId cannot be null");
        }
        checkSide(requestedCellSide);
        return new BubbleSnapshot(bubbleId, records, requestedCellSide);
    }

    private static void checkSide(float side) {
        if (!(side >= 0f) || Float.isInfinite(side)) {
            throw new IllegalArgumentException("cell side must be zero or a positive finite number, got " + side);
        }
    }

    /**
     * The id of the bubble this snapshot was taken from, or {@code null} for one made with {@link #of} or
     * {@link #ofOwned} from a bare list of records, which {@link EnhancedBubble#recordSnapshot} refuses.
     */
    public UUID ownerId() {
        return ownerId;
    }

    /**
     * The frozen records, in the order given when the snapshot was made (not rank order). The list is unmodifiable. The
     * records' points and velocities are not, and a caller must not change them: queries read a copy of the positions
     * taken when the snapshot was built, so a record whose point is moved afterwards is still found where it was.
     */
    public List<EntityRecord> records() {
        return records;
    }

    /**
     * The tight axis-aligned box around the frozen positions, in Cartesian coordinates: each face touches some
     * position, and no position is outside. {@link EntityBox#EMPTY} when there are no records. Never null.
     */
    public EntityBox entityBox() {
        return entityBox;
    }

    /**
     * R of this snapshot (RDR-024): the largest sensing radius of the frozen records, found in the same pass as
     * {@link #entityBox()}; 0 when there are no records.
     */
    public float sensingReach() {
        return sensingReach;
    }

    /** The number of frozen records. */
    public int size() {
        return records.size();
    }

    /** The side of the index's cubes: the side asked for, raised to {@link #MIN_CELL_SIDE} or to fit; see the class comment. */
    public float cellSide() {
        return cellSide;
    }

    /**
     * The record of rank {@code rank}: the {@code rank}th record in id order. The record is the snapshot's own and a
     * caller must not change its point or velocity: queries read a copy of the positions taken when the snapshot was
     * built, so a record whose point is moved afterwards is still found where it was.
     *
     * @throws IndexOutOfBoundsException if {@code rank} is negative or at least {@link #size()}
     */
    public EntityRecord atRank(int rank) {
        return byRank[rank];
    }

    /** The records within {@code radius} of {@code center}, in id order (ascending rank). */
    @Override
    public List<EntityRecord> within(Point3f center, float radius) {
        var g = gather(center, radius);
        var found = new ArrayList<EntityRecord>(g.count());
        addInRankOrder(g, found);
        return found;
    }

    /** Every record returned has passed the distance test of the class comment, which is {@link Perception}'s. */
    @Override
    public boolean filtersByRadius() {
        return true;
    }

    /** The result of {@link #within(Point3f, float)} is already in id order, so no sort is needed. */
    @Override
    public List<EntityRecord> withinInIdOrder(Point3f center, float radius) {
        return within(center, radius);
    }

    /**
     * Adds to {@code into}, in id order, the records within {@code radius} of {@code center}, and returns how many
     * records were tested against the sphere: the number the index visited, which is the whole snapshot when the
     * cubes the sphere touches outnumber the records.
     */
    public int within(Point3f center, float radius, List<EntityRecord> into) {
        var g = gather(center, radius);
        addInRankOrder(g, into);
        return g.tested();
    }

    /**
     * The ranks of the records within {@code radius} of {@code center}, ascending: in id order. A new array of exactly
     * the length of the answer.
     */
    public int[] withinRanks(Point3f center, float radius) {
        var g = gather(center, radius);
        var ranks = new int[g.count()];
        var marks = g.marks();
        int n = 0;
        for (int w = 0; w < marks.length; w++) {
            for (long bits = marks[w]; bits != 0; bits &= bits - 1) {
                ranks[n++] = (w << 6) + Long.numberOfTrailingZeros(bits);
            }
        }
        return ranks;
    }

    /** Adds the records of the marked ranks to {@code into}, lowest rank first. */
    private void addInRankOrder(Gathered g, List<EntityRecord> into) {
        var marks = g.marks();
        for (int w = 0; w < marks.length; w++) {
            for (long bits = marks[w]; bits != 0; bits &= bits - 1) {
                into.add(byRank[(w << 6) + Long.numberOfTrailingZeros(bits)]);
            }
        }
    }

    private Gathered gather(Point3f center, float radius) {
        if (records.isEmpty() || !(radius >= 0f)) {
            return NOTHING;
        }
        float limit = radius * radius;
        long loX = lo(center.x, radius, originX, cellsX), hiX = hi(center.x, radius, originX, cellsX);
        long loY = lo(center.y, radius, originY, cellsY), hiY = hi(center.y, radius, originY, cellsY);
        long loZ = lo(center.z, radius, originZ, cellsZ), hiZ = hi(center.z, radius, originZ, cellsZ);
        if (loX > hiX || loY > hiY || loZ > hiZ) {
            return NOTHING;
        }
        var marks = new long[(byRank.length + 63) >>> 6];
        int count = 0;
        long touched = (hiX - loX + 1) * (hiY - loY + 1) * (hiZ - loZ + 1);
        if (touched > cells.size()) {
            // More cubes than occupied ones: asking each is dearer than testing every record.
            for (int rank = 0; rank < byRank.length; rank++) {
                if (distanceSquared(rank, center) <= limit) {
                    marks[rank >>> 6] |= 1L << rank;
                    count++;
                }
            }
            return new Gathered(marks, count, byRank.length);
        }
        int tested = 0;
        for (long x = loX; x <= hiX; x++) {
            for (long y = loY; y <= hiY; y++) {
                for (long z = loZ; z <= hiZ; z++) {
                    var inCell = cells.get(key((int) x, (int) y, (int) z));
                    if (inCell == null) {
                        continue;
                    }
                    for (int i = 0; i < inCell.count; i++) {
                        int rank = inCell.ranks[i];
                        tested++;
                        if (distanceSquared(rank, center) <= limit) {
                            marks[rank >>> 6] |= 1L << rank;
                            count++;
                        }
                    }
                }
            }
        }
        // The cubes were visited in cube order, not rank order; the set of marks has no order to undo.
        return new Gathered(marks, count, tested);
    }

    /** The cube number of coordinate {@code v} along one axis; non-negative for any record, which is not below the origin. */
    private int cell(float v, double origin) {
        return (int) Math.floor((v - origin) / cellSide);
    }

    /** The lowest cube number a sphere around {@code c} can touch, clamped to the occupied range. */
    private long lo(float c, float radius, double origin, int cellCount) {
        return Math.max(0L, (long) Math.floor((c - (double) radius - pad(c, radius) - origin) / cellSide));
    }

    /** The highest cube number a sphere around {@code c} can touch, clamped to the occupied range. */
    private long hi(float c, float radius, double origin, int cellCount) {
        return Math.min(cellCount - 1L, (long) Math.floor((c + (double) radius + pad(c, radius) - origin) / cellSide));
    }

    /**
     * Slack on the range of cubes, in world units: more than the single-precision error of the distance test at
     * this coordinate and radius, so no record that passes the test is left outside the cubes visited.
     */
    private static double pad(float c, float radius) {
        return radius * 1e-5 + 4.0 * Math.ulp(Math.abs(c) + radius);
    }

    private static long key(int x, int y, int z) {
        return (x & AXIS_MASK) | ((y & AXIS_MASK) << AXIS_BITS) | ((z & AXIS_MASK) << (2 * AXIS_BITS));
    }

    /** The squared distance of the record of rank {@code rank} from {@code c}, in single precision. */
    private float distanceSquared(int rank, Point3f c) {
        int at = 3 * rank;
        float dx = xyz[at] - c.x;
        float dy = xyz[at + 1] - c.y;
        float dz = xyz[at + 2] - c.z;
        return dx * dx + dy * dy + dz * dz;
    }
}
