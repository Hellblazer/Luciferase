/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.behavior;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

/**
 * What one entity senses on one tick (RDR-024 step 1c, Luciferase-rfxk9.3).
 * <p>
 * A behaviour does not query its bubble; it asks its perception. The perception
 * <ul>
 *   <li><b>is anchored at the entity</b>: a query has no point, only a radius, and is measured from the entity's
 *       own position. An entity therefore cannot sense further than its radius from where it stands (RDR-024
 *       residual S-A);</li>
 *   <li><b>enforces the declared sensing radius</b>: a query wider than {@code r(e)} is refused with an
 *       {@link IllegalArgumentException} that names both numbers;</li>
 *   <li><b>returns results in id order</b>, with distance ties broken on the id, so that a sum over neighbours
 *       does not depend on the order the store holds them in;</li>
 *   <li><b>supplies the tick and a random stream</b> derived from the run seed, the entity's id and the tick, and
 *       from nothing else, so the same entity draws the same values whichever bubble owns it and whichever
 *       order the bubbles are visited in;</li>
 *   <li><b>carries the entity's {@link BehaviourMemory}</b>: what the entity remembered when the tick began
 *       ({@link #memory()}), and what it leaves for the next ({@link #remember}). Only the entity's own is
 *       here; a neighbour's is never read;</li>
 *   <li><b>takes the entity's {@link Intent}</b>, what it would have the world do ({@link #intend}).</li>
 * </ul>
 * <p>
 * <b>A declared radius of zero</b> is the default and means the behaviour senses its own bubble only, as every
 * behaviour did before the bubble grid shared entities across faces. A zero-radius perception answers a query of
 * any radius from the entities of its own bubble, and never from ghosts (the bubble grid demo gives a ghost source only
 * to a perception whose declared radius is above zero). A perception with a radius above zero refuses a query
 * wider than that radius.
 * <p>
 * <b>The entity itself</b> is in the results when the source holds it, as it was in the bubble queries this
 * replaces; a behaviour skips it by id. A bubble's store returns copies. A snapshot returns its own records,
 * shared and read-only, and a behaviour does not modify them; the position of the perception is a copy.
 * <p>
 * A perception is for one entity on one tick and is used by one thread.
 *
 * @author hal.hildebrand
 */
public final class Perception {

    /**
     * Where a perception's candidates come from: the entities within a radius of a point. The demo's tick uses
     * {@link com.hellblazer.luciferase.simulation.bubble.BubbleSnapshot} (RDR-024 step 1d); the five-argument
     * path of other callers uses the bubble's live store.
     */
    @FunctionalInterface
    public interface Source {
        /** Entities within {@code radius} of {@code center}. The interface promises no order; a source may return id order. */
        List<EntityRecord> within(Point3f center, float radius);

        /**
         * Entities within {@code radius} of {@code center}, in id order: by {@link String#compareTo} on the id, a tie
         * keeping the order {@link #within} gave. The default sorts what {@code within} returns. A source that can
         * produce id order without comparing ids per query (a {@link com.hellblazer.luciferase.simulation.bubble.BubbleSnapshot}
         * ranks its records once) overrides it. The list is the caller's to modify.
         */
        default List<EntityRecord> withinInIdOrder(Point3f center, float radius) {
            var found = new ArrayList<>(within(center, radius));
            found.sort(BY_ID);
            return found;
        }

        /**
         * Whether everything {@link #within} and {@link #withinInIdOrder} return is within the radius asked, by the
         * test the perception makes: the squared distance from the point, computed in single precision, is at most the
         * radius squared. A perception takes such a source's answer as it is and does not test it again. False unless
         * a source says otherwise.
         */
        default boolean filtersByRadius() {
            return false;
        }
    }

    /**
     * A source that finds the nearest few entities of one type without fetching all there are in range
     * ({@link com.hellblazer.luciferase.simulation.bubble.NeighbourIndex}).
     */
    public interface NearestSource extends Source {
        /** The type of which it finds the nearest. */
        EntityType nearestType();

        /**
         * What {@link Perception#nearestAndOthers} answers for {@link #nearestType()}, for the entity {@code self} at
         * {@code center}: to the same records in the same order, by the same single-precision distances. The list is the
         * caller's to modify.
         */
        List<EntityRecord> nearestAndOthers(Point3f center, String self, int k, float reach, float radius);
    }

