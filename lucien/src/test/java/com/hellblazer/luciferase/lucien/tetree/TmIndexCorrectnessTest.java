package com.hellblazer.luciferase.lucien.tetree;

import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

                    var decoded = Tet.tetrahedron(child.tmIndex());
                    assertEquals(child, decoded, context);
                    assertEquals(level + 1, decoded.tmIndex().getLevel(), context);
                    assertAncestorsHold(decoded, context);
                    indices.add(child.tmIndex());
                }
                assertEquals(8, indices.size(), "distinct tm-indices at level " + level + ", type " + type);
            }
        }
    }

    /**
     * Walks the parent chain: one level up at each step, and each ancestor holds the tetrahedron's centroid, which is a
     * geometric test that does not use the parent tables. It stops at level 1: {@link Tet#parent()} reports the type 0
     * root at level 0 for a tetrahedron in any of the six root trees.
     */
    private static void assertAncestorsHold(Tet tet, String context) {
        var centroid = new Point3f();
        for (var v : tet.coordinates()) {
            centroid.add(new Point3f(v.x, v.y, v.z));
        }
        centroid.scale(0.25f);

        var ancestor = tet;
        for (int level = tet.l() - 1; level >= 1; level--) {
            ancestor = ancestor.parent();
            assertEquals(level, ancestor.l(), context);
            assertTrue(ancestor.contains(centroid), context + ": " + ancestor + " holds " + centroid);
        }
        assertEquals(0, ancestor.parent().l(), context);
    }
}
