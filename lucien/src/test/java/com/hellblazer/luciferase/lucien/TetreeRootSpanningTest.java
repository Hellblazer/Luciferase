// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ForestEntityManager;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** At level 0 a tetree has one cell, the type 0 root tetrahedron, and a spanning entity is filed in it. */
class TetreeRootSpanningTest {

    private static final LongEntityID ID = new LongEntityID(1);

    private static Tetree<LongEntityID, String> tetree() {
        return new Tetree<>(new SequentialLongIDGenerator(), 10, (byte) 21, EntitySpanningPolicy.withSpanning());
    }

    private static EntityBounds cube(float min, float max) {
        return new EntityBounds(new Point3f(min, min, min), new Point3f(max, max, max));
    }

    private static Point3f at(float v) {
        return new Point3f(v, v, v);
    }

    @Test
    void theForestManagerInsertsABoundedEntity() {
        var forest = new Forest<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String>();
        var tree = tetree();
        forest.addTree(tree);
        var manager = new ForestEntityManager<>(forest, new SequentialLongIDGenerator());

        manager.insert(ID, "a", at(100), cube(90, 110));

        assertEquals(1, tree.getEntitySpanCount(ID));
        assertTrue(tree.lookup(at(100), (byte) 0).contains(ID));
    }

    @Test
    void aSpanningInsertUpdateAndBatchUseTheRootAlone() {
        var tree = tetree();

        tree.insert(ID, at(100), (byte) 0, "a", cube(90, 110));
        assertEquals(1, tree.getEntitySpanCount(ID));

        tree.updateEntity(ID, at(5000), (byte) 0);
        assertEquals(1, tree.getEntitySpanCount(ID));
        assertTrue(tree.lookup(at(5000), (byte) 0).contains(ID));

        var id = tree.insertBatchWithSpanning(List.of(cube(10, 30)), List.of("b"), (byte) 0).get(0);
        assertEquals(1, tree.getEntitySpanCount(id));
    }
}