    private static final Comparator<EntityRecord> BY_ID = Comparator.comparing(EntityRecord::id);

    /** Separates the seed of {@link #drift} from the seed of {@link #random()}. */
    private static final long DRIFT_SALT = 0x5851F42D4C957F2DL;

    private final Source source;
    private final String entityId;
    private final Point3f position;
    private final float sensingRadius;
    private final long tick;
    private final long streamSeed;
    private final Random legacyStream;
    private final boolean seeded;
    private final boolean recordVelocities;
    private Random stream;
    private long runSeed;
    private boolean remembers;
    private BehaviourMemory memory = BehaviourMemory.NONE;
    private BehaviourMemory remembered = BehaviourMemory.NONE;
    private Intent intent;

    private Perception(Source source, String entityId, Point3f position, float sensingRadius, long tick,
                       long streamSeed, Random legacyStream, boolean seeded, boolean recordVelocities) {
        if (source == null) {
            throw new IllegalArgumentException("source cannot be null");
        }
        if (entityId == null) {
            throw new IllegalArgumentException("entityId cannot be null");
        }
        if (position == null) {
            throw new IllegalArgumentException("position cannot be null");
        }
        if (!(sensingRadius >= 0f)) {
            throw new IllegalArgumentException("sensingRadius must be zero or positive, got " + sensingRadius);
        }
        this.source = source;
        this.entityId = entityId;
        this.position = new Point3f(position);
        this.sensingRadius = sensingRadius;
        this.tick = tick;
        this.streamSeed = streamSeed;
        this.legacyStream = legacyStream;
        this.seeded = seeded;
        this.recordVelocities = recordVelocities;
    }

    /**
     * A perception for {@code entityId} at {@code position} on {@code tick} of the run seeded with {@code seed},
     * sensing the entities of {@code bubble}'s live store.
     * <p>
     * The perception reports {@link #sensesRecordVelocities()} as true, so prey alignment then reads the neighbours'
     * velocities as the live store holds them at the time of the query, which is not a frozen state. The demo's tick
     * does not use this factory: it builds its perceptions over a
     * {@link com.hellblazer.luciferase.simulation.bubble.BubbleSnapshot} with {@link #of(Source, String, Point3f,
     * float, long, long)}, and a caller that wants every entity to sense the same instant does the same.
     *
     * @param sensingRadius the entity's declared radius; zero means its own bubble only
     */
    public static Perception of(EnhancedBubble bubble, String entityId, Point3f position, float sensingRadius,
                                long tick, long seed) {
        return of(bubble::queryRange, entityId, position, sensingRadius, tick, seed);
    }

    /** As {@link #of(EnhancedBubble, String, Point3f, float, long, long)}, over any candidate source. */
    public static Perception of(Source source, String entityId, Point3f position, float sensingRadius, long tick,
                                long seed) {
        var perception = new Perception(source, entityId, position, sensingRadius, tick,
                                        streamSeed(seed, entityId, tick), null, true, true);
        perception.runSeed = seed;
        return perception;
    }

    /**
     * As {@link #of(Source, String, Point3f, float, long, long)}, for an entity that remembers {@code memory} from
     * the tick before. Until the behaviour calls {@link #remember}, what it leaves is what it was given.
     */
    public static Perception of(Source source, String entityId, Point3f position, float sensingRadius, long tick,
                                long seed, BehaviourMemory memory) {
        var perception = of(source, entityId, position, sensingRadius, tick, seed);
        perception.hold(memory == null ? BehaviourMemory.NONE : memory);
        return perception;
    }

    private void hold(BehaviourMemory held) {
        remembers = true;
        memory = held;
        remembered = held;
    }

    /**
     * The perception the five-argument {@link EntityBehavior#computeVelocity(String, Point3f,
     * javax.vecmath.Vector3f, EnhancedBubble, float)} adapts to: the entities of {@code bubble} only, tick zero.
     * That path has no run seed and no tick, so it has no per-entity stream: {@link #random()} throws.
     */
    public static Perception ownBubble(EnhancedBubble bubble, String entityId, Point3f position, float sensingRadius) {
        return new Perception(bubble::queryRange, entityId, position, sensingRadius, 0L, 0L, null, false, false);
    }

