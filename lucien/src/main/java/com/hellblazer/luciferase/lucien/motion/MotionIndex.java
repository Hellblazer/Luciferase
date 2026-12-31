// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.motion;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.entity.*;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;

import javax.vecmath.Point3f;
import java.util.List;
import java.util.Objects;
import java.util.function.LongPredicate;
import java.util.function.LongUnaryOperator;

/**
 * One controller's dated index. The native entity holds the motion record.
 * Its float point is a filing address only. The timed walk shares immutable
 * legs with the records and maintains their conservative bounds. No native
 * point mutation, DSOC deferral or undated search escapes this facade.
 * All coordinates supplied to a given instance are in the same local frame.
 */
public final class MotionIndex<ID extends EntityID> {
    public enum Backend { OCTREE, SFC, TETREE, PRISM, PYRAMID }
    public record State(Leg leg, long geometric, long holding) {}
    private static final class Record {
        State state;
        Record(State initial) { state = initial; }
    }

    /** Fixed ownership map for one run. Both sides reserve clearance for sensing. */
    public record Region(long id, LongUnaryOperator owner, double margin, double sensing, double clearance) {
        public Region {
            Objects.requireNonNull(owner);
            if (!Double.isFinite(clearance) || !(sensing >= 0 && sensing < clearance)
                || !(margin >= 0 && margin <= (clearance - sensing) / 4)) {
                throw new IllegalArgumentException("Insufficient clearance");
            }
        }
    }

    private final Region region;
    private final Grid grid;
    private final AbstractSpatialIndex<?, ID, Record> storage;
    private final TimedWalk<ID> walk = new TimedWalk<>();
    private final double scale;
    private List<Long> frame;

    public static MotionIndex<LongEntityID> octree(Grid grid) {
        return new MotionIndex<>(grid, Backend.OCTREE);
    }

    public MotionIndex(Grid grid, Backend backend) {
        this(grid, backend, null);
    }

    public MotionIndex(Grid grid, Backend backend, Region region) {
        this.region = region;
        this.grid = Objects.requireNonNull(grid);
        EntityIDGenerator<ID> supplied = () -> { throw new UnsupportedOperationException("Explicit IDs only"); };
        storage = switch (backend) {
            case OCTREE -> new Octree<>(supplied);
            case SFC -> new SFCArrayIndex<>(supplied);
            case TETREE -> new Tetree<>(supplied);
            case PRISM -> new Prism<>(supplied);
            case PYRAMID -> new PyramidIndex<>(supplied);
        };
        scale = (backend == Backend.PRISM ? 1d : 0x1p21) / grid.side();
    }

    private Point3f address(long holding) {
        var p = grid.center(holding).minus(grid.min()).times(scale);
        return new Point3f((float)p.x(), (float)p.y(), (float)p.z());
    }

    // Read the native filing address independently of the timed traversal.
    synchronized boolean filedAt(ID id, long key) {
        return address(key).equals(storage.getEntityPosition(id));
    }

    public synchronized boolean contains(ID id) {
        return storage.containsEntity(id);
    }

    public synchronized State state(ID id) {
        var record = storage.getEntity(id);
        if (record == null) throw new IllegalArgumentException("No such entity " + id);
        return record.state;
    }

    /** Install the exact source filing from a completed cut, even if the point is across a face. */
    public synchronized void restore(ID id, State saved, long time, double margin) {
        var leg = saved.leg();
        validateLeg(leg);
        grid.key(leg.origin());
        var point = leg.at(time);
        if (storage.containsEntity(id) || time<leg.start() || frame!=null && !frame.equals(leg.frame())
            || grid.key(point)!=saved.geometric() || !(margin>=0 && Double.isFinite(margin))
            || grid.distance(point,saved.holding())>margin)
            throw new IllegalArgumentException("Inconsistent motion image");
        if (region!=null) {
            if (region.owner.applyAsLong(saved.holding())!=region.id || margin>region.margin)
                throw new IllegalArgumentException("Invalid region image");
            grid.checkRoute(leg,region.owner);
        }
        storage.insert(id,address(saved.holding()),(byte)grid.depth(),new Record(saved));
        walk.put(id,saved.holding(),leg);
        frame = leg.frame();
    }

