// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.prism.PrismGeometry;
import com.hellblazer.luciferase.lucien.prism.PrismKey;
import com.hellblazer.luciferase.lucien.pyramid.PyramidCells;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.pyramid.PyramidKey;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import javax.vecmath.Tuple3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code boundedBy} returns the nodes whose whole cell is inside the volume, judged on the shape of the cell: the four
 * vertices of a tetrahedron, the six of a prism, and the cube of a pyramid cell, which is where the pyramid index files
 * positions. Every kind of volume is convex, so a cell is inside one when its vertices are. The oracle scans every node
 * and tests its vertices in {@code double}.
 *
 * @author hal.hildebrand
 */
@Timeout(120)
class BoundedByCellShapeTest {

    enum Index {
        TETREE(1 << 16, 8), PYRAMID(1 << 16, 8), PRISM_UNIT(1, 3), PRISM(16, 3);

        /** Entities are in [0, span) on each axis. */
        private final float span;
        /** The level of cells an eighth of the span wide. */
        private final int   level;

        Index(float span, int level) {
            this.span = span;
            this.level = level;
        }

        AbstractSpatialIndex<?, LongEntityID, String> create() {
            var ids = new SequentialLongIDGenerator();
            return switch (this) {
                case TETREE -> new Tetree<LongEntityID, String>(ids, 100, (byte) 21);
                case PYRAMID -> new PyramidIndex<LongEntityID, String>(ids, 100, (byte) 21);
                case PRISM_UNIT, PRISM -> new Prism<LongEntityID, String>(ids, span, 21);
            };
        }

        /** The vertices of the node's cell. */
        List<Point3f> cell(Object key) {
            return switch (this) {
                case TETREE -> {
                    var tetKey = (TetreeKey<?>) key;
                    if (tetKey.getLevel() == 0) {
                        yield cube(0, 0, 0, Constants.lengthAtLevel((byte) 0));
                    }
                    var vertices = new ArrayList<Point3f>(4);
                    for (var v : Tet.tetrahedron(tetKey).coordinates()) {
                        vertices.add(new Point3f(v.x, v.y, v.z));
                    }
                    yield vertices;
                }
                case PYRAMID -> {
                    var tet = PyramidCells.tetVertices((PyramidKey) key);
                    if (tet != null) {
                        var vertices = new ArrayList<Point3f>(4);
                        for (var v : tet) {
                            vertices.add(new Point3f(v.x, v.y, v.z));
                        }
                        yield vertices;
                    }
                    var anchor = PyramidCells.anchor((PyramidKey) key);
                    yield cube(anchor.x, anchor.y, anchor.z, Constants.lengthAtLevel(((PyramidKey) key).getLevel()));
                }
                case PRISM_UNIT, PRISM -> {
                    var vertices = PrismGeometry.getVertices((PrismKey) key);
                    vertices.forEach(v -> v.scale(span));
                    yield vertices;
                }
            };
        }
    }

    private static List<Point3f> cube(float x, float y, float z, float size) {
        var vertices = new ArrayList<Point3f>(8);
        for (int corner = 0; corner < 8; corner++) {
            vertices.add(new Point3f(x + ((corner & 1) != 0 ? size : 0), y + ((corner & 2) != 0 ? size : 0),
                                     z + ((corner & 4) != 0 ? size : 0)));
        }
        return vertices;
    }

    /** A volume and what being inside it means. */
    private record Case(String name, Spatial volume, Predicate<Point3f> inside) {
    }

    private static Case box(String kind, float x, float y, float z, float ex, float ey, float ez) {
        Predicate<Point3f> inside = p -> p.x >= x && p.x <= x + ex && p.y >= y && p.y <= y + ey && p.z >= z
        && p.z <= z + ez;
        Spatial volume = switch (kind) {
            case "cube" -> new Spatial.Cube(x, y, z, ex);
            case "aabb" -> new Spatial.aabb(x, y, z, x + ex, y + ey, z + ez);
            case "aabtBox" -> new Spatial.aabt.Box(x, y, z, x + ex, y + ey, z + ez);
            case "parallelepiped" -> new Spatial.Parallelepiped(x, y, z, ex, ey, ez);
            default -> throw new IllegalArgumentException(kind);
        };
        return new Case(kind + " " + volume, volume, inside);
    }

    private static Case sphere(float x, float y, float z, float radius) {
        var volume = new Spatial.Sphere(x, y, z, radius);
        return new Case("sphere " + volume, volume, p -> {
            double dx = (double) p.x - x, dy = (double) p.y - y, dz = (double) p.z - z;
            return dx * dx + dy * dy + dz * dz <= (double) radius * radius;
        });
    }