    /**
     * As {@link #ownBubble(EnhancedBubble, String, Point3f, float)}, with {@code stream} as the random stream. A
     * behaviour that keeps a shared {@link Random} for its five-argument method passes it here, and that is what
     * {@link #random()} then returns.
     */
    public static Perception ownBubble(EnhancedBubble bubble, String entityId, Point3f position, float sensingRadius,
                                       Random stream) {
        if (stream == null) {
            throw new IllegalArgumentException("stream cannot be null");
        }
        return new Perception(bubble::queryRange, entityId, position, sensingRadius, 0L, 0L, stream, false, false);
    }

    /**
     * As {@link #ownBubble(EnhancedBubble, String, Point3f, float, Random)}, for an entity that remembers
     * {@code memory}; {@code null} is an entity that remembers nothing ({@link #hasMemory()} is false).
     */
    public static Perception ownBubble(EnhancedBubble bubble, String entityId, Point3f position, float sensingRadius,
                                       Random stream, BehaviourMemory memory) {
        var perception = ownBubble(bubble, entityId, position, sensingRadius, stream);
        if (memory != null) {
            perception.hold(memory);
        }
        return perception;
    }

    /**
     * Whether what the behaviour leaves with {@link #remember} comes back to it on the next tick. A behaviour whose
     * perception has no memory starts nothing it would need a later tick to end.
     */
    public boolean hasMemory() {
        return remembers;
    }

    /**
     * What the entity remembered when the tick began; {@link BehaviourMemory#NONE} for a perception without
     * memory.
     */
    public BehaviourMemory memory() {
        return memory;
    }

    /** Leaves {@code next} for the entity's next tick. The caller of the behaviour decides whether to keep it. */
    public void remember(BehaviourMemory next) {
        remembered = next == null ? BehaviourMemory.NONE : next;
    }

    /** What the behaviour left for the next tick. */
    public BehaviourMemory remembered() {
        return remembered;
    }

    /** Records what the entity would have the world do on this tick. The caller of the behaviour decides what comes of it. */
    public void intend(Intent next) {
        intent = next;
    }

    /** What the behaviour would have the world do, or {@code null}. */
    public Intent intent() {
        return intent;
    }

    /**
     * A number in {@code [0, 1)} for this entity on this tick and for the use {@code salt} names: a function of the run
     * seed, the id, the tick and the salt only. It is apart from {@link #random()}, so drawing it changes no other draw.
     * A perception with no run seed has no such number and answers 1, which is under no chance.
     */
    public double chance(long salt) {
        return seeded ? (streamSeed(runSeed ^ salt, entityId, tick) >>> 11) * 0x1p-53 : 1.0;
    }

    /**
     * A slowly changing random heading for the entity, each component in {@code [-1, 1]}: it eases from one random
     * value to the next over {@code periodTicks} ticks, so an idle animal meanders and does not twitch. It is a
     * function of the run seed, the entity id and the tick only. A perception with no seed has no tick to ease over,
     * so there it is zero: a fresh draw on every call would be a twitch.
     */
    public Vector3f drift(int periodTicks) {
        if (!seeded) {
            return new Vector3f();
        }
        // Each entity starts its periods at its own offset, so they do not all turn at once.
        long at = tick + Math.floorMod(idSeed(entityId), (long) periodTicks);
        long period = at / periodTicks;
        float f = (at % periodTicks) / (float) periodTicks;
        float eased = f * f * (3f - 2f * f);
        long from = streamSeed(runSeed ^ DRIFT_SALT, entityId, period);
        long to = streamSeed(runSeed ^ DRIFT_SALT, entityId, period + 1);
        return new Vector3f(ease(from, to, 0, eased), ease(from, to, 21, eased), ease(from, to, 42, eased));
    }

    /** The 21 bits at {@code shift} of each value, as numbers in {@code [-1, 1]}, mixed by {@code f}. */
    private static float ease(long from, long to, int shift, float f) {
        float a = ((from >>> shift) & 0x1FFFFF) / (float) 0x100000 - 1f;
        float b = ((to >>> shift) & 0x1FFFFF) / (float) 0x100000 - 1f;
        return a + (b - a) * f;
    }

    /** The entity this perception is for. */
    public String entityId() {
        return entityId;
    }

