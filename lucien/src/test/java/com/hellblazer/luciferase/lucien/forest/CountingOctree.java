// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;

import javax.vecmath.Point3f;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * An octree that counts the queries it is asked.
 *
 * @author hal.hildebrand
 */
class CountingOctree extends Octree<LongEntityID, String> {

    private final AtomicInteger asked = new AtomicInteger();

    CountingOctree(SequentialLongIDGenerator ids) {
        super(ids);
    }

    @Override
    public Stream<SpatialIndex.SpatialNode<MortonKey, LongEntityID>> bounding(Spatial volume) {
        asked.incrementAndGet();
        return super.bounding(volume);
    }

    @Override
    public List<LongEntityID> kNearestNeighbors(Point3f queryPoint, int k, float maxDistance) {
        asked.incrementAndGet();
        return super.kNearestNeighbors(queryPoint, k, maxDistance);
    }

    /** How many queries since the last call. */
    int asked() {
        return asked.getAndSet(0);
    }
}
