// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.motion;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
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
        for(int i=1;i<=100;i++){
            var key = new LongEntityID(i);
            var leg = leg(2+random.nextDouble()*119,random.nextDouble()*4,0,1);
            index.put(key,leg);
            input.put(key,leg);
        }
        var eye = new Vec3(48,5,5);
        for(long time : new long[]{0,100,800,1000}){
            var expected = input.keySet().stream().sorted(Comparator
                .comparingDouble((LongEntityID k)->input.get(k).at(time).distanceSquared(eye))
                .thenComparing(Comparator.naturalOrder())).limit(10).toList();
            assertEquals(expected,index.nearest(eye,time,10,1000).stream().map(TimedWalk.Hit::id).toList());
        }
        for(var key : input.keySet()){
            index.advance(key,1000,k->true,0);
            assertEquals(grid.key(input.get(key).at(1000)),index.state(key).holding());
            index.remove(key);
        }
        assertTrue(index.radius(eye,1000,1000).isEmpty());
    }
}
