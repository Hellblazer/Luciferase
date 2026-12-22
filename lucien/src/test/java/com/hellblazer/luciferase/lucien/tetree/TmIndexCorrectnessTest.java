package com.hellblazer.luciferase.lucien.tetree;

import org.junit.jupiter.api.Test;

import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Test to verify tm-index correctness for Bey child subdivision. Each of the eight Bey children names its parent and has
 * a tm-index of its own.
 */
public class TmIndexCorrectnessTest {

    @Test
    void testBeyChildParentRelationships() {
        for (byte level = 0; level <= 3; level++) {
            for (byte type = 0; type <= 5; type++) {
                // Only the type 0 tetrahedron exists at the root level.
                if (level == 0 && type != 0) {
                    continue;
                }
                var parent = new Tet(0, 0, 0, level, type);
                var indices = new HashSet<>();

                for (int i = 0; i < 8; i++) {
                    var child = parent.child(i);
                    var context = "level " + level + ", type " + type + ", child " + i;

                    assertEquals(level + 1, child.l(), context);
                    assertEquals(parent, child.parent(), context);
                    assertEquals(parent.tmIndex(), child.parent().tmIndex(), context);
                    indices.add(child.tmIndex());
                }
                assertEquals(8, indices.size(), "distinct tm-indices at level " + level + ", type " + type);
            }
        }
    }
}
