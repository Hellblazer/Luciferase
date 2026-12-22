package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Node creation for the same entities in an Octree and a Tetree. All the points lie inside one level 10 cube (cell size
 * 2048, coordinates below 1000), so the Octree makes one node and the Tetree one node per Kuhn tetrahedron of that cube
 * that holds a point.
 */
public class NodeCreationComparisonTest {

    private static final int  ENTITY_COUNT = 1000;
    private static final byte LEVEL        = 10;

    @Test
    public void compareNodeCreation() {
        var random = new Random(42);
        List<Point3f> positions = new ArrayList<>();
        for (int i = 0; i < ENTITY_COUNT; i++) {
            positions.add(new Point3f(random.nextFloat() * 1000, random.nextFloat() * 1000, random.nextFloat() * 1000));
        }

        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator());
        for (int i = 0; i < ENTITY_COUNT; i++) {
            octree.insert(positions.get(i), LEVEL, "Entity" + i);
            tetree.insert(positions.get(i), LEVEL, "Entity" + i);
        }

        int cellSize = Constants.lengthAtLevel(LEVEL);
        var cubes = new HashSet<String>();
        var tetrahedra = new HashSet<String>();
        for (var p : positions) {
            var cube = (int) p.x / cellSize + "," + (int) p.y / cellSize + "," + (int) p.z / cellSize;
            cubes.add(cube);
            tetrahedra.add(cube + "," + kuhnType(p));
        }
        assertEquals(1, cubes.size(), "the points were chosen to share one cube");
        assertEquals(6, tetrahedra.size(), "a thousand random points reach all six tetrahedra");

        assertEquals(ENTITY_COUNT, octree.entityCount());
        assertEquals(ENTITY_COUNT, tetree.entityCount());
        assertEquals(cubes.size(), octree.getNodeCount());
        assertEquals(tetrahedra.size(), tetree.getNodeCount());
        assertEquals(Map.of(LEVEL, tetrahedra.size()), tetree.getNodeCountByLevel());
    }

    /**
     * The S0-S5 type of the tetrahedron holding {@code p} in the cube at the origin, from the coordinate ordering. Random
     * floats have no ties, so exactly one ordering holds.
     */
    private static int kuhnType(Point3f p) {
        if (p.x >= p.z && p.z >= p.y) {
            return 0;
        }
        if (p.x >= p.y && p.y >= p.z) {
            return 1;
        }
        if (p.y >= p.x && p.x >= p.z) {
            return 2;
        }
        if (p.y >= p.z && p.z >= p.x) {
            return 3;
        }
        return p.z >= p.y && p.y >= p.x ? 4 : 5;
    }
}
