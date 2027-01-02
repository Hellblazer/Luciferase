// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.lucien.collision.SolidFixtures.Case;
import com.hellblazer.luciferase.lucien.collision.SolidFixtures.Mesh;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3d;
import java.lang.management.ManagementFactory;
import javax.vecmath.Point3f;
import java.util.Arrays;
import java.util.Collections;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link MeshSolids} against what each mesh is known to enclose, on fixed seeds, with the probes of the design's third
 * review: garbage (M1), lattice strips (H1), buildings (K4), further kinds (K1) and damaged buildings (G4).
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MeshSolidsTest {

    /** How many of the places asked about are read wrongly. */
    private static int wrong(Case c, MeshSolids solids) {
        var wrong = 0;
        var asked = 0;
        for (var p : c.ask()) {
            if (solids.distance(p) <= c.clear()) {
                continue;
            }
            asked++;
            if (solids.inside(p) != c.solid().test(p)) {
                wrong++;
            }
        }
        assertThat(asked).as("places asked about in %s", c.name()).isGreaterThan(c.ask().size() / 2);
        return wrong;
    }

    private static int wrong(Case c) {
        var solids = MeshSolids.of(c.mesh());
        assertThat(solids.fallback()).as(c.name()).isEqualTo(MeshSolids.Fallback.NONE);
        return wrong(c, solids);
    }

    static Stream<Case> named() {
        return SolidFixtures.named().stream();
    }

    @ParameterizedTest
    @MethodSource("named")
    void namedShapeReadsAsBuilt(Case c) {
        assertThat(wrong(c)).as("places read wrongly in %s", c.name()).isZero();
    }

    @Test
    void randomBoxesReadAsTheirUnion() {
        for (var seed = 0; seed < 150; seed++) {
            var c = SolidFixtures.randomBoxes(seed);
            assertThat(wrong(c)).as("places read wrongly in %s", c.name()).isZero();
        }
    }

    @ParameterizedTest
    @CsvSource({ "house, 100, 20", "thick, 100, 30", "tall, 100, 30", "beams, 100, 30", "tables, 100, 30" })
    void buildingReadsAsItsPieces(String kind, int from, int count) {
        var total = 0;
        for (var seed = from; seed < from + count; seed++) {
            total += wrong(SolidFixtures.building(kind, seed));
        }
        // house 113 is read wrongly in 5 places, as by the design's own harness
        assertThat(total).as("places read wrongly over %s", kind).isLessThanOrEqualTo(kind.equals("house") ? 5 : 0);
    }

    @ParameterizedTest
    @ValueSource(strings = { "once-row", "hinge", "prism-end", "prism-sunk", "prism-narrow", "tets", "tets-mixed",
                             "minus-zero" })
    void furtherKindReadsAsBuilt(String kind) {
        for (var seed = 1; seed <= 20; seed++) {
            assertThat(wrong(SolidFixtures.further(kind, seed))).as("places read wrongly in %s %d", kind, seed).isZero();
        }
    }

    /**
     * The kinds the design still reads wrongly in places (T2 record of revision 3): the ceilings are what was measured on
     * these seeds, equal to the design's own harness but for the fins, where it is worse. A higher count is a
     * regression.
     */
    @ParameterizedTest
    @CsvSource({ "once-3, 163", "once-4, 287", "once-blob, 74", "tets-once, 84", "walls-turned, 62",
                 "walls-turned-1e4, 62", "walls-turned-1e5, 62", "fins-5, 37", "fins-12, 107", "fins-30, 123" })
    void furtherKindIsReadNoWorseThanMeasured(String kind, int ceiling) {
        var total = 0;
        for (var seed = 1; seed <= 40; seed++) {
            total += wrong(SolidFixtures.further(kind, seed));
        }
        assertThat(total).as("places read wrongly over %s", kind).isLessThanOrEqualTo(ceiling);
    }

    @Test
    void eachOfManyHollowsInOneSolidIsAHollow() {
        var mesh = new Mesh().box(0, 0, 0, 12, 12, 12);
        for (var x = 0; x < 6; x++) {
            for (var y = 0; y < 6; y++) {
                for (var z = 0; z < 6; z++) {
                    mesh.box(2 * x + .5, 2 * y + .5, 2 * z + .5, 2 * x + 1.5, 2 * y + 1.5, 2 * z + 1.5);
                }
            }
        }
        var solids = MeshSolids.of(mesh.data());
        assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.NONE);
        for (var x = 0; x < 6; x++) {
            for (var y = 0; y < 6; y++) {
                for (var z = 0; z < 6; z++) {
                    var in = new Point3d(2 * x + 1.1, 2 * y + .9, 2 * z + 1.2);
                    assertThat(solids.inside(in)).as("in the hollow at %s", in).isFalse();
                    var wall = new Point3d(2 * x + .2, 2 * y + .9, 2 * z + 1.2);
                    assertThat(solids.inside(wall)).as("in the wall at %s", wall).isTrue();
                }
            }
        }
    }

    @Test
    void distanceIsToTheNearestTriangleOfTheMeshAsGiven() {
        var r = new Random(17);
        var cases = List.of(SolidFixtures.randomBoxes(3), SolidFixtures.further("fins-12", 2),
                            SolidFixtures.further("walls-turned-1e4", 3), SolidFixtures.building("tables", 4));
        for (var c : cases) {
            var solids = MeshSolids.of(c.mesh());
            var mesh = c.mesh();
            for (var p : c.ask().subList(0, 100)) {
                var far = new Point3d(p.x + 20 * r.nextGaussian(), p.y + 20 * r.nextGaussian(),
                                      p.z + 20 * r.nextGaussian());
                for (var q : List.of(p, far)) {
                    assertThat(solids.distance(q)).as("distance from %s in %s", q, c.name())
                                                  .isCloseTo(byEveryTriangle(mesh, q),
                                                             org.assertj.core.data.Offset.offset(1e-6));
                }
            }
        }
    }

    private static double byEveryTriangle(TriangleMeshData mesh, Point3d p) {
        var best = Double.POSITIVE_INFINITY;
        var at = new double[] { p.x, p.y, p.z };
        var nearest = new double[3];
        for (var t : mesh.getTriangles()) {
            var nine = new double[9];
            var k = 0;
            for (var v : new int[] { t.v0, t.v1, t.v2 }) {
                var corner = mesh.getVertex(v);
                nine[k++] = corner.x;
                nine[k++] = corner.y;
                nine[k++] = corner.z;
            }
            Tris.closest(at, nine, nearest);
            best = Math.min(best, Math.sqrt(Tris.distance2(at, nearest)));
        }
        return best;
    }

    /** A corner far off leaves the index no room to tell the rest apart: it may cost time, never the answer. */
    @ParameterizedTest
    @ValueSource(floats = { 1e9f, 1e20f, 3e38f })
    void strayCornerDoesNotChangeTheDistance(float stray) {
        var mesh = new Mesh();
        for (var i = 0; i < 20; i++) {
            for (var j = 0; j < 20; j++) {
                var y = .01 * Math.sin(i * j);
                mesh.quad(mesh.corner(i / 20.0, y, j / 20.0), mesh.corner((i + 1) / 20.0, y, j / 20.0),
                          mesh.corner((i + 1) / 20.0, y, (j + 1) / 20.0), mesh.corner(i / 20.0, y, (j + 1) / 20.0),
                          false);
            }
        }
        // in the plane y = z, which the places asked about are off to one side of
        mesh.triangle(mesh.corner(0, 0, 0), mesh.corner(1, 0, 0), mesh.corner(stray, stray, stray));
        var data = mesh.data();
        var solids = MeshSolids.of(data);
        var r = new Random(11);
        for (var i = 0; i < 300; i++) {
            var p = new Point3d(r.nextDouble(), -.045, r.nextDouble());
            var distance = solids.distance(p);
            assertThat(distance).as("from %s", p).isGreaterThanOrEqualTo(.03);
            assertThat(distance).as("from %s", p).isCloseTo(byEveryTriangle(data, p),
                                                            org.assertj.core.data.Offset.offset(1e-12));
        }
    }

    @Test
    void queriesFromManyThreadsAnswerAsOne() throws Exception {
        var c = SolidFixtures.further("fins-30", 7);
        var solids = MeshSolids.of(c.mesh());
        Callable<List<Double>> ask = () -> c.ask()
                                            .stream()
                                            .map(p -> solids.inside(p) ? -solids.distance(p) : solids.distance(p))
                                            .toList();
        var alone = ask.call();
        var pool = Executors.newFixedThreadPool(8);
        try {
            for (var each : pool.invokeAll(Collections.nCopies(32, ask))) {
                assertThat(each.get()).isEqualTo(alone);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void cornerThatIsNotFiniteIsRefused() {
        for (var bad : new float[] { Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY }) {
            var data = new TriangleMeshData();
            data.addVertex(new Point3f(0, 0, 0));
            data.addVertex(new Point3f(1, bad, 0));
            data.addVertex(new Point3f(0, 1, 0));
            data.addTriangle(0, 1, 2);
            assertThatThrownBy(() -> MeshSolids.of(data)).isInstanceOf(IllegalArgumentException.class);
        }
        var solids = MeshSolids.of(new Mesh().box(0, 0, 0, 1, 1, 1).data());
        assertThatThrownBy(() -> solids.inside(new Point3d(Double.NaN, 0, 0)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> solids.distance(new Point3d(0, Double.POSITIVE_INFINITY, 0)))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void meshWithNothingInItEnclosesNothing() {
        var empty = MeshSolids.of(new TriangleMeshData());
        assertThat(empty.fallback()).isEqualTo(MeshSolids.Fallback.NONE);
        assertThat(empty.inside(new Point3d())).isFalse();
        assertThat(empty.distance(new Point3d())).isInfinite();

        var flat = new Mesh();
        flat.triangle(flat.corner(0, 0, 0), flat.corner(1, 0, 0), flat.corner(2, 0, 0));
        var line = MeshSolids.of(flat.data());
        assertThat(line.fallback()).isEqualTo(MeshSolids.Fallback.NONE);
        assertThat(line.solids()).isZero();
        assertThat(line.inside(new Point3d(1, 0, 0))).isFalse();
        assertThat(line.distance(new Point3d(1, 1, 0))).isEqualTo(1.0);
    }

    // ---- the budget

    @Test
    void meshOverItsBudgetIsTakenAsOpenSheetsAndThatIsLogged() {
        var mesh = new Mesh().box(0, 0, 0, 2, 2, 2).data();
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(MeshSolids.class);
        var seen = new ListAppender<ILoggingEvent>();
        seen.start();
        logger.addAppender(seen);
        try {
            for (var budget : List.of(new Budget(1_000, 1), new Budget(0, 0))) {
                seen.list.clear();
                var solids = MeshSolids.of(mesh, budget);
                assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.OVER_BUDGET);
                assertThat(solids.solids()).isZero();
                assertThat(solids.inside(new Point3d(1, 1, 1))).isFalse();
                assertThat(solids.distance(new Point3d(1, 1, 1))).isEqualTo(1.0);
                assertThat(seen.list).singleElement()
                                     .satisfies(e -> assertThat(e.getLevel()).isEqualTo(Level.WARN));
            }
        } finally {
            logger.detachAppender(seen);
        }
        assertThat(MeshSolids.of(mesh).inside(new Point3d(1, 1, 1))).isTrue();
    }

    /**
     * Triangles in one plane on one side, each inside the next: a piece between two of them is covered by every larger
     * one. The pieces are few and the list of what covers them grows as the square of the triangles, which ran a large
     * mesh out of heap while it was within both its limits.
     */
    @Test
    void whatCoversThePiecesIsCountedToo() {
        var mesh = new Mesh();
        var a = mesh.corner(-1, 0, 0);
        var b = mesh.corner(1, 0, 0);
        for (var i = 0; i < 100; i++) {
            mesh.triangle(a, b, mesh.corner(0, 1000 + i, 0));
        }
        var limit = Budget.forTriangles(100);
        assertThat(MeshSolids.of(mesh.data(), limit).fallback()).as("%s", limit).isEqualTo(MeshSolids.Fallback.NONE);

        var small = new Budget(1_000, limit.stepLimit());
        var solids = MeshSolids.of(mesh.data(), small);
        assertThat(solids.fallback()).as("%s", small).isEqualTo(MeshSolids.Fallback.OVER_BUDGET);
        assertThat(small.pieces()).isLessThan(1_000);
        assertThat(small.coverings()).isGreaterThan(small.coveringLimit());
    }

    /** Pieces are what fills the heap, so their limit stops growing with the mesh. */
    // ---- each list that only the steps bounded, held to a small limit on a mesh that is read without one

    @Test
    void pairsOfAlikeCornersAreCounted() {
        var mesh = new Mesh(); // slivers on one long side far off, whose tips are within that side's rounding
        int a = mesh.corner(1e6, 0, 0), b = mesh.corner(1e6, 1, 0);
        for (var i = 0; i < 300; i++) {
            mesh.triangle(a, b, mesh.corner((i % 20) * 4e-4, (i / 20) * 4e-4, 0));
        }
        assertHeldTo(mesh, Budget.Listed.PAIRS, 10_000);
    }

    @Test
    void cornersThatCutSidesAreCounted() {
        assertHeldTo(pagesWithCornersOnTheSpine(10, 20, true), Budget.Listed.CUTS, 50);
    }

    @Test
    void cornersOfLongRingsAreCounted() {
        assertHeldTo(pagesWithCornersOnTheSpine(10, 50, false), Budget.Listed.CORNERS, 100);
    }

    @Test
    void regionsReachedFromEvenOnesAreCounted() {
        assertHeldTo(new Mesh().box(0, 0, 0, 4, 4, 4).box(0, 0, 0, 6, 4, 4), Budget.Listed.REACHES, 1); // welded: one body
    }

    @Test
    void bodiesThatHoldABodyAreCounted() {
        var mesh = new Mesh(); // five boxes one inside the next: the innermost is held by four
        for (var i = 0; i < 5; i++) {
            mesh.box(i, i, i, 11 - i, 11 - i, 11 - i);
        }
        assertHeldTo(mesh, Budget.Listed.HOLDERS, 3);
    }

    /**
     * A ball in a tilted tube: the boxes of the tube's long slanted triangles take in the whole ball, so every triangle of
     * the ball is near some hundred of the tube's. Those are listed for one triangle at a time and let go; a list of all
     * of them grows with the ball times the tube.
     */
    @Test
    void trianglesNearThoseOfAHoldingBodyAreNotAllKept() {
        var data = SolidFixtures.ballInATiltedTube(20, 0.5).data(); // a ball of 760 triangles in a tube of 256
        var budget = Budget.forTriangles(data.getTriangleCount()).limit(Budget.Listed.TOUCHES, 256);
        var solids = MeshSolids.of(data, budget);
        assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.NONE);
        assertThat(budget.listed(Budget.Listed.TOUCHES)).isBetween(1L, 256L);
        assertBallIsAHollowOfTheTube(solids);
    }

    @Test
    @Tag("performance")
    void largeBallInATiltedTubeIsWorkedOut() {
        // 134,936 triangles and 16,856,000 near pairs, which was once over a cap of 16,000,000 on the list of them all
        var solids = MeshSolids.of(SolidFixtures.ballInATiltedTube(260, 0.5).data());
        assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.NONE);
        assertBallIsAHollowOfTheTube(solids);
    }

    private static void assertBallIsAHollowOfTheTube(MeshSolids solids) {
        assertThat(solids.solids()).isEqualTo(1);
        assertThat(solids.inside(new Point3d(0, 0, 0))).as("in the ball").isFalse();
        assertThat(solids.inside(new Point3d(1.4, -1.4, 0))).as("between ball and tube").isTrue();
        assertThat(solids.inside(new Point3d(2.8, -2.8, 0))).as("outside the tube").isFalse();
    }

    /** Legitimate lists grow with the mesh: each list's cap is a flat part and a part for each triangle. */
    @ParameterizedTest
    @CsvSource({ "PAIRS, 8000000, 16", "CUTS, 4000000, 4", "CORNERS, 1000000, 6", "REACHES, 4000000, 32",
                 "HOLDERS, 8000000, 32", "TOUCHES, 4000000, 1" })
    void listCapsGrowWithTheMesh(Budget.Listed what, long flat, long perTriangle) {
        assertThat(Budget.forTriangles(0).limitOf(what)).isEqualTo(flat);
        assertThat(Budget.forTriangles(1_000_000).limitOf(what)).isEqualTo(flat + 1_000_000 * perTriangle);
        assertThat(Budget.forTriangles(1_000_000).again().limitOf(what)).isEqualTo(flat + 1_000_000 * perTriangle);
    }

    @Test
    void pairCapTakesALargeJitteredMeshAndNotSliversAllAlike() {
        // measured: a sphere of 1,477,480 jittered triangles lists 9,180,702 pairs
        assertThat(Budget.forTriangles(1_477_480).limitOf(Budget.Listed.PAIRS)).isGreaterThan(2 * 9_180_702L);
        // 10,000 slivers all alike, filled up to 50,000 triangles, would list 49,995,000
        assertThat(Budget.forTriangles(50_000).limitOf(Budget.Listed.PAIRS)).isLessThan(49_995_000L / 5);
    }

    /**
     * A side between two corners of a cut side is cut where that is, and what is noted there counts too: here most of the
     * cuts are noted so, on a side that two triangles have and that corners off any open side lie on.
     */
    @Test
    void cutsCarriedToASideWithinACutSideAreCounted() {
        var mesh = new Mesh();
        int a = mesh.corner(0, 0, 0), b = mesh.corner(1, 0, 0);
        mesh.triangle(a, b, mesh.corner(.5, -50, 0)); // the long side, open
        int c = mesh.corner(.1, 0, 0), d = mesh.corner(.9, 0, 0);
        mesh.triangle(c, d, mesh.corner(.5, 50, 10)).triangle(d, c, mesh.corner(.5, 50, -10)); // the side within it
        for (var j = 0; j < 20; j++) { // and corners along it, each the middle of a fan
            var x = .15 + .035 * j;
            int m = mesh.corner(x, 0, 0), p = mesh.corner(x, -1, 100 + j), q = mesh.corner(x + .01, 1, 100 + j),
                    r = mesh.corner(x - .01, 0, 101 + j);
            mesh.triangle(m, p, q).triangle(m, q, r).triangle(m, r, p);
        }
        assertHeldTo(mesh, Budget.Listed.CUTS, 35);
    }

    /** 25,000 loose triangles and a closed box beside them, all {@code at} from the origin; and then some strays. */
    private static Mesh looseAndABox(double at, String strays) {
        var mesh = SolidFixtures.loose(new Mesh().box(at - 50, at - 50, at - 50, at - 40, at - 40, at - 40), 25_000,
                                       at);
        switch (strays) {
            case "none" -> {
            }
            case "one" -> SolidFixtures.stray(mesh, 2e6, 0, 0);
            case "offset" -> SolidFixtures.stray(mesh, -1e6, 0, 0);
            case "several" -> {
                SolidFixtures.stray(mesh, 2e4, 0, 0);
                SolidFixtures.stray(mesh, 0, 1e6, 0);
                SolidFixtures.stray(mesh, -1e7, -1e7, 0);
                SolidFixtures.stray(mesh, 0, 0, 1e9);
                SolidFixtures.stray(mesh, 3e30, -3e30, 1e30);
            }
            default -> throw new IllegalArgumentException(strays);
        }
        return mesh;
    }

    /** Build the mesh, which is to be read as the one box, and give how many bytes this thread allocated to do so. */
    private static long allocatedToBuildTheBox(Mesh mesh, double at) {
        var data = mesh.data();
        var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        var before = threads.getCurrentThreadAllocatedBytes();
        var solids = MeshSolids.of(data);
        var allocated = threads.getCurrentThreadAllocatedBytes() - before;
        assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.NONE);
        assertThat(solids.solids()).isEqualTo(1);
        assertThat(solids.inside(new Point3d(at - 45, at - 45, at - 45))).isTrue();
        assertThat(solids.inside(new Point3d(at - 35, at - 45, at - 45))).isFalse();
        return allocated;
    }

    /**
     * A few triangles very far off take nearly all of any grid over the mesh, and once left the rest in one cell of it,
     * each put among all the others. Work is told here by what is allocated, which does not turn on how fast the host
     * is: with strays it is no more than twice what it is without. What is allocated is still a figure of the host's JVM,
     * so the bound runs with the performance tests.
     */
    @ParameterizedTest
    @Tag("performance")
    @CsvSource({ "one, 0", "several, 0", "offset, 1000000" })
    void strayTrianglesDoNotMakeTheBuildQuadratic(String strays, double at) {
        allocatedToBuildTheBox(looseAndABox(at, "none"), at); // once, for what is allocated the first time only
        var without = allocatedToBuildTheBox(looseAndABox(at, "none"), at);
        var with = allocatedToBuildTheBox(looseAndABox(at, strays), at);
        assertThat(with).as("bytes allocated; without strays " + without).isLessThan(2 * without);
    }

    @Test
    @Tag("performance")
    void strayTriangleCostsLittleTime() {
        MeshSolids.of(looseAndABox(0, "none").data());
        var without = millisToBuild(looseAndABox(0, "none"));
        var with = millisToBuild(looseAndABox(0, "one"));
        assertThat(with).as("ms; without the stray " + without).isLessThan(2 * without + 1_000);
    }

    private static long millisToBuild(Mesh mesh) {
        var data = mesh.data();
        var start = System.nanoTime();
        MeshSolids.of(data);
        return (System.nanoTime() - start) / 1_000_000;
    }

    /**
     * Each corner's box in the index has its own tolerance about it: without that, a search from a corner of small
     * tolerance passes by one of wider tolerance that reaches it. This noisy house lists 874 pairs of alike corners; with
     * the boxes drawn in to their corners it lists 813.
     */
    @Test
    void aCornerIsFoundFromOneWhoseToleranceIsNarrower() {
        var data = SolidFixtures.noisyHouse(2, 1L, 2, 0).mesh();
        var budget = Budget.forTriangles(data.getTriangleCount());
        assertThat(MeshSolids.of(data, budget).fallback()).isEqualTo(MeshSolids.Fallback.NONE);
        assertThat(budget.listed(Budget.Listed.PAIRS)).isEqualTo(874);
    }

    /**
     * Two corners of open sides are alike where on each axis they are within the wider of their two tolerances, which
     * may be the one's on one axis and the other's on the next: then neither is within the other's own. This noisy house
     * lists 480 pairs; searched for only within each corner's own tolerance it lists 477.
     */
    @Test
    void aPairAlikeOnlyByBothItsTolerancesIsFound() {
        var data = SolidFixtures.noisyHouse(2, 3L, 4, 0).mesh();
        var budget = Budget.forTriangles(data.getTriangleCount());
        assertThat(MeshSolids.of(data, budget).fallback()).isEqualTo(MeshSolids.Fallback.NONE);
        assertThat(budget.listed(Budget.Listed.PAIRS)).isEqualTo(480);
    }

    /**
     * A corner may cut a side by the rounding of the side's ends, which can be more than its own: a side is searched
     * about by that too. This noisy house has 14 solids; searched about by the corners' tolerances alone it has 15.
     */
    @Test
    void aSideIsSearchedAboutByTheRoundingOfItsEnds() {
        var solids = MeshSolids.of(SolidFixtures.noisyHouse(5, 208L, 2, 2).mesh());
        assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.NONE);
        assertThat(solids.solids()).isEqualTo(14);
    }

    /**
     * A side finds the corners that may cut it in an index of each corner with twice its tolerance about it, as a corner
     * is found by the wider of its own and the side's. This noisy house has 7 solids; with the corners in that index as
     * points it has 6.
     */
    @Test
    void aSideFindsACornerByThatCornersToleranceToo() {
        var solids = MeshSolids.of(SolidFixtures.noisyHouse(2, 11L, 2, 0).mesh());
        assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.NONE);
        assertThat(solids.solids()).isEqualTo(7);
    }

    /**
     * The allowance by place is for a region with a corner far off. A sheet both ways round whose corners are a few
     * float steps off has none, and is allowed the rounding of its worst triangle all over: by place, each of these
     * reads as holding something.
     */
    @Test
    void aNoisySheetWithNoCornerFarOffHoldsNothing() {
        for (var at : new int[][] { { 1, 4, 2, 1, 1 }, { 2, 1, 1, 0, 2 }, { 2, 1, 2, 1, 0 } }) {
            var solids = MeshSolids.of(noisyDoubleSheet(at[0], at[1], at[2], at[3], at[4]));
            assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.NONE);
            assertThat(solids.solids()).as("sheet %s", Arrays.toString(at)).isZero();
        }
    }

    /**
     * A grid of n by n squares and another over it the other way round, on corners of its own {@code apart} float steps
     * higher, every coordinate off by up to {@code ulps} steps; flat, or tilted.
     */
    private static TriangleMeshData noisyDoubleSheet(int n, int ulps, int apart, int tilted, long seed) {
        var random = new Random(seed);
        var data = new TriangleMeshData();
        var layer = new int[2][n + 1][n + 1];
        for (var s = 0; s < 2; s++) {
            for (var i = 0; i <= n; i++) {
                for (var j = 0; j <= n; j++) {
                    float x = 10f * i / n, z = 10f * j / n;
                    var c = new float[] { x, tilted == 0 ? 3 : .3f * x + .2f * z, z };
                    for (var k = 0; k < s * apart; k++) {
                        c[1] = Math.nextUp(c[1]);
                    }
                    for (var a = 0; a < 3; a++) {
                        var m = random.nextInt(2 * ulps + 1) - ulps;
                        for (; m > 0; m--) {
                            c[a] = Math.nextUp(c[a]);
                        }
                        for (; m < 0; m++) {
                            c[a] = Math.nextDown(c[a]);
                        }
                    }
                    layer[s][i][j] = data.addVertex(new Point3f(c[0], c[1], c[2]));
                }
            }
        }
        for (var i = 0; i < n; i++) {
            for (var j = 0; j < n; j++) {
                var f = layer[0];
                data.addTriangle(f[i][j], f[i + 1][j], f[i + 1][j + 1]);
                data.addTriangle(f[i][j], f[i + 1][j + 1], f[i][j + 1]);
                var b = layer[1];
                data.addTriangle(b[i][j], b[i + 1][j + 1], b[i + 1][j]);
                data.addTriangle(b[i][j], b[i][j + 1], b[i + 1][j + 1]);
            }
        }
        return data;
    }

    /**
     * Two faces on one rim, a float step or two apart inside, some ten thousand triangles: a region as thin as that is
     * found out face by face, and every face against every other is more steps than the build has. It is still taken as
     * thin, and the box beside it as solid.
     */
    @ParameterizedTest
    @CsvSource({ "1, true", "2, true", "1, false" })
    void aThinLensDoesNotCostTheBoxBesideIt(int steps, boolean slanted) {
        var data = lens(72, steps, slanted);
        var at = data.getVertexCount();
        for (var i = 0; i < 8; i++) {
            data.addVertex(new Point3f((i & 1) == 0 ? 0 : 10, (i & 2) == 0 ? 0 : 10, (i & 4) == 0 ? 0 : 10));
        }
        for (var f : new int[][] { { 0, 2, 3, 1 }, { 4, 5, 7, 6 }, { 0, 1, 5, 4 }, { 2, 6, 7, 3 }, { 0, 4, 6, 2 },
                                   { 1, 3, 7, 5 } }) {
            data.addTriangle(at + f[0], at + f[1], at + f[2]);
            data.addTriangle(at + f[0], at + f[2], at + f[3]);
        }
        var solids = MeshSolids.of(data);
        assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.NONE);
        assertThat(solids.solids()).isEqualTo(1);
        assertThat(solids.inside(new Point3d(5, 5, 5))).isTrue();
    }

    /**
     * A thin region with one thick place in it is not thin. Its faces there come late, after the allowance for lines
     * through the whole of it is gone, and are found by asking each face for what is beside it.
     */
    @Test
    void aThinLensWithOneThickPlaceHoldsSomething() {
        var solids = MeshSolids.of(lens(72, 1, true, .1f));
        assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.NONE);
        assertThat(solids.solids()).isEqualTo(1);
        var x = 600 + 300 * 70 / 72.0;
        assertThat(solids.inside(new Point3d(x - .01, x - .01 + .05, 300 * 70 / 72.0 - .01))).isTrue();
    }

    /**
     * Where the faces of a thin region are long triangles that all lie across one another, what is beside a face is most
     * of the region too: that region is given up as thin, and the build goes on. Nothing has decided it, and that is said.
     * Two fans on one rim, the middle of one a float step up.
     */
    @Test
    void aThinRegionOfTrianglesAcrossOneAnotherIsGivenUpAlone() {
        var n = 16_000;
        var data = new TriangleMeshData();
        var under = data.addVertex(new Point3f(600, 600, 0));
        var over = data.addVertex(new Point3f(600, Math.nextUp(600f), 0));
        var rim = new int[n];
        for (var i = 0; i < n; i++) {
            var turn = 2 * Math.PI * i / n;
            var x = (float) (600 + 150 * Math.cos(turn));
            rim[i] = data.addVertex(new Point3f(x, x, (float) (150 * Math.sin(turn))));
        }
        for (var i = 0; i < n; i++) {
            var j = (i + 1) % n;
            data.addTriangle(under, rim[i], rim[j]);
            data.addTriangle(over, rim[j], rim[i]);
        }
        var solids = MeshSolids.of(data);
        assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.OVER_BUDGET);
        assertThat(solids.solids()).isZero();
    }

    /**
     * A box standing on a thin plate of long strips, no face between them, is one region with the plate. It is not thin,
     * and a face of the box would show it; come to only after the region is given up on, it does not. The region reads as
     * holding nothing, which depends on the order of the triangles, and that is said.
     */
    @Test
    void aRegionGivenUpOnWithoutBeingDecidedIsReported() {
        var boxLast = MeshSolids.of(boxOnThinPlate(1000, .5f, false));
        assertThat(boxLast.solids()).isZero();
        assertThat(boxLast.fallback()).isEqualTo(MeshSolids.Fallback.OVER_BUDGET);

        var boxFirst = MeshSolids.of(boxOnThinPlate(1000, .5f, true));
        assertThat(boxFirst.solids()).isEqualTo(1);
        assertThat(boxFirst.fallback()).isEqualTo(MeshSolids.Fallback.NONE);
    }

    /**
     * A sphere whose angles are worked out in float does not close at its seam, and resting near the origin it is not
     * matched there. Bodies of a few of its triangles are then placed against one of tens of thousands of pieces. Looking
     * for the piece a place lies on ends at the first. Looking for the nearest instead, the build did not end in minutes,
     * and with each triangle measured counted it was over its budget.
     */
    @ParameterizedTest
    @ValueSource(floats = { 1, 5 })
    void aFloatSphereOpenAtItsSeamIsBuiltWithinItsBudget(float bottom) {
        var solids = MeshSolids.of(floatSphere(48, 64, 1, bottom));
        assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.NONE);
        assertThat(solids.solids()).isEqualTo(1);
    }

    /**
     * Whether a body comes within reach of a place is asked while building, for one body against another, and what it
     * costs is the triangles measured. The first within reach ends the search.
     */
    @Test
    void askingWhetherABodyIsWithinReachIsChargedForEachTriangleMeasured() {
        var sides = 100;
        var vertices = new double[sides + 2][];
        vertices[sides] = new double[] { 0, 1, 0 }; // the apex
        vertices[sides + 1] = new double[3];
        var faces = new int[2 * sides][];
        for (var i = 0; i < sides; i++) {
            var turn = 2 * Math.PI * i / sides;
            vertices[i] = new double[] { (float) Math.cos(turn), 0, (float) Math.sin(turn) };
            faces[2 * i] = new int[] { sides, (i + 1) % sides, i };
            faces[2 * i + 1] = new int[] { sides + 1, i, (i + 1) % sides };
        }
        var cone = new Cells(vertices, faces, Budget.forTriangles(faces.length), false).bodies.get(0);

        var on = Budget.forTriangles(faces.length);
        assertThat(cone.within(new double[] { 0, 1, 0 }, 1e-6, on)).isTrue();
        assertThat(on.steps()).isEqualTo(1);

        // on the axis, in the box of every side and on none of them
        var off = Budget.forTriangles(faces.length);
        assertThat(cone.within(new double[] { 0, .5, 0 }, 1e-6, off)).isFalse();
        assertThat(off.steps()).isEqualTo(sides);
    }

    /**
     * Weighing a region goes through the turns about it and the faces it goes on in, and both are charged. The second can
     * be long where the first is short, and it is gone through again each time the region is weighed again.
     */
    @Test
    void weighingARegionIsChargedForEachFaceItGoesOnIn() {
        var vertices = new double[][] { { 0, 0, 0 }, { 1, 0, 0 }, { 0, 1, 0 }, { 0, 0, 1 } };
        var faces = new int[][] { { 0, 2, 1 }, { 0, 1, 3 }, { 0, 3, 2 }, { 1, 2, 3 } };
        var budget = Budget.forTriangles(faces.length);
        var cells = new Cells(vertices, faces, budget, false);
        var body = cells.bodies.get(0);
        var covering = new Covering(cells, body, null, null, null);
        covering.odd = new boolean[body.regions];

        var before = budget.steps();
        covering.weigh(0, Map.of(), Map.of(), Map.of(), Map.of(0, Set.of(0, 1)), new BitSet());
        assertThat(budget.steps() - before).as("no turns, two faces gone on in, and one").isEqualTo(3);
    }

    /** A sphere resting on {@code y = bottom}, angles and sines taken in float as graphics code takes them. */
    private static TriangleMeshData floatSphere(int sectors, int rings, float radius, float bottom) {
        var data = new TriangleMeshData();
        var id = new int[rings + 1][sectors + 1];
        for (var i = 0; i <= rings; i++) {
            var down = (float) Math.PI * i / rings;
            var sin = (float) Math.sin(down);
            for (var j = 0; j <= sectors; j++) {
                var round = 2f * (float) Math.PI * j / sectors;
                var p = new Point3f(radius * sin * (float) Math.cos(round), radius - radius * (float) Math.cos(down),
                                    radius * sin * (float) Math.sin(round));
                p.add(new Point3f(0, bottom, 0));
                id[i][j] = data.addVertex(p);
            }
        }
        for (var i = 0; i < rings; i++) {
            for (var j = 0; j < sectors; j++) {
                data.addTriangle(id[i][j], id[i + 1][j], id[i + 1][j + 1]);
                data.addTriangle(id[i][j], id[i + 1][j + 1], id[i][j + 1]);
            }
        }
        return data;
    }

    /**
     * A slanted plate whose two faces share their rim and are a float step apart, made of long strips, and a box of
     * {@code height} standing on the middle of it, where the plate's upper face is left out.
     */
    private static TriangleMeshData boxOnThinPlate(int strips, float height, boolean boxFirst) {
        var along = new float[] { 0, .45f, .55f, 1 };
        var data = new TriangleMeshData();
        var id = new int[2][along.length][strips + 1];
        for (var s = 0; s < 2; s++) {
            for (var i = 0; i < along.length; i++) {
                for (var j = 0; j <= strips; j++) {
                    var rim = i == 0 || j == 0 || i == along.length - 1 || j == strips;
                    float x = 600 + along[i] * 300, z = along[i] * 300 + 300f * j / strips;
                    var y = s == 1 && !rim ? Math.nextUp(x) : x;
                    id[s][i][j] = s == 1 && rim ? id[0][i][j] : data.addVertex(new Point3f(x, y, z));
                }
            }
        }
        int i0 = 1, j0 = strips / 2;
        var base = new int[] { id[1][i0][j0], id[1][i0 + 1][j0], id[1][i0 + 1][j0 + 1], id[1][i0][j0 + 1] };
        var up = new int[4];
        var rise = height / (float) Math.sqrt(2);
        for (var k = 0; k < 4; k++) {
            var v = data.getVertex(base[k]);
            up[k] = data.addVertex(new Point3f(v.x - rise, v.y + rise, v.z));
        }
        var plate = new ArrayList<int[]>();
        for (var s = 0; s < 2; s++) {
            for (var i = 0; i < along.length - 1; i++) {
                for (var j = 0; j < strips; j++) {
                    if (s == 1 && i == i0 && j == j0) {
                        continue;
                    }
                    int p = id[s][i][j], q = id[s][i + 1][j], e = id[s][i + 1][j + 1], f = id[s][i][j + 1];
                    plate.add(s == 1 ? new int[] { p, e, q } : new int[] { p, q, e });
                    plate.add(s == 1 ? new int[] { p, f, e } : new int[] { p, e, f });
                }
            }
        }
        var box = new ArrayList<int[]>(List.of(new int[] { up[0], up[2], up[1] }, new int[] { up[0], up[3], up[2] }));
        for (var k = 0; k < 4; k++) {
            int b0 = base[k], b1 = base[(k + 1) % 4], u0 = up[k], u1 = up[(k + 1) % 4];
            box.add(new int[] { b0, u1, b1 });
            box.add(new int[] { b0, u0, u1 });
        }
        for (var t : boxFirst ? box : plate) {
            data.addTriangle(t[0], t[1], t[2]);
        }
        for (var t : boxFirst ? plate : box) {
            data.addTriangle(t[0], t[1], t[2]);
        }
        return data;
    }

    /**
     * Two faces of n by n squares, 300 across, that share their rim and are {@code steps} float steps of y apart inside;
     * flat, or at 45 degrees.
     */
    private static TriangleMeshData lens(int n, int steps, boolean slanted) {
        return lens(n, steps, slanted, 0);
    }

    /** The same, the corner of the upper face two squares in from its far corner raised by {@code bump}. */
    private static TriangleMeshData lens(int n, int steps, boolean slanted, float bump) {
        var data = new TriangleMeshData();
        var id = new int[2][n + 1][n + 1];
        for (var s = 0; s < 2; s++) {
            for (var i = 0; i <= n; i++) {
                for (var j = 0; j <= n; j++) {
                    float x = 600 + 300f * i / n, z = 300f * j / n;
                    var y = slanted ? x : 700f;
                    var rim = i == 0 || j == 0 || i == n || j == n;
                    for (var k = 0; k < s * steps && !rim; k++) {
                        y = Math.nextUp(y);
                    }
                    if (s == 1 && i == n - 2 && j == n - 2) {
                        y += bump;
                    }
                    id[s][i][j] = s == 1 && rim ? id[0][i][j] : data.addVertex(new Point3f(x, y, z));
                }
            }
        }
        for (var i = 0; i < n; i++) {
            for (var j = 0; j < n; j++) {
                var f = id[0];
                data.addTriangle(f[i][j], f[i + 1][j], f[i + 1][j + 1]);
                data.addTriangle(f[i][j], f[i + 1][j + 1], f[i][j + 1]);
                var b = id[1];
                data.addTriangle(b[i][j], b[i + 1][j + 1], b[i + 1][j]);
                data.addTriangle(b[i][j], b[i][j + 1], b[i + 1][j + 1]);
            }
        }
        return data;
    }

    /**
     * The search for alike corners goes about a corner of wide tolerance by what that exceeds the narrowest by, so it is
     * given corners up to about twice the widest tolerance off. Only those within the widest are charged for: two wide
     * corners cost as many steps one and a half tolerances apart, where the index gives them, as two apart.
     */
    @Test
    void aCornerFartherThanTheWidestToleranceIsNotChargedFor() {
        var tolerance = 2 * (double) Math.ulp(1024f);
        assertThat(stepsForWideCornersApart(1.5 * tolerance)).isEqualTo(stepsForWideCornersApart(2 * tolerance));
    }

    /** Two triangles far from the origin, a corner of each {@code gap} apart, and one near it, which is narrow. */
    private static long stepsForWideCornersApart(double gap) {
        var mesh = new Mesh();
        mesh.triangle(mesh.corner(1024, 1024, 1024), mesh.corner(1280, 1024, 1024), mesh.corner(1024, 1280, 1024));
        var x = 1280 + gap;
        mesh.triangle(mesh.corner(x, 1024, 1024), mesh.corner(x + 256, 1024, 1280), mesh.corner(x, 1024, 1280));
        mesh.triangle(mesh.corner(.125, .125, .125), mesh.corner(.25, .125, .125), mesh.corner(.125, .25, .125));
        var budget = Budget.forTriangles(3);
        assertThat(MeshSolids.of(mesh.data(), budget).fallback()).isEqualTo(MeshSolids.Fallback.NONE);
        return budget.steps();
    }

    /**
     * A corner inside a sheet is searched for as a point, and found by a corner of an open side that comes before it
     * only from its own side of the search: the pair is listed from there.
     */
    @Test
    void aPairIsListedThatOnlyTheLaterOfItsTwoFinds() {
        var mesh = new Mesh();
        int c = mesh.corner(1, 1, 1), e = mesh.corner(2, 1, 1), n = mesh.corner(1, 2, 1);
        int w = mesh.corner(0, 1, 1), s = mesh.corner(1, 0, 1);
        mesh.triangle(c, e, n);
        mesh.triangle(c, n, w);
        mesh.triangle(c, w, s);
        mesh.triangle(c, s, e);
        var x = 1 - (double) Math.ulp(.5f);
        mesh.triangle(mesh.corner(x, 1, 1), mesh.corner(x, 1.25, 2), mesh.corner(x - .25, 1, 2));
        var budget = Budget.forTriangles(5);
        assertThat(MeshSolids.of(mesh.data(), budget).fallback()).isEqualTo(MeshSolids.Fallback.NONE);
        assertThat(budget.listed(Budget.Listed.PAIRS)).isEqualTo(1);
    }

    /**
     * Every triangle on one side: what the side holds is gone through once, and costs what is charged for it, however
     * many other sides there are. A map kept from that side and cleared for each of the others took 88 s to give up on
     * this mesh, against 10 s.
     */
    @Test
    @Tag("performance")
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aFanOnOneSideGivesUpInTimeItsBudgetAllows() {
        var mesh = new TriangleMeshData();
        mesh.addVertex(new Point3f(0, 0, 0));
        mesh.addVertex(new Point3f(0, 1, 0));
        var n = 40_000;
        for (var i = 0; i < n; i++) {
            mesh.addVertex(new Point3f((float) Math.cos(i * 6.28 / n), .5f, (float) Math.sin(i * 6.28 / n)));
            mesh.addTriangle(0, 1, 2 + i);
        }
        var start = System.nanoTime();
        assertThat(MeshSolids.of(mesh).fallback()).isEqualTo(MeshSolids.Fallback.OVER_BUDGET);
        assertThat((System.nanoTime() - start) / 1e9).as("seconds").isLessThan(30);
    }

    /** A box with nothing in it, its corners crossed, is met by nothing and stops nothing else from being found. */
    @Test
    void aBoxWithNothingInItIsMetByNothing() {
        var low = new double[40][];
        var high = new double[40][];
        for (var i = 0; i < 40; i++) {
            low[i] = new double[] { i, 0, 0 };
            high[i] = new double[] { i + .5, 1, 1 };
        }
        low[7] = new double[] { Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY };
        high[7] = new double[] { Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY };
        var found = new IntList();
        new Boxes(low, high).meeting(new double[] { -1e30, -1e30, -1e30 }, new double[] { 1e30, 1e30, 1e30 }, found::add);
        assertThat(found.size()).isEqualTo(39);
    }

    /** Pages round a line, each with a side of its own along it or all with one, and small triangles' corners on it. */
    private static Mesh pagesWithCornersOnTheSpine(int pages, int corners, boolean sidesOfTheirOwn) {
        var mesh = new Mesh();
        int a = mesh.corner(0, 0, 0), b = mesh.corner(1, 0, 0);
        for (var i = 0; i < pages; i++) {
            var turn = 6.2 * i / pages;
            if (sidesOfTheirOwn) {
                var out = .5 * (i + 1) / pages;
                a = mesh.corner(-out, 0, 0);
                b = mesh.corner(1 + out, 0, 0);
            }
            mesh.triangle(a, b, mesh.corner(.5, 50 * Math.cos(turn), 50 * Math.sin(turn)));
        }
        for (var j = 0; j < corners; j++) {
            var x = (j + .5) / corners;
            mesh.triangle(mesh.corner(x, 0, 0), mesh.corner(x, 100 + j * 1e-3, -100),
                          mesh.corner(x, 100 + j * 1e-3, -101));
        }
        return mesh;
    }

    private static void assertHeldTo(Mesh mesh, Budget.Listed what, long limit) {
        var data = mesh.data();
        var free = Budget.forTriangles(data.getTriangleCount());
        assertThat(MeshSolids.of(data, free).fallback()).isEqualTo(MeshSolids.Fallback.NONE);
        assertThat(free.listed(what)).as("entries without a limit").isGreaterThan(limit);
        var held = Budget.forTriangles(data.getTriangleCount()).limit(what, limit);
        assertThat(MeshSolids.of(data, held).fallback()).isEqualTo(MeshSolids.Fallback.OVER_BUDGET);
        assertThat(held.listed(what)).isLessThanOrEqualTo(limit);
    }

    @Test
    void pieceLimitHasACeiling() {
        assertThat(Budget.forTriangles(50_000).pieceLimit())
            .isEqualTo(Budget.PIECE_FLOOR + 50_000 * Budget.PIECES_PER_TRIANGLE);
        for (var triangles : new int[] { 100_000, 10_000_000, Integer.MAX_VALUE }) {
            var limit = Budget.forTriangles(triangles);
            assertThat(limit.pieceLimit()).isEqualTo(4_000_000);
            assertThat(limit.coveringLimit()).isEqualTo(4 * limit.pieceLimit());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void faultInTheBuildIsAnsweredAsOpenSheetsAndThatIsLogged(boolean overflow) {
        var faulty = new Budget(1_000_000, 1_000_000) {
            @Override
            void steps(long more) {
                if (overflow) {
                    throw new StackOverflowError("planted");
                }
                throw new IllegalStateException("planted");
            }
        };
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(MeshSolids.class);
        var seen = new ListAppender<ILoggingEvent>();
        seen.start();
        logger.addAppender(seen);
        try {
            var solids = MeshSolids.of(new Mesh().box(0, 0, 0, 2, 2, 2).data(), faulty);
            assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.FAULT);
            assertThat(solids.solids()).isZero();
            assertThat(solids.inside(new Point3d(1, 1, 1))).isFalse();
            assertThat(solids.distance(new Point3d(1, 1, 1))).isEqualTo(1.0);
            assertThat(seen.list).singleElement().satisfies(e -> assertThat(e.getLevel()).isEqualTo(Level.ERROR));
        } finally {
            logger.detachAppender(seen);
        }
    }

    @Test
    void stripThatCrossesItselfAllOverIsAnsweredAsOpenSheets() {
        var mesh = SolidFixtures.latticeStrip(500, 77);
        var budget = Budget.forTriangles(mesh.getTriangleCount());
        var solids = MeshSolids.of(mesh, budget);
        assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.OVER_BUDGET);
        assertThat(budget.pieces()).isGreaterThan(Budget.PIECE_FLOOR);
        var r = new Random(5);
        for (var i = 0; i < 100; i++) {
            var p = new Point3d(7 * r.nextDouble(), 7 * r.nextDouble(), 7 * r.nextDouble());
            assertThat(solids.inside(p)).isFalse();
            assertThat(solids.distance(p)).isLessThan(2);
        }
    }

    @Test
    @Tag("performance")
    void stripThatCrossesItselfAllOverIsBuiltInTime() {
        for (var triangles : new int[] { 500, 10_000 }) {
            var mesh = SolidFixtures.latticeStrip(triangles, 77);
            var start = System.nanoTime();
            var solids = MeshSolids.of(mesh);
            var seconds = (System.nanoTime() - start) / 1e9;
            assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.OVER_BUDGET);
            assertThat(seconds).as("seconds for %d triangles", triangles).isLessThan(triangles == 500 ? 2 : 20);
        }
    }

    @ParameterizedTest
    @CsvSource({ "bricks, 8", "loose, 8", "jumbled, 8" })
    void damagedBuildingIsWorkedOutWithinItsBudget(String kind, int n) {
        var mesh = SolidFixtures.damaged(kind, n, 5);
        var budget = Budget.forTriangles(mesh.getTriangleCount());
        var solids = MeshSolids.of(mesh, budget);
        assertThat(solids.fallback()).as("%s: %s", kind, budget).isEqualTo(MeshSolids.Fallback.NONE);
        assertThat(solids.solids()).isPositive();
    }

    /**
     * These 400 boxes, welded as given, use less than half of each limit. That is not a margin every mesh has: welded to
     * itself everywhere by the matching, as a building with noisy corners is, a smaller mesh can use all of both.
     */
    @Test
    void largeMeshThatIsMuchCutStaysWellWithinItsBudget() {
        var mesh = new Mesh();
        var r = new Random(3);
        for (var i = 0; i < 400; i++) { // boxes packed on a small grid, welded to one another, one triangle gone
            int x = r.nextInt(7), y = r.nextInt(7), z = r.nextInt(7);
            mesh.box(x, y, z, x + 1 + r.nextInt(3), y + 1 + r.nextInt(3), z + 1 + r.nextInt(3));
        }
        mesh.triangles.remove(mesh.triangles.size() / 2);
        var data = mesh.data();
        var budget = Budget.forTriangles(data.getTriangleCount());
        var solids = MeshSolids.of(data, budget);
        assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.NONE);
        var limit = Budget.forTriangles(data.getTriangleCount());
        assertThat(budget.pieces()).isPositive().isLessThan(limit.pieceLimit() / 2);
        assertThat(budget.steps()).isPositive().isLessThan(limit.stepLimit() / 2);
    }

    /**
     * Corners a float step apart are not welded, so no solid is whole until corners are matched, and sides cut then weld
     * the solids of a building to one another: every one is cut wherever two of them meet, which is more than the budget
     * holds, and the building was answered as holding nothing. It is to be read no worse than the same house with its
     * corners exact.
     */
    @ParameterizedTest
    @CsvSource({ "16, 0, 0", "16, 2, 0", "16, 0, 1", "16, 2, 1", "16, 0, 5" })
    void noisyBuildingIsReadNotGivenUp(int rooms, long seed, int holes) {
        var exact = wrong(SolidFixtures.noisyHouse(rooms, seed, 0, holes));
        var noisy = wrong(SolidFixtures.noisyHouse(rooms, seed, 1, holes));
        assertThat(noisy).isLessThanOrEqualTo(exact);
        assertThat(exact).as("places read wrongly of 600 with exact corners").isLessThanOrEqualTo(12);
    }

    @Test
    void sameMeshIsTheSameWorkAndTheSameAnswers() {
        var c = SolidFixtures.further("fins-30", 7);
        var first = Budget.forTriangles(c.mesh().getTriangleCount());
        var second = Budget.forTriangles(c.mesh().getTriangleCount());
        var a = MeshSolids.of(c.mesh(), first);
        var b = MeshSolids.of(c.mesh(), second);
        assertThat(second.pieces()).isEqualTo(first.pieces()).isPositive();
        assertThat(second.steps()).isEqualTo(first.steps()).isPositive();
        for (var p : c.ask()) {
            assertThat(b.inside(p)).isEqualTo(a.inside(p));
        }
    }

    // ---- no mesh makes the build throw or go on for ever

    static List<String> garbage() {
        return SolidFixtures.GARBAGE;
    }

    @ParameterizedTest
    @MethodSource("garbage")
    void garbageIsAnsweredWithoutAFault(String kind) {
        try (var watchdog = new Watchdog()) {
            for (var seed = 1; seed <= 300; seed++) {
                var mesh = SolidFixtures.garbage(kind, seed);
                var solids = watchdog.run(60, kind + " seed " + seed, () -> MeshSolids.of(mesh));
                assertThat(solids.fallback()).as("%s seed %d", kind, seed).isNotEqualTo(MeshSolids.Fallback.FAULT);
                assertThat(solids.distance(new Point3d(1, 1, 1))).as("%s seed %d", kind, seed).isFinite();
                solids.inside(new Point3d(1, 1, 1));
            }
        }
    }

    /** With nothing to measure the mesh by, the index must still be given places it can hold. */
    @ParameterizedTest
    @CsvSource({ "33, 0", "1000, 0", "100, 1", "100, -3.5" })
    void trianglesAllAtOnePointEncloseNothing(int triangles, float at) {
        var mesh = new Mesh();
        var point = new Point3f(at, at, at);
        for (var i = 0; i < triangles; i++) {
            mesh.triangle(mesh.apart(point), mesh.apart(point), mesh.apart(point));
        }
        var solids = Watchdog.within(60, triangles + " triangles at one point", () -> MeshSolids.of(mesh.data()));
        assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.NONE);
        assertThat(solids.solids()).isZero();
        assertThat(solids.inside(new Point3d(at, at, at))).isFalse();
        assertThat(solids.distance(new Point3d(at, at, at))).isZero();
        assertThat(solids.distance(new Point3d(at + 3, at, at))).isEqualTo(3.0);
    }

    /**
     * A corner that cuts two sides of a triangle enters both: the ring folds there and the fold is taken out. Kept to
     * one side only, the triangle's ring differs from its neighbours' and the box is left open.
     */
    @Test
    void cornerCutsBothSidesOfAFold() {
        var far = 16_777_216f; // the floats after it are two apart
        var solids = MeshSolids.of(SolidFixtures.shaken(new Random(4), far));
        assertThat(solids.inside(new Point3d(far + 8, far + 8, far + 8))).isTrue();
    }

    /**
     * Seed 1000802 of the critic's probe M1: corners a few last places apart, where a side's cuts name one another. With
     * a corner let into a cut side more than once the build does not end.
     */
    @Test
    void cornerEntersACutSideOnce() {
        var solids = Watchdog.within(60, "seed 1000802",
                                     () -> MeshSolids.of(SolidFixtures.garbage("tiny", 1_000_802)));
        assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.NONE);
    }
}
