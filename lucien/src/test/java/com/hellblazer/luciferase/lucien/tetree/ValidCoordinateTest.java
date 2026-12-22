package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Round trips between a tetrahedron and its consecutive index. The index records the local index at each level and not
 * the type of the level 0 tetrahedron, so it is unique among the descendants of one of the six root tetrahedra at one
 * level, and it round trips only for descendants of the type 0 root, where x >= z >= y.
 */
public class ValidCoordinateTest {

    @Test
    public void testValidCoordinates() {
        var root = new Tet(0, 0, 0, (byte) 0, (byte) 0);
        assertEquals(0, root.consecutiveIndex());
        assertEquals(root, Tet.tetrahedron(0, (byte) 0));

        for (byte level = 1; level <= 5; level++) {
            int step = Constants.lengthAtLevel(level);

            // The corner child and its neighbour along x are the first two cells of the curve at this level.
            var atOrigin = new Tet(0, 0, 0, level, (byte) 0);
            assertEquals(0, atOrigin.consecutiveIndex(), "level " + level);
            assertEquals(atOrigin, Tet.tetrahedron(0, level), "level " + level);

            var alongX = new Tet(step, 0, 0, level, (byte) 0);
            assertEquals(1, alongX.consecutiveIndex(), "level " + level);
            assertEquals(alongX, Tet.tetrahedron(1, level), "level " + level);
        }
    }

    @Test
    public void everyIndexRoundTripsThroughItsTetrahedron() {
        for (byte level = 1; level <= 4; level++) {
            long cells = 1L << (3 * level);
            for (long index = 0; index < cells; index++) {
                assertEquals(index, Tet.tetrahedron(index, level).consecutiveIndex(), "level " + level);
            }
        }
    }

    /**
     * Every anchor and type at a level, which is every tetrahedron a point of the root cube can be located in: six root
     * trees of 8^level descendants each. The root tree is named by where the tetrahedron lies, not by the tables that
     * compute the index.
     */
    @Test
    public void indexIsUniqueWithinOneRootTreeAndLevel() {
        var tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator());

        for (byte level = 1; level <= 3; level++) {
            int step = Constants.lengthAtLevel(level);
            int cells = 1 << (3 * level);
            var indices = new HashSet<Long>();
            var tmIndices = new HashSet<>();
            var perRoot = new ArrayList<HashSet<Long>>();
            for (int root = 0; root < 6; root++) {
                perRoot.add(new HashSet<>());
            }

            for (int x = 0; x < Constants.MAX_EXTENT; x += step) {
                for (int y = 0; y < Constants.MAX_EXTENT; y += step) {
                    for (int z = 0; z < Constants.MAX_EXTENT; z += step) {
                        for (byte type = 0; type <= 5; type++) {
                            var tet = new Tet(x, y, z, level, type);
                            var centroid = centroid(tet);
                            assertEquals(tet, tetree.locateTetrahedron(centroid, level), "located from its centroid");

                            int root = rootTypeOf(centroid);
                            long index = tet.consecutiveIndex();
                            indices.add(index);
                            assertTrue(tmIndices.add(tet.tmIndex()), "tm-index of " + tet + " is taken");
                            assertTrue(perRoot.get(root).add(index),
                                       "index " + index + " is taken twice in root " + root + " at level " + level);
                            assertEquals(root == 0, tet.equals(Tet.tetrahedron(index, level)),
                                         "only the type 0 root's descendants round trip: " + tet);
                        }
                    }
                }
            }

            var all = LongStream.range(0, cells).boxed().collect(Collectors.toSet());
            assertEquals(all, indices, "level " + level);
            assertEquals(6 * cells, tmIndices.size(), "level " + level);
            for (int root = 0; root < 6; root++) {
                assertEquals(all, perRoot.get(root), "root " + root + " at level " + level);
            }
        }
    }

    private static Point3f centroid(Tet tet) {
        var centroid = new Point3f();
        for (var v : tet.coordinates()) {
            centroid.add(new Point3f(v.x, v.y, v.z));
        }
        centroid.scale(0.25f);
        return centroid;
    }

    /** The type of the root tetrahedron holding a point that lies on none of the root's internal faces. */
    private static int rootTypeOf(Point3f p) {
        if (p.x > p.z && p.z > p.y) {
            return 0;
        }
        if (p.x > p.y && p.y > p.z) {
            return 1;
        }
        if (p.y > p.x && p.x > p.z) {
            return 2;
        }
        if (p.y > p.z && p.z > p.x) {
            return 3;
        }
        if (p.z > p.y && p.y > p.x) {
            return 4;
        }
        if (p.z > p.x && p.x > p.y) {
            return 5;
        }
        throw new AssertionError("on an internal face of the root: " + p);
    }
}
