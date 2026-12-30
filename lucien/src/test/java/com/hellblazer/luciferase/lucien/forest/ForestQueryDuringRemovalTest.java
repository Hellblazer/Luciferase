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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Only an {@link AdaptiveForest}'s hand-over holds a forest's queries off. Another move,
 * {@link DynamicForestManager#removeTree} here, does not wait for them; a query that goes from tree to tree asks again
 * the tree an entity it has not seen was noted to move to.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class ForestQueryDuringRemovalTest {

    /** An octree that runs what it is given once, as it answers a k-nearest-neighbour query. */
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
    void aQueryFindsAnEntityThatRemoveTreeIsMovingToATreeAlreadyAsked() {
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
        // on a thread of its own, between the query's two trees: one that waited for the query would not come back
        forest.queryProbe = new QueryProbe() {
            @Override
            public void beforeLock(String treeId) {
                if (treeId.equals(askedLastId)) {
                    forest.queryProbe = QueryProbe.NONE;
                    assertTrue(CompletableFuture.supplyAsync(() -> manager.removeTree(askedLastId, askedFirstId))
                                                .orTimeout(10, TimeUnit.SECONDS)
                                                .join(), "removed");
                }
            }
        };

        assertEquals(List.of(stays, moves), forest.findKNearestNeighbors(at, 10),
                     "the query did not wait for the removal, and followed the entity");
    }
}
