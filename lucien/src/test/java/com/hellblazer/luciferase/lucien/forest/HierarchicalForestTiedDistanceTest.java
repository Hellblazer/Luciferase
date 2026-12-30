// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The hierarchical k-nearest-neighbour search: entities at one distance are all neighbours, the nearest entity is found
 * whatever level it is on, and the edges of k.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class HierarchicalForestTiedDistanceTest {

    @Test
    void entitiesAtOneDistanceAreAllReturned() {
        var forest = new HierarchicalForest<MortonKey, LongEntityID, String>(new SequentialLongIDGenerator());
        forest.insertAtLevel(new LongEntityID(1), "a", new Point3f(1000, 1000, 1000), 0, null);
        forest.insertAtLevel(new LongEntityID(2), "b", new Point3f(1020, 1000, 1000), 0, null);
        forest.insertAtLevel(new LongEntityID(3), "c", new Point3f(980, 1000, 1000), 0, null);
        forest.insertAtLevel(new LongEntityID(4), "d", new Point3f(1000, 1030, 1000), 0, null);

        // 1 is 10 away, 4 is 20 away, and 2 and 3 are both sqrt(500) away
        var query = new Point3f(1000, 1010, 1000);
        var nearest = forest.hierarchicalKNN(query, 4);

        assertEquals(4, nearest.size(), "nearest: " + nearest);
        assertEquals(new LongEntityID(1), nearest.getFirst());
        assertEquals(Set.of(new LongEntityID(2), new LongEntityID(3)), Set.copyOf(nearest.subList(2, 4)));
        assertEquals(new LongEntityID(4), nearest.get(1));
        assertEquals(3, forest.hierarchicalKNN(query, 3).size());
    }

    @Test
    void theNearestIsFoundOnAFinerLevelThanTheFirstCandidates() {
        var forest = new HierarchicalForest<MortonKey, LongEntityID, String>(new SequentialLongIDGenerator());
        forest.insertAtLevel(new LongEntityID(1), "ten", new Point3f(1010, 1000, 1000), 0, null);
        forest.insertAtLevel(new LongEntityID(2), "twenty", new Point3f(1020, 1000, 1000), 0, null);
        forest.insertAtLevel(new LongEntityID(3), "one", new Point3f(1001, 1000, 1000), 1, null);

        var query = new Point3f(1000, 1000, 1000);
        assertEquals(List.of(new LongEntityID(3)), forest.hierarchicalKNN(query, 1));
        assertEquals(List.of(new LongEntityID(3), new LongEntityID(1)), forest.hierarchicalKNN(query, 2));
    }

    @Test
    void noNeighboursAreAskedForAndFewerThanNoneIsRefused() {
        var forest = new HierarchicalForest<MortonKey, LongEntityID, String>(new SequentialLongIDGenerator());
        var query = new Point3f(1000, 1000, 1000);
        assertEquals(List.of(), forest.hierarchicalKNN(query, 0), "an empty forest");
        forest.insertAtLevel(new LongEntityID(1), "a", new Point3f(1010, 1000, 1000), 0, null);
        assertEquals(List.of(), forest.hierarchicalKNN(query, 0));
        assertThrows(IllegalArgumentException.class, () -> forest.hierarchicalKNN(query, -1));
    }
}
