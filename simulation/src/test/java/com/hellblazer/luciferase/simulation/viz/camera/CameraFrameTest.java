/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.camera;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class CameraFrameTest {

    /**
     * A frame that was written and read back makes the same messages as the one it came from. Two of its entities share a
     * number, and in half of the frames the one that must be found first is the later of them.
     */
    @Test
    void aFrameReadBackIsSeenAsTheOneWritten() {
        var world = new ArrayList<EntityRecord>();
        var byNumber = new HashMap<Integer, String>();
        for (int i = 0; world.isEmpty(); i++) {
            var other = byNumber.put(CameraFrame.number("id-" + i), "id-" + i);
            if (other != null) {
                world.add(new EntityRecord(other, new Point3f(10, 0, 0), EntityType.PREY, 0L));
                world.add(new EntityRecord("id-" + i, new Point3f(0, 20, 0), EntityType.PREDATOR, 0L));
            }
        }
        var random = new Random(3);
        for (int i = 0; i < 500; i++) {
            world.add(new EntityRecord("e" + i, new Point3f(random.nextFloat() * 400 - 200, random.nextFloat() * 400, random.nextFloat()),
                                       i % 9 == 0 ? null : i % 4 == 0 ? EntityType.PREDATOR : EntityType.PREY, 0L));
        }
        world.add(new EntityRecord("nowhere", new Point3f(Float.NaN, 0, 0), EntityType.PREY, 0L));

        var before = new CameraView(1);
        var after = new CameraView(1);
        var camera = new Point3f(1, 2, 3);
        long first = (1L << 40) + 1;
        for (long tick = first; tick < first + 6; tick++) {
            world.forEach(entity -> entity.position().add(new Point3f(random.nextFloat() * 4 - 2, 0, 1)));
            Collections.swap(world, 0, 1);
            var frame = CameraFrame.of(tick, world);
            assertTrue(frame.hasTwins());
            var bytes = ByteBuffer.allocate(frame.bytes());
            frame.write(bytes);
            assertFalse(bytes.hasRemaining(), "bytes() is what write() takes");
            bytes.flip();
            assertEquals(502, CameraFrame.entities(bytes));
            var read = CameraFrame.read(bytes);
            assertEquals(tick, read.tick());
            assertEquals(before.update(frame, camera), after.update(read, camera), "tick " + tick);
        }
    }
}