    /**
     * Whether a neighbour's velocity is the one its record carries. It is for a perception built with
     * {@code of(...)}: the demo's tick senses a {@link com.hellblazer.luciferase.simulation.bubble.BubbleSnapshot},
     * whose records hold every entity's velocity as it was at the start of the tick, so a behaviour reads it from
     * there and keeps no velocity cache of its own. It is false for {@link #ownBubble}, the five-argument path of
     * callers that have not moved to snapshots: those behaviours keep the double-buffered velocity cache they
     * always kept.
     */
    public boolean sensesRecordVelocities() {
        return recordVelocities;
    }

    /** The entity's position, from which every query is measured (a copy). */
    public Point3f position() {
        return new Point3f(position);
    }

    /** The declared sensing radius this perception enforces; zero means its own bubble only. */
    public float sensingRadius() {
        return sensingRadius;
    }

    /** The tick this perception is for. */
    public long tick() {
        return tick;
    }

    /**
     * The entity's random stream for this tick. Every call returns the same stream, so successive draws in one
     * decision advance it. It is a function of the run seed, the entity id and the tick only.
     *
     * @throws UnsupportedOperationException on the perception of the five-argument path with no stream given,
     *                                       which has no seed and no tick
     */
    public Random random() {
        if (legacyStream != null) {
            return legacyStream;
        }
        if (!seeded) {
            throw new UnsupportedOperationException(
                "this perception has no run seed or tick, so it has no random stream; build it with Perception.of(...)"
                + " or give ownBubble(...) a stream");
        }
        if (stream == null) {
            stream = new Random(streamSeed);
        }
        return stream;
    }

    /**
     * The entities within {@code radius} of the entity, in id order, in a list that cannot be modified.
     *
     * @param radius greater than zero; at most the declared sensing radius when that is above zero
     * @throws IllegalArgumentException if the radius is not positive, or is wider than the declared radius (the
     *                                  message names both)
     */
    public List<EntityRecord> withinRadius(float radius) {
        checkRadius(radius);
        return Collections.unmodifiableList(candidates(radius));
    }

    /**
     * The {@code k} entities nearest the entity among those within {@code maxRadius}, in id order. The
     * candidates are gathered first and truncated after, so the result is the {@code k} nearest of everything
     * the perception can see; a tie in distance is broken on the id.
     *
     * @param k         greater than zero
     * @param maxRadius greater than zero; at most the declared sensing radius when that is above zero
     * @throws IllegalArgumentException if {@code k} or the radius is not positive, or the radius is wider than
     *                                  the declared radius (the message names both)
     */
    public List<EntityRecord> nearest(int k, float maxRadius) {
        if (k <= 0) {
            throw new IllegalArgumentException("k must be positive, got " + k);
        }
        checkRadius(maxRadius);
        // The candidates are in id order, so a tie in distance is broken on the id by their position: rank the
        // candidates by (squared distance, position), take the first k, and put those back in position order.
        var found = candidates(maxRadius);
        int n = found.size();
        int m = Math.min(k, n);
        var byDistance = new long[n];
        for (int i = 0; i < n; i++) {
            // A squared distance is a non-negative float, whose bit pattern orders as the number does.
            byDistance[i] = ((long) Float.floatToRawIntBits(distanceSquared(found.get(i))) << 32) | i;
        }
        Arrays.sort(byDistance);
        var positions = new int[m];
        for (int i = 0; i < m; i++) {
            positions[i] = (int) byDistance[i];
        }
        Arrays.sort(positions);
        var kept = new ArrayList<EntityRecord>(m);
        for (int p : positions) {
            kept.add(found.get(p));
        }
        return List.copyOf(kept);
    }

