// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.motion;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Plane3D;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class MotionIndexTest {
    private final Grid grid = new Grid(new Vec3(0,0,0), 128, 3);
    private final LongEntityID id = new LongEntityID(1);
    private static Leg leg(double x, double dx, long start, long version) {
        return new Leg(new Vec3(x, 5, 5), new Vec3(dx,0,0), start, start+1000, version, List.of(7L, 4L));
    }

    @Test void rejectIllegalMarginAndSkippedOwnerAtAdmission() {
        assertThrows(IllegalArgumentException.class, () -> new MotionIndex.Region(0, k->k, 1, 5, 8));
        var region = new MotionIndex.Region(0, k->k, .5, 5, 8);
        var index = new MotionIndex<LongEntityID>(grid, MotionIndex.Backend.OCTREE,region);
        assertThrows(IllegalArgumentException.class, () -> index.put(id,new Leg(
            new Vec3(1,5,5), new Vec3(50000,0,0),0,1,1,List.of())));
        assertThrows(IllegalArgumentException.class, () -> index.put(id,leg(17,0,0,1)));
        assertTrue(index.radius(new Vec3(1,5,5),0,100).isEmpty());
    }

    @Test void turnBackAndWait() {
        var index = MotionIndex.octree(grid);
        var left = grid.key(new Vec3(15,5,5));
        var right = grid.key(new Vec3(17,5,5));
        index.put(id, leg(15, 2, 0, 1));
        index.advance(id, 750, k -> k == left, 1);
        assertEquals(left, index.state(id).holding());
        assertEquals(right, index.state(id).geometric());
        assertEquals(id, index.nearest(new Vec3(16.5,5,5),750,1,0).getFirst().id());
        index.turn(id, leg(16.5,-2,750,2));
        index.advance(id, 1100, k -> k == left, 1);
        assertEquals(left,index.state(id).geometric());
        assertEquals(left,index.state(id).holding());
        index.turn(id,leg(15.5,2,1250,3));
        index.waitAt(id,2000,1);
        assertEquals(left,index.state(id).holding());
        assertEquals(17,index.state(id).leg().at(4000).x());
        assertThrows(IllegalArgumentException.class,()->index.turn(id,leg(17,0,4000,1)));
        assertThrows(IllegalArgumentException.class,()->index.turn(id,new Leg(new Vec3(17,5,5),
            new Vec3(0,0,0),4000,4100,5,List.of(9L))));
    }

    @ParameterizedTest @EnumSource(MotionIndex.Backend.class)
    void compareToBruteForce(MotionIndex.Backend backend) {
        var index = new MotionIndex<LongEntityID>(grid,backend);
        var random = new Random(42);
        var input = new TreeMap<LongEntityID,Leg>();
        for (int i = 1; i <= 100; i++) {
            var key = new LongEntityID(i);
            var origin = new Vec3(3 + random.nextDouble()*87, 6 + random.nextDouble()*113, 8 + random.nextDouble()*107);
            var leg = new Leg(origin, new Vec3(26, -2, 3), 0, 1000, 1, List.of(7L,4L));
            index.put(key,leg);
            input.put(key,leg);
        }
        assertQueries(index,input,0);
        assertQueries(index,input,250);
        for (var entry : input.entrySet()) {
            var key = entry.getKey();
            var old = entry.getValue();
            var point = old.at(750);
            var original = grid.key(old.origin());
            if (key.equals(id)) {
                index.waitAt(key,750,20);
                assertEquals(original,index.state(key).holding());
                entry.setValue(new Leg(point,new Vec3(0,0,0),750,750,2,old.frame()));
            } else {
                index.advance(key,750,k -> true,0);
                assertNotEquals(original,grid.key(point));
                assertEquals(grid.key(point),index.state(key).holding());
                var turn = new Leg(point,new Vec3(-3,4,1),750,1000,2,old.frame());
                index.turn(key,turn);
                entry.setValue(turn);
            }
            assertTrue(index.filedAt(key, index.state(key).holding()), "Native filing " + key);
        }
        assertQueries(index,input,750);
        assertQueries(index,input,900);
        input.keySet().removeIf(key -> {
            if (key.getValue()%2 != 0) return false;
            index.remove(key);
            assertFalse(index.filedAt(key,0));
            return true;
        });
        assertQueries(index,input,1000);
        input.keySet().forEach(index::remove);
        assertTrue(index.radius(new Vec3(48,5,5),1000,1000).isEmpty());
    }

    private void assertQueries(MotionIndex<LongEntityID> index, Map<LongEntityID,Leg> input, long time) {
        var eye = new Vec3(48,60,54);
        var camera = new Frustum3D(new Plane3D(0,0,-1,10),new Plane3D(0,0,1,-95),
                                  new Plane3D(-1,0,0,25),new Plane3D(1,0,0,-85),
                                  new Plane3D(0,1,0,-75),new Plane3D(0,-1,0,5));
        var sorted = input.entrySet().stream().map(e -> {
            var p = e.getValue().at(time);
            return new TimedWalk.Hit<>(e.getKey(),p,p.distanceSquared(eye));
        }).sorted(Comparator.comparingDouble(TimedWalk.Hit<LongEntityID>::distanceSquared)
                            .thenComparing(TimedWalk.Hit::id)).toList();
        assertEquals(sorted.subList(0,10),index.nearest(eye,time,10,1000));
        var nearby = sorted.stream().filter(h -> h.distanceSquared() <= 2500).toList();
        assertEquals(nearby,index.radius(eye,time,50));
        assertEquals(nearby.stream().filter(h -> h.position().x()-eye.x() >= Math.sqrt(h.distanceSquared()/2)).toList(),
                     index.sector(eye,time,new Vec3(1,0,0),Math.PI/4,50));
        assertEquals(sorted.stream().filter(h -> {
            var v = h.position();
            return v.x() >= 25 && v.x() <= 85 && v.y() >= 5 && v.y() <= 75 && v.z() >= 10 && v.z() <= 95;
        }).toList(),index.frustum(eye,time,camera));
    }
}
