package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.Ray3D;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Matrix3f;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@link CollisionShape#copy copy} of a shape is exactly the shape it copies, and a shape saved by
 * {@link CollisionShape#savePlacement} goes back exactly where it was, which translating it back does not do for every
 * value.
 *
 * @author hal.hildebrand
 */
public class CollisionShapePlacementTest {

    /** Values that lose bits in float arithmetic when moved by {@link #DELTA} and moved back. */
    private static final Point3f  AT    = new Point3f(100.1f, 100.3f, 100.7f);
    private static final Vector3f DELTA = new Vector3f(200, 200, 200);

    /** Every kind of shape, made round a point. The capsule's two constructors are both here. */
    public enum Kind {
        SPHERE, BOX, ORIENTED_BOX, CAPSULE, VERTICAL_CAPSULE, MESH, CONVEX_HULL, HEIGHTMAP;

        /** A shape of this kind whose box holds {@code at}. */
        public CollisionShape make(Point3f at) {
            return switch (this) {
                case SPHERE -> new SphereShape(at, 5.1f);
                case BOX -> new BoxShape(at, 3.1f, 4.3f, 5.7f);
                case ORIENTED_BOX -> {
                    var turn = new Matrix3f();
                    turn.rotZ(0.3f);
                    yield new OrientedBoxShape(at, new Vector3f(3.1f, 4.3f, 5.7f), turn);
                }
                case CAPSULE -> new CapsuleShape(new Point3f(at.x, at.y - 3.1f, at.z),
                                                 new Point3f(at.x + 0.8f, at.y + 3.3f, at.z + 0.4f), 2.1f);
                case VERTICAL_CAPSULE -> new CapsuleShape(at, 6.3f, 2.1f);
                case MESH -> {
                    // the mesh is given round its own origin: the shape puts it where it says
                    var mesh = new TriangleMeshData();
                    for (var corner : corners()) {
                        mesh.addVertex(corner);
                    }
                    mesh.addTriangle(0, 1, 2);
                    mesh.addTriangle(0, 1, 3);
                    mesh.addTriangle(0, 2, 3);
                    mesh.addTriangle(1, 2, 3);
                    yield new MeshShape(at, mesh);
                }
                case CONVEX_HULL -> new ConvexHullShape(at, corners());
                case HEIGHTMAP -> new HeightmapShape(new Point3f(at.x - 1, at.y - 1, at.z - 1),
                                                     new float[][] { { 1.1f, 2.3f }, { 3.7f, 4.9f } }, 2.1f);
            };
        }

        private static List<Point3f> corners() {
            return List.of(new Point3f(-2.1f, -2.3f, -2.7f), new Point3f(3.3f, 0.1f, 0.1f),
                           new Point3f(0.1f, 3.7f, 0.3f), new Point3f(0.3f, 0.1f, 3.9f));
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
        switch (shape) {
            case CapsuleShape capsule -> said.addAll(List.of(capsule.getEndpoint1(), capsule.getEndpoint2(),
                                                             capsule.getHeight(), capsule.getRadius()));
            case MeshShape mesh -> {
                var data = mesh.getMeshData();
                for (var i = 0; i < data.getVertexCount(); i++) {
                    said.add(new Point3f(data.getVertex(i)));
                }
                said.add(data.getBounds());
            }
            case ConvexHullShape hull -> {
                said.addAll(hull.getVertices());
                hull.getFaces().forEach(face -> said.add(new Vector3f(face.normal)));
            }
            default -> {
            }
        }
        return said;
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aCopyIsExactlyTheShapeItCopies(Kind kind) {
        var shape = kind.make(AT);
        assertEquals(placement(shape), placement(shape.copy()), "as made");

        shape.translate(DELTA);
        var before = placement(shape);
        var copy = shape.copy();
        assertEquals(before, placement(copy), "once moved");

        copy.translate(DELTA);
        assertEquals(before, placement(shape), "and moving the copy leaves the shape where it is");
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aMovedShapeIsHitWhereItNowIs(Kind kind) {
        var shape = kind.make(AT);
        // a line down through this point passes inside a shape of every kind; not straight down, which a capsule's test
        // does not take along its own axis
        var through = new Point3f(AT.x + 0.4f, AT.y + 0.4f, AT.z + 0.4f);
        var above = new Point3f(through.x + 3, through.y + 50, through.z + 2);
        var down = new Vector3f(-3, -50, -2);
        assertTrue(shape.intersectRay(new Ray3D(above, new Vector3f(down))).intersects, "hit where it is");

        shape.translate(DELTA);
        above.add(DELTA);

        assertTrue(shape.intersectRay(new Ray3D(above, new Vector3f(down))).intersects, "the same ray, moved with it");
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aSavedPlacementIsPutBackExactly(Kind kind) {
        var shape = kind.make(AT);
        var before = placement(shape);
        var translatedBack = kind.make(AT);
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
