// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A change listener that fails during {@code clear()} or {@code subdivide(Key)} does not leave either half done: the
 * write is finished and the failure then reaches the caller.
 */
@Timeout(60)
class ListenerHeldClearAndSubdivideTest {

    private static final byte LEVEL = 8;

    private static final LongEntityID FIRST = new LongEntityID(1);

    private final AssertionError failure = new AssertionError("listener");

    private static Octree<LongEntityID, String> index(int capacity) {
        return new Octree<>(new SequentialLongIDGenerator(), capacity, (byte) 16);
    }

    @Test
    void aClearIsFinished() {
        var index = index(2);
        index.enableBulkLoading();
        for (var i = 0; i < 3; i++) {
            index.insert(new LongEntityID(i + 1), new Point3f(100, 60, 20), LEVEL, "e" + i);
        }
        assertEquals(1, index.subdivisionManager.getStats().currentDeferred, "a split is waiting");
        index.getEntityManager().addChangeListener(id -> {
            if (id == null) {
                throw failure;
            }
        });

        assertSame(failure, assertThrows(AssertionError.class, index::clear));

        assertEquals(0, index.entityCount());
        assertEquals(0, index.nodes().count());
        assertEquals(0, index.subdivisionManager.getStats().currentDeferred, "the waiting split is cleared too");
    }

    /** The listener fails for one of the entities the split moves: the others move all the same. */
    @Test
    void anOnDemandSubdivisionIsFinished() {
        var control = index(8);
        var failing = index(8);
        for (var index : List.of(control, failing)) {
            index.insert(FIRST, new Point3f(100, 60, 20), LEVEL, "a");
            index.insert(new LongEntityID(2), new Point3f(6000, 3600, 1200), LEVEL, "b");
            index.insert(new LongEntityID(3), new Point3f(7000, 6500, 100), LEVEL, "c");
        }
        failing.getEntityManager().addChangeListener(id -> {
            if (FIRST.equals(id)) {
                throw failure;
            }
        });
        var key = control.getEntityManager().getEntityLocations(FIRST).iterator().next();
        assertTrue(control.subdivide(key), "the node splits");

        assertSame(failure, assertThrows(AssertionError.class, () -> failing.subdivide(key)));

        assertEquals(layout(control), layout(failing));
        assertEquals(locations(control), locations(failing));
    }

    private static Map<MortonKey, Set<LongEntityID>> layout(Octree<LongEntityID, String> index) {
        var layout = new HashMap<MortonKey, Set<LongEntityID>>();
        index.nodes().forEach(node -> layout.put(node.sfcIndex(), node.entityIds()));
        return layout;
    }

    private static Map<LongEntityID, Set<MortonKey>> locations(Octree<LongEntityID, String> index) {
        return index.getEntitiesWithPositions()
                    .keySet()
                    .stream()
                    .collect(Collectors.toMap(id -> id,
                                              id -> Set.copyOf(index.getEntityManager().getEntityLocations(id))));
    }
}
