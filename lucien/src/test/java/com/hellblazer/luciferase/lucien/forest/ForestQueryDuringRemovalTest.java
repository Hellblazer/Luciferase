// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A query that goes from tree to tree does not miss an entity that {@link DynamicForestManager#removeTree} is taking to
 * a tree already asked: the removal from the old tree waits for the query.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class ForestQueryDuringRemovalTest {

    /** An octree that runs what it is given once, before it answers a k-nearest-neighbour query. */
    private static final class HookedOctree extends Octree<LongEntityID, String> {
        private volatile Runnable before;

        HookedOctree(SequentialLongIDGenerator ids) {
            super(ids);
        }

        @Override
        public List<LongEntityID> kNearestNeighbors(Point3f queryPoint, int k, float maxDistance) {
            var hook = before;
            before = null;
            if (hook != null) {
                hook.run();
            }
            return super.kNearestNeighbors(queryPoint, k, maxDistance);
        }
    }

    @Test
    void aQueryDoesNotMissAnEntityThatRemoveTreeIsMovingToATreeAlreadyAsked() throws InterruptedException {
        var ids = new SequentialLongIDGenerator();
        var forest = new Forest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig());
        var one = new HookedOctree(ids);
        var other = new HookedOctree(ids);
        var oneId = forest.addTree(one);
        var otherId = forest.addTree(other);
        var at = new Point3f(100, 100, 100);

        // the order the forest asks its trees in
        var asked = new ArrayList<HookedOctree>();
        one.before = () -> asked.add(one);
        other.before = () -> asked.add(other);
        forest.findKNearestNeighbors(at, 10);
        var askedFirst = asked.get(0);
        var askedLast = asked.get(1);
        var askedLastId = askedLast == one ? oneId : otherId;
        var askedFirstId = askedLast == one ? otherId : oneId;

        var stays = new LongEntityID(1);
        var moves = new LongEntityID(2);
        askedFirst.insert(stays, new Point3f(101, 100, 100), (byte) 10, "stays");
        askedLast.insert(moves, new Point3f(102, 100, 100), (byte) 10, "moves");
        assertEquals(List.of(stays, moves), forest.findKNearestNeighbors(at, 10), "fixture: both found");

        var manager = new DynamicForestManager<MortonKey, LongEntityID, String>(
        forest, new ForestEntityManager<>(forest, ids), () -> new Octree<LongEntityID, String>(ids));
        // on a thread of its own, started between the query's two trees: it copies the entity into the tree already
        // asked, and then waits for the query to take it out of the other
        var removed = new AtomicBoolean();
        var removal = new AtomicReference<Thread>();
        askedLast.before = () -> {
            removal.set(MidMove.start("removal", () -> removed.set(manager.removeTree(askedLastId, askedFirstId))));
            MidMove.awaitQueued(removal.get());
            assertTrue(askedFirst.containsEntity(moves), "copied into the tree already asked");
            assertTrue(askedLast.containsEntity(moves), "and not yet taken out of the other");
        };

        assertEquals(List.of(stays, moves), forest.findKNearestNeighbors(at, 10), "found once");
        MidMove.finish(removal.get());
        assertTrue(removed.get(), "the tree was removed once the query was done");
        assertEquals(List.of(stays, moves), forest.findKNearestNeighbors(at, 10));
    }
}