    private static Case tetrahedron(Point3f a, Point3f b, Point3f c, Point3f d) {
        var volume = new Spatial.Tetrahedron(a, b, c, d);
        var corners = new Point3f[] { a, b, c, d };
        return new Case("tetrahedron " + volume, volume, p -> {
            // on the same side of each face as the vertex opposite it, or on the face
            for (int opposite = 0; opposite < 4; opposite++) {
                var f = corners[(opposite + 1) % 4];
                var g = corners[(opposite + 2) % 4];
                var h = corners[(opposite + 3) % 4];
                if (side(f, g, h, p) * side(f, g, h, corners[opposite]) < 0) {
                    return false;
                }
            }
            return true;
        });
    }

    private static double side(Tuple3f a, Tuple3f b, Tuple3f c, Tuple3f p) {
        double ux = (double) b.x - a.x, uy = (double) b.y - a.y, uz = (double) b.z - a.z;
        double vx = (double) c.x - a.x, vy = (double) c.y - a.y, vz = (double) c.z - a.z;
        return (uy * vz - uz * vy) * ((double) p.x - a.x) + (uz * vx - ux * vz) * ((double) p.y - a.y)
        + (ux * vy - uy * vx) * ((double) p.z - a.z);
    }

    private static List<Case> cases(Index kind) {
        var random = new Random(0x5eed);
        var span = kind.span;
        var u = span / 8; // a cell's width, so the faces below lie on faces of cells
        var cases = new ArrayList<Case>();
        for (var box : new String[] { "cube", "aabb", "aabtBox", "parallelepiped" }) {
            cases.add(box(box, 0, 0, 0, 4 * u, 4 * u, 4 * u));
            for (int i = 0; i < 8; i++) {
                var edge = (0.25f + random.nextFloat()) * span;
                var equal = box.equals("cube");
                cases.add(box(box, random.nextFloat() * span / 2, random.nextFloat() * span / 2,
                              random.nextFloat() * span / 2, edge,
                              equal ? edge : (0.25f + random.nextFloat()) * span,
                              equal ? edge : (0.25f + random.nextFloat()) * span));
            }
        }
        // the vertex (2u, 3u, 6u) of a cell lies on this sphere
        cases.add(sphere(0, 0, 0, 7 * u));
        cases.add(sphere(4 * u, 4 * u, 4 * u, 4 * u));
        for (int i = 0; i < 12; i++) {
            cases.add(sphere(random.nextFloat() * span, random.nextFloat() * span, random.nextFloat() * span,
                             (0.25f + random.nextFloat()) * span));
        }
        // cell vertices lie on the slanting face of the first, and the faces of the second are faces of tetrahedra
        cases.add(tetrahedron(new Point3f(0, 0, 0), new Point3f(9 * u, 0, 0), new Point3f(0, 9 * u, 0),
                              new Point3f(0, 0, 9 * u)));
        cases.add(tetrahedron(new Point3f(0, 0, 0), new Point3f(4 * u, 0, 0), new Point3f(4 * u, 4 * u, 0),
                              new Point3f(4 * u, 4 * u, 4 * u)));
        for (int i = 0; i < 12; i++) {
            var x = random.nextFloat() * span / 4;
            var y = random.nextFloat() * span / 4;
            var z = random.nextFloat() * span / 4;
            var e = (1 + 2 * random.nextFloat()) * span;
            cases.add(tetrahedron(new Point3f(x, y, z), new Point3f(x + e, y + random.nextFloat() * u, z),
                                  new Point3f(x, y + e, z + random.nextFloat() * u),
                                  new Point3f(x + random.nextFloat() * u, y, z + e)));
        }
        return cases;
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void boundedByReportsTheNodesWhoseCellsAreInside(Index kind) {
        var index = kind.create();
        var random = new Random(0xcafe);
        for (int i = 0; i < 1500; i++) {
            var position = new Point3f(random.nextFloat() * kind.span, random.nextFloat() * kind.span,
                                       random.nextFloat() * kind.span);
            index.insert(position, (byte) (kind.level + random.nextInt(3)), "e" + i);
        }
        var keys = index.nodes().map(node -> (Object) node.sfcIndex()).collect(Collectors.toList());

        var wrong = new ArrayList<String>();
        var extra = 0;
        var missed = 0;
        var contained = 0;
        for (var volume : cases(kind)) {
            Set<Object> expected = keys.stream()
                                       .filter(key -> kind.cell(key).stream().allMatch(volume.inside()))
                                       .collect(Collectors.toSet());
            Set<Object> actual = index.boundedBy(volume.volume())
                                      .map(node -> (Object) node.sfcIndex())
                                      .collect(Collectors.toSet());
            var tooMany = actual.stream().filter(key -> !expected.contains(key)).count();
            var tooFew = expected.stream().filter(key -> !actual.contains(key)).count();
            if (tooMany + tooFew > 0) {
                wrong.add(volume.name() + ": " + tooMany + " extra, " + tooFew + " missed of " + expected.size());
            }
            extra += tooMany;
            missed += tooFew;
            contained += expected.size();
        }

        assertTrue(contained > 1000, "the volumes hold cells: " + contained);
        assertEquals(List.of(), wrong, extra + " extra, " + missed + " missed");
    }
}
