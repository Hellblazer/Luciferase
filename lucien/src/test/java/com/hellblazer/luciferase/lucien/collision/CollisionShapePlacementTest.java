package com.hellblazer.luciferase.lucien.collision;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Matrix3f;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * A shape saved by {@link CollisionShape#savePlacement} goes back exactly where it was, which translating it back does
 * not do for every value.
 *
 * @author hal.hildebrand
 */
class CollisionShapePlacementTest {

    /** Values that lose bits in float arithmetic when moved by {@link #DELTA} and moved back. */
    private static final Point3f  AT    = new Point3f(100.1f, 100.3f, 100.7f);
    private static final Vector3f DELTA = new Vector3f(200, 200, 200);

    enum Kind {
        SPHERE, BOX, ORIENTED_BOX, CAPSULE, MESH, CONVEX_HULL, HEIGHTMAP;

        CollisionShape make() {
            return switch (this) {
                case SPHERE -> new SphereShape(AT, 5.1f);
                case BOX -> new BoxShape(AT, 3.1f, 4.3f, 5.7f);
                case ORIENTED_BOX -> {
                    var turn = new Matrix3f();
                    turn.rotZ(0.3f);
                    yield new OrientedBoxShape(AT, new Vector3f(3.1f, 4.3f, 5.7f), turn);
                }
                case CAPSULE -> new CapsuleShape(new Point3f(100.1f, 97.3f, 100.7f),
                                                 new Point3f(100.9f, 103.3f, 101.1f), 2.1f);
                case MESH -> {
                    var mesh = new TriangleMeshData();
                    for (var corner : corners()) {
                        mesh.addVertex(corner);
                    }
                    mesh.addTriangle(0, 1, 2);
                    mesh.addTriangle(0, 1, 3);
                    mesh.addTriangle(0, 2, 3);
                    mesh.addTriangle(1, 2, 3);
                    yield new MeshShape(AT, mesh);
                }
                case CONVEX_HULL -> new ConvexHullShape(AT, List.of(new Point3f(0.1f, 0.3f, 0.7f),
                                                                  new Point3f(3.3f, 0.1f, 0.1f),
                                                                  new Point3f(0.1f, 3.7f, 0.3f),
                                                                  new Point3f(0.3f, 0.1f, 3.9f)));
                case HEIGHTMAP -> new HeightmapShape(AT, new float[][] { { 1.1f, 2.3f }, { 3.7f, 4.9f } }, 2.1f);
            };
        }

        private static List<Point3f> corners() {
            return List.of(new Point3f(100.1f, 100.3f, 100.7f), new Point3f(103.3f, 100.1f, 100.1f),
                           new Point3f(100.1f, 103.7f, 100.3f), new Point3f(100.3f, 100.1f, 103.9f));
        }
    }

    /** Where the shape is, as far as it says: its position, its box and the points furthest in a few directions. */
    private static List<Object> placement(CollisionShape shape) {
        var said = new ArrayList<>();
        said.add(shape.getPosition());
        said.add(shape.getAABB());
        for (var x = -1; x <= 1; x++) {
            for (var y = -1; y <= 1; y++) {
                for (var z = -1; z <= 1; z++) {
                    if (x != 0 || y != 0 || z != 0) {
                        said.add(shape.getSupport(new Vector3f(x, y * 1.01f, z * 1.02f)));
                    }
                }
            }
        }
        return said;
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aSavedPlacementIsPutBackExactly(Kind kind) {
        var shape = kind.make();
        var before = placement(shape);
        var translatedBack = kind.make();
        translatedBack.translate(DELTA);
        var back = new Vector3f(DELTA);
        back.negate();
        translatedBack.translate(back);
        assertNotEquals(before, placement(translatedBack), "translating back is not exact for these values");

        var putBack = shape.savePlacement();
        shape.translate(DELTA);
        assertNotEquals(before, placement(shape), "moved");
        putBack.run();

        assertEquals(before, placement(shape));
    }
}