    /** Initial filing or replacement by the local owner. Use advance before turning at a crossing. */
    public synchronized void put(ID id, Leg leg) {
        Objects.requireNonNull(id);
        if (frame != null && !frame.equals(leg.frame())) throw new IllegalArgumentException("Frame mismatch");
        long key = grid.key(leg.origin());
        validateLeg(leg);
        if (region != null) {
            if (region.owner.applyAsLong(key) != region.id) throw new IllegalArgumentException("Foreign owner");
            grid.checkRoute(leg, region.owner);
        }
        var old = storage.getEntity(id);
        if (old == null) {
            storage.insert(id, address(key), (byte)grid.depth(), new Record(new State(leg,key,key)));
            frame = leg.frame();
        } else {
            checkReplacement(old.state.leg(), leg);
            if (old.state.holding() != old.state.geometric()) {
                throw new IllegalStateException("Use turn inside the margin");
            }
            file(id, old, new State(leg,key,key));
        }
        walk.put(id, key, leg);
    }

    private void validateLeg(Leg leg) {
        grid.key(leg.at(leg.end()));
        if (leg.stop() != null) {
            grid.clip(leg); // validate the stop against this grid
            if (leg.end() > leg.start()) grid.key(leg.at(leg.end()-1));
        }
    }

    private static void checkReplacement(Leg old, Leg replacement) {
        if (replacement.version() <= old.version() || replacement.start() < old.start()
            || !replacement.frame().equals(old.frame())) throw new IllegalArgumentException("Stale or foreign leg");
    }

    /** The ending interval has already been processed. Preserve its source filing on a turn. */
    public synchronized void turn(ID id, Leg next) {
        var current = state(id);
        checkReplacement(current.leg(), next);
        if (!current.leg().at(next.start()).equals(next.origin())
            || grid.key(next.origin()) != current.geometric()) throw new IllegalArgumentException("Discontinuous turn");
        validateLeg(next);
        if (region != null) grid.checkRoute(next, region.owner);
        storage.getEntity(id).state = new State(next,current.geometric(),current.holding());
        walk.put(id,current.holding(),next);
    }

    private void file(ID id, Record record, State next) {
        if (record.state.holding() != next.holding()) {
            storage.updateEntity(id,address(next.holding()),(byte)grid.depth());
        }
        record.state = next;
    }

    /** At a crossing the geometric key changes even if the source must retain the entity. */
    public synchronized void advance(ID id, long time, LongPredicate owns, double margin) {
        var record = storage.getEntity(id);
        var old = state(id);
        var point = old.leg().at(time);
        long key = grid.key(point);
        if (time < old.leg().start()) throw new IllegalArgumentException("Time before leg");
        boolean local = owns.test(key);
        if (region != null && (margin > region.margin || local != (region.owner.applyAsLong(key) == region.id)))
            throw new IllegalArgumentException("Inconsistent region");
        long holding = local ? key : old.holding();
        if (!Double.isFinite(margin) || margin < 0 || grid.distance(point,holding) > margin)
            throw new IllegalArgumentException("Outside the holding margin");
        file(id,record,new State(old.leg(),key,holding));
        if (holding != old.holding()) walk.put(id,holding,old.leg());
    }

    /** Freeze the entity at its last legal position, without writing the destination. */
    public synchronized void waitAt(ID id, long time, double margin) {
        var old = state(id);
        var point = old.leg().at(time);
        var stopped = new Leg(point,new Vec3(0,0,0),time,time,Math.incrementExact(old.leg().version()),old.leg().frame());
        advance(id,time,k -> k == old.holding(),margin);
        turn(id,stopped);
    }

    public synchronized void remove(ID id) {
        if (storage.removeEntity(id)) walk.remove(id);
    }

    public synchronized List<TimedWalk.Hit<ID>> nearest(Vec3 eye,long time,int k,double radius) {
        return walk.nearest(eye,time,k,radius);
    }

    public synchronized List<TimedWalk.Hit<ID>> radius(Vec3 eye,long time,double radius) {
        return walk.radius(eye,time,radius);
    }

    public synchronized List<TimedWalk.Hit<ID>> sector(Vec3 eye,long time,Vec3 heading,double angle,double reach) {
        return walk.sector(eye,time,heading,angle,reach);
    }

    public synchronized List<TimedWalk.Hit<ID>> frustum(Vec3 eye,long time,Frustum3D frustum) {
        return walk.frustum(eye,time,frustum);
    }

    public synchronized TimedWalk.Stats stats() { return walk.stats(); }
}