    /**
     * What a schooling animal attends to: of the entities of {@code type}, the {@code k} nearest it that are closer than
     * {@code reach}, itself left out; and of all the others, every one within {@code radius}. In id order, in a list that
     * cannot be modified. A tie in distance goes to the lower id. A record is of {@code type} when that is its content.
     * <p>
     * A {@link NearestSource} answers this without gathering everyone in range; the result is the same.
     *
     * @param k      greater than zero
     * @param reach  greater than zero and no more than {@code radius}
     * @param radius greater than zero; at most the declared sensing radius when that is above zero
     * @throws IllegalArgumentException if a number is out of its range
     */
    public List<EntityRecord> nearestAndOthers(EntityType type, int k, float reach, float radius) {
        if (k <= 0) {
            throw new IllegalArgumentException("k must be positive, got " + k);
        }
        checkRadius(reach);
        checkRadius(radius);
        if (reach > radius) {
            throw new IllegalArgumentException("reach " + reach + " is beyond the radius " + radius);
        }
        if (source instanceof NearestSource index && index.nearestType() == type) {
            return Collections.unmodifiableList(index.nearestAndOthers(position, entityId, k, reach, radius));
        }
        float reachSq = reach * reach;
        var found = candidates(radius);
        // As in nearest(): by (squared distance, place in id order), so that a tie goes to the lower id.
        var byDistance = new long[found.size()];
        int near = 0;
        var kept = new boolean[found.size()];
        for (int i = 0; i < kept.length; i++) {
            var r = found.get(i);
            if (r.content() != type) {
                kept[i] = true;
                continue;
            }
            float distSq = distanceSquared(r);
            if (distSq < reachSq && !r.id().equals(entityId)) {
                byDistance[near++] = ((long) Float.floatToRawIntBits(distSq) << 32) | i;
            }
        }
        if (near > k) {
            Arrays.sort(byDistance, 0, near);
            near = k;
        }
        for (int i = 0; i < near; i++) {
            kept[(int) byDistance[i]] = true;
        }
        var answer = new ArrayList<EntityRecord>();
        for (int i = 0; i < kept.length; i++) {
            if (kept[i]) {
                answer.add(found.get(i));
            }
        }
        return Collections.unmodifiableList(answer);
    }

    /**
     * How many entities of {@code type} are closer than {@code reach}, itself left out. This looks at everyone in reach, so
     * a behaviour asks only when the answer matters.
     */
    public int countCloserThan(EntityType type, float reach) {
        checkRadius(reach);
        float reachSq = reach * reach;
        int count = 0;
        for (var r : candidates(reach)) {
            if (r.content() == type && distanceSquared(r) < reachSq && !r.id().equals(entityId)) {
                count++;
            }
        }
        return count;
    }

    /**
     * What the source returns in id order, less anything beyond {@code radius} of the anchor. The bound is the perception's
     * own: it does not rest on the source having filtered by distance, unless the source says it did by this same test
     * ({@link Source#filtersByRadius}), and then the source's list, which is the perception's to keep, is the answer.
     */
    private List<EntityRecord> candidates(float radius) {
        var found = source.withinInIdOrder(position, radius);
        if (source.filtersByRadius()) {
            return found;
        }
        float limit = radius * radius;
        var kept = new ArrayList<EntityRecord>();
        for (var r : found) {
            if (distanceSquared(r) <= limit) {
                kept.add(r);
            }
        }
        return kept;
    }

    private float distanceSquared(EntityRecord r) {
        float dx = r.position().x - position.x;
        float dy = r.position().y - position.y;
        float dz = r.position().z - position.z;
        return dx * dx + dy * dy + dz * dz;
    }

    private void checkRadius(float radius) {
        if (!(radius > 0f)) {
            throw new IllegalArgumentException("A query radius must be positive, got " + radius + " for entity " + entityId);
        }
        if (sensingRadius > 0f && radius > sensingRadius) {
            throw new IllegalArgumentException("Entity " + entityId + " asked for a query radius of " + radius
                                               + ", wider than its declared sensing radius of " + sensingRadius);
        }
    }

    /**
     * The seed of an entity's stream on a tick: a function of the run seed, the id and the tick, mixed so that
     * neighbouring ticks and ids give unrelated streams. Public so a test can state what it depends on.
     */
    public static long streamSeed(long seed, String entityId, long tick) {
        long h = mix(seed ^ 0x9E3779B97F4A7C15L);
        h = mix(h + idSeed(entityId));
        return mix(h + tick * 0x9E3779B97F4A7C15L + 1L);
    }

    /**
     * The entity's own part of its seeds. {@link String#hashCode()} is fixed by the language specification, so it is
     * the same in every JVM and run, and a {@code String} computes it once and keeps it: the id an entity's record
     * carries is hashed once, however many draws are taken for it. Two ids that hash alike share their draws.
     */
    private static long idSeed(String s) {
        return mix(s.hashCode());
    }

    /**
     * A number in {@code [0, 1)} that is the entity's own for as long as it lives, a function of its id alone: what
     * sets one animal's appetite apart from another's.
     */
    public static float temperament(String entityId) {
        return (mix(idSeed(entityId) ^ 0x7E3D5A1C9B47F26BL) >>> 40) * 0x1p-24f;
    }

    /** The SplitMix64 finaliser. */
    private static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
