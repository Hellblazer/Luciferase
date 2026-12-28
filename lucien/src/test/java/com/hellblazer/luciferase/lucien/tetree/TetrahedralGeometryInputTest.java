package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.lucien.Ray3D;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The tetrahedra TetrahedralGeometryPerformanceTest casts its rays at. That class is tagged, so this checks in the
 * default run that its input is buildable: tet coordinates must be grid aligned at their level (Luciferase-zxgkf).
 */
class TetrahedralGeometryInputTest {

    @Test
    void benchmarkTetrahedraAreBuildableAndTestable() {
        var keys = TetrahedralGeometryPerformanceTest.generateTestTetIndices(new Random(42), 100);

        assertEquals(100, keys.size());
        var direction = new Vector3f(1, 1, 1);
        direction.normalize();
        var ray = new Ray3D(new Point3f(0, 0, 0), direction);
        var hits = 0;
        for (var key : keys) {
            assertTrue(key.getLevel() >= 10 && key.getLevel() <= 14, "level " + key.getLevel());
            if (TetrahedralGeometry.rayIntersectsTetrahedron(ray, key).intersects) {
                hits++;
            }
        }
        assertTrue(hits > 0, "the diagonal ray from the origin passes through the cells the tets sit in");
    }
}
