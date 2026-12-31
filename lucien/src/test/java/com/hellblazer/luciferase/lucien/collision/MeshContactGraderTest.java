// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.collision.CollisionShape.CollisionResult;
import com.hellblazer.luciferase.lucien.collision.MeshContactGrader.Check;
import com.hellblazer.luciferase.lucien.collision.MeshContactGrader.Rule;
import com.hellblazer.luciferase.lucien.collision.MeshContactGrader.Score;
import com.hellblazer.luciferase.lucien.collision.MeshContactScenes.Barrier;
import com.hellblazer.luciferase.lucien.collision.MeshContactScenes.Kind;
import com.hellblazer.luciferase.lucien.collision.MeshContactScenes.Model;
import com.hellblazer.luciferase.lucien.collision.MeshContactScenes.Scene;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3d;
import javax.vecmath.Vector3f;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.IntPredicate;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * That the grader catches what it is there to catch. Faults are planted in the contact of {@code main}
 * ({@link MainMeshContact}), and each is found by the counts it should raise; every count a rule can be faulted on has
 * a fault that raises it. {@code main}'s own point is off the surfaces and its two orders disagree in nearly every
 * contact, so the faults in the point and in the order are planted in {@link #AGREEING}, which has neither fault and is
 * graded as having neither. An answer made from what the maker of a scene knows is graded right in every scene.
 */
@Timeout(60)
class MeshContactGraderTest {

    private static final List<String> OVER = List.of("floor", "floor and solids", "open mesh", "solids shallow",
                                                    "thin wall", "touching");

    private static final Rule MAIN = MainMeshContact::meshVsMesh;

    /**
     * The contact of {@code main} answered from the same side whichever mesh is named first, with its one point where the
     * two surfaces cross.
     */
    private static final Rule AGREEING = (first, second) -> {
        var turned = comesAfter(first, second);
        var result = turned ? MainMeshContact.meshVsMesh(second, first) : MainMeshContact.meshVsMesh(first, second);
        if (!result.collides) {
            return result;
        }
        var crossing = turned ? crossing(second, first) : crossing(first, second);
        var point = crossing == null ? result.contactPoint : crossing;
        var normal = turned ? negated(result.normalFromFirst()) : result.normalFromFirst();
        return CollisionResult.collision(point, normal, result.penetrationDepth, List.of(point));
    };

    private static Score main;
    private static Score agreeing;

    /** What is wrong with a rule, and the counts that must show it. */
    enum Fault {
        FLIPPED_NORMAL(MeshContactGraderTest.changed(r -> contact(r, negated(r.normalFromFirst()), r.penetrationDepth,
                                                                  r.contactManifold)), Check.STILL_OVERLAPPING),
        DOUBLED_DEPTH(MeshContactGraderTest.changed(r -> contact(r, r.normalFromFirst(), 2 * r.penetrationDepth,
                                                                 r.contactManifold)), Check.OVERSTATED, Check.DISTANCE),
        MOVED_POINT(true, MeshContactGraderTest.changedAgreeing(r -> {
            var moved = r.contactManifold.stream().map(p -> new Point3f(p.x + 3, p.y + 3, p.z + 3)).toList();
            return CollisionResult.collision(moved.getFirst(), r.normalFromFirst(), r.penetrationDepth, moved);
        }), Check.OFF_SURFACE),
        TUNNELLED_BODY((first, second) -> {
            var r = MainMeshContact.meshVsMesh(first, second);
            return r.collides ? contact(r, negated(r.normalFromFirst()), r.penetrationDepth + 1.5f * across(first),
                                        r.contactManifold) : r;
        }, Check.TUNNELLED, Check.WRONG_SIDE),
        THROWS((first, second) -> {
            throw new IllegalStateException("planted");
        }, Check.THREW),
        SAYS_NOTHING((first, second) -> CollisionResult.noCollision(), Check.STILL_OVERLAPPING),
        ALWAYS_IN_CONTACT((first, second) -> {
            var r = MainMeshContact.meshVsMesh(first, second);
            return r.collides && r.penetrationDepth > 0.01f ? r : CollisionResult.collision(new Point3f(),
                                                                                           new Vector3f(0, 1, 0), 0.1f);
        }, Check.FALSE_CONTACT),
        ONE_NORMAL_FOR_BOTH_ORDERS(true, MeshContactGraderTest.changedAgreeing(r -> contact(r, new Vector3f(0, 1, 0),
                                                                              r.penetrationDepth, r.contactManifold)),
                                   Check.ORDER),
        FIVE_POINTS(MeshContactGraderTest.changed(r -> contact(r, r.normalFromFirst(), r.penetrationDepth,
                                                               Collections.nCopies(5, r.contactPoint))),
                    Check.BAD_COUNT),
        NO_POINTS(MeshContactGraderTest.changed(r -> contact(r, r.normalFromFirst(), r.penetrationDepth, List.of())),
                  Check.BAD_COUNT),
        SPREAD_POINTS(true, MeshContactGraderTest.changedAgreeing(r -> {
            var p = r.contactPoint;
            return contact(r, r.normalFromFirst(), r.penetrationDepth,
                           List.of(new Point3f(p.x - 1, p.y, p.z), new Point3f(p.x + 1, p.y, p.z)));
        }), Check.SPREAD, Check.OFF_SURFACE),
        HALF_DEPTH(MeshContactGraderTest.changed(r -> contact(r, r.normalFromFirst(), r.penetrationDepth / 2,
                                                              r.contactManifold)), Check.MOVES_MADE),
        FLUNG((first, second) -> {
            var r = MainMeshContact.meshVsMesh(first, second);
            return r.collides ? contact(r, r.normalFromFirst(), r.penetrationDepth + 3 * across(first),
                                        r.contactManifold) : r;
        }, Check.TOO_FAR),
        NO_NUMBER(MeshContactGraderTest.changed(r -> contact(r, r.normalFromFirst(), Float.NaN, r.contactManifold)),
                  Check.NON_FINITE),
        JITTERS((first, second) -> {
            var r = MainMeshContact.meshVsMesh(first, second);
            var at = first.getMeshData().getVertex(0);
            var odd = (Float.floatToIntBits(at.x) ^ Float.floatToIntBits(at.y) ^ Float.floatToIntBits(at.z)) & 1;
            return r.collides && odd == 1 ? contact(r, r.normalFromFirst(), r.penetrationDepth + 0.1f,
                                                    r.contactManifold) : r;
        }, Check.JUMPS),
        NAN_POINT(MeshContactGraderTest.changed(MeshContactGraderTest::nowhere), Check.NON_FINITE),
        NAN_NORMAL_WHEN_SECOND(atAsking(MAIN_RULE, asking -> false, true,
                                        r -> contact(r, new Vector3f(Float.NaN, 0, 0), r.penetrationDepth,
                                                     r.contactManifold)), Check.NON_FINITE),
        NAN_DEPTH_ON_THE_NUDGE(atAsking(MAIN_RULE, asking -> asking == 1, false,
                                        r -> contact(r, r.normalFromFirst(), Float.NaN, r.contactManifold)),
                               Check.NON_FINITE),
        NAN_POINT_ON_A_LATER_MOVE(atAsking(MAIN_RULE, asking -> asking >= 2, false, MeshContactGraderTest::nowhere),
                                  Check.NON_FINITE),
        LONG_NORMAL(MeshContactGraderTest.changed(r -> {
            var twice = new Vector3f(r.normalFromFirst());
            twice.scale(2);
            return contact(r, twice, r.penetrationDepth / 2, r.contactManifold);
        }), Check.BAD_NORMAL),
        NEGATIVE_DEPTH(MeshContactGraderTest.changed(r -> contact(r, negated(r.normalFromFirst()),
                                                                  -r.penetrationDepth, r.contactManifold)),
                       Check.NEGATIVE_DEPTH),
        MOVED_POINT_WHEN_SECOND(true, atAsking((first, second) -> AGREEING.apply(first, second), asking -> false, true,
                                               r -> {
            var moved = r.contactManifold.stream().map(p -> new Point3f(p.x + 3, p.y + 3, p.z + 3)).toList();
            return contact(r, r.normalFromFirst(), r.penetrationDepth, moved);
        }), Check.OFF_SURFACE),
        OVERSHOOT(MeshContactGraderTest.changed(r -> contact(r, r.normalFromFirst(), 1.8f * r.penetrationDepth,
                                                             r.contactManifold)), Check.LONGER_THAN_MAKER);

        private final boolean     onAgreeing;
        private final Made        rules;
        private final List<Check> caughtBy;

        Fault(Rule rule, Check... caughtBy) {
            this(false, scene -> rule, caughtBy);
        }

        Fault(boolean onAgreeing, Rule rule, Check... caughtBy) {
            this(onAgreeing, scene -> rule, caughtBy);
        }

        Fault(Made rules, Check... caughtBy) {
            this(false, rules, caughtBy);
        }

        Fault(boolean onAgreeing, Made rules, Check... caughtBy) {
            this.onAgreeing = onAgreeing;
            this.rules = rules;
            this.caughtBy = List.of(caughtBy);
        }
    }

    /** A rule made anew for each scene. */
    interface Made extends Function<Scene, Rule> {
    }

    private static final Rule MAIN_RULE = MainMeshContact::meshVsMesh;

    /**
     * A rule that answers as {@code base} does but at some of the grader's askings about a scene: those with the body
     * named first that {@code bodyFirst} takes, counted from nought (the first answer, then the nudged one, then one for
     * each later move), and, where {@code bodySecond}, those with the obstacle named first.
     */
    private static Made atAsking(Rule base, IntPredicate bodyFirst, boolean bodySecond,
                                 UnaryOperator<CollisionResult> change) {
        return scene -> {
            var body = new MeshShape[1];
            var asked = new int[] { scene.offset().lengthSquared() > 0 ? -1 : 0 }; // met once before it is moved away
            return (first, second) -> {
                if (body[0] == null) {
                    body[0] = first;
                }
                var result = base.apply(first, second);
                var here = first == body[0] ? bodyFirst.test(asked[0]++) : bodySecond;
                return here && result.collides ? change.apply(result) : result;
            };
        };
    }

    /** The answer with a contact point and a manifold that are no numbers. */
    private static CollisionResult nowhere(CollisionResult r) {
        var none = new Point3f(Float.NaN, Float.NaN, Float.NaN);
        return CollisionResult.collision(none, r.normalFromFirst(), r.penetrationDepth, List.of(none));
    }

    private static Rule changed(UnaryOperator<CollisionResult> change) {
        return changed(MainMeshContact::meshVsMesh, change);
    }

    private static Rule changedAgreeing(UnaryOperator<CollisionResult> change) {
        return (first, second) -> changed(AGREEING, change).apply(first, second);
    }

    private static Rule changed(Rule base, UnaryOperator<CollisionResult> change) {
        return (first, second) -> {
            var result = base.apply(first, second);
            return result.collides ? change.apply(result) : result;
        };
    }

    /** An order of the two meshes that does not come from which is named first. */
    private static boolean comesAfter(MeshShape first, MeshShape second) {
        var a = first.getMeshData();
        var b = second.getMeshData();
        if (a.getTriangleCount() != b.getTriangleCount()) {
            return a.getTriangleCount() > b.getTriangleCount();
        }
        var p = a.getVertex(0);
        var q = b.getVertex(0);
        return p.x != q.x ? p.x > q.x : p.y != q.y ? p.y > q.y : p.z > q.z;
    }

    /** A point where an edge of one mesh passes through a triangle of the other, or nothing. */
    private static Point3f crossing(MeshShape first, MeshShape second) {
        var one = part(first);
        var other = part(second);
        var at = MeshContactOracle.crossing(one, other);
        if (at == null) {
            at = MeshContactOracle.crossing(other, one);
        }
        return at == null ? null : new Point3f((float) at[0], (float) at[1], (float) at[2]);
    }

    private static MeshContactOracle.Part part(MeshShape mesh) {
        var data = mesh.getMeshData();
        var corners = new ArrayList<Point3f>();
        for (var i = 0; i < data.getVertexCount(); i++) {
            corners.add(data.getVertex(i));
        }
        var faces = data.getTriangles().stream().map(t -> new int[] { t.v0, t.v1, t.v2 }).toList();
        return MeshContactOracle.Part.of(corners, faces, new Vector3f());
    }

    private static CollisionResult contact(CollisionResult from, Vector3f normalFromFirst, float depth,
                                           List<Point3f> manifold) {
        return CollisionResult.collision(from.contactPoint, normalFromFirst, depth, manifold);
    }

    private static Vector3f negated(Vector3f normal) {
        var negated = new Vector3f(normal);
        negated.negate();
        return negated;
    }

    private static float across(MeshShape mesh) {
        var bounds = mesh.getAABB();
        return bounds.getMin().distance(bounds.getMax());
    }

    @BeforeAll
    static void gradeTheUnfaulted() {
        main = sum(scene -> MAIN);
        agreeing = sum(scene -> AGREEING);
    }

    private static List<Kind> kinds() {
        return MeshContactScenes.KINDS.stream().filter(k -> OVER.contains(k.name())).toList();
    }

    /** The counts of a rule over the kinds the faults are tried on, together. */
    private static Score sum(Made rules) {
        var sum = new Score();
        for (var kind : kinds()) {
            for (var index = 0; index < 120; index++) {
                var scene = kind.scene(0, index);
                MeshContactGrader.grade(scene, kind.seed(0, index), rules.apply(scene), sum);
            }
        }
        return sum;
    }

    @ParameterizedTest
    @EnumSource(Fault.class)
    void aPlantedFaultIsCaught(Fault fault) {
        var faulted = sum(fault.rules);
        var unfaulted = fault.onAgreeing ? agreeing : main;

        System.out.println(fault + "\n    without " + unfaulted + "\n    with    " + faulted);
        for (var check : fault.caughtBy) {
            assertTrue(check.of(faulted) > 1.1 * check.of(unfaulted) + 20,
                       check + ": " + check.of(unfaulted) + " becomes " + check.of(faulted));
        }
        switch (fault) {
            case FLIPPED_NORMAL -> assertTrue(faulted.right < main.right / 2, "right " + faulted.right);
            case MOVED_POINT, SPREAD_POINTS -> assertEquals(faulted.contacts, faulted.offSurface);
            case THROWS -> assertEquals(faulted.scenes, faulted.threw);
            case SAYS_NOTHING -> {
                assertEquals(0, faulted.moves);
                assertEquals(faulted.overlapping, faulted.stillOverlapping + faulted.tunnelled);
            }
            case ALWAYS_IN_CONTACT -> assertEquals(faulted.scenes - faulted.overlapping, faulted.falseContact);
            case FIVE_POINTS, NO_POINTS -> assertEquals(faulted.contacts, faulted.badCount);
            default -> {
            }
        }
    }

    @Test
    void aPointOnBothSurfacesAndOneContactFromBothSidesAreNotFaulted() {
        assertEquals(0, agreeing.orderDisagrees, agreeing.toString());
        assertTrue(agreeing.contacts > 500 && agreeing.offSurface * 50 < agreeing.contacts, agreeing.toString());
    }

    private static EnumSet<Check> caught() {
        var caught = EnumSet.noneOf(Check.class);
        for (var fault : Fault.values()) {
            caught.addAll(fault.caughtBy);
        }
        return caught;
    }

    @Test
    void everyCountThatCanFaultARuleHasAPlantedFault() {
        assertEquals(EnumSet.allOf(Check.class), caught());
    }

    /**
     * Every number a score keeps is a count a rule can be faulted on, read by a check that a planted fault raises, or is
     * named here as one that is not. A new number with no check fails.
     */
    @Test
    void everyNumberOfAScoreIsCheckedOrAllowed() throws IllegalAccessException {
        var allowed = Set.of("scenes", "overlapping", "right", "contacts", "points", "ties");
        var unchecked = new ArrayList<String>();
        var numbers = 0;
        for (var field : Score.class.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            numbers++;
            if (allowed.contains(field.getName())) {
                continue;
            }
            var score = new Score();
            if (field.getType() == int.class) {
                field.setInt(score, 1);
            } else {
                field.setDouble(score, 1);
            }
            if (caught().stream().noneMatch(check -> check.of(score) > 0)) {
                unchecked.add(field.getName());
            }
        }

        assertEquals(List.of(), unchecked);
        assertEquals(numbers, Score.COLUMNS.split(" ").length, "a number that no row records");
    }

    /**
     * The move back out the maker knows of is a right answer to every scene, and is graded as one: no body tunnelled,
     * sent to a wrong side, left in or moved too far. (Its depth is not the least and it has no manifold, so those
     * counts are not looked at.)
     */
    @Test
    void theMakersOwnAnswerIsRightInEveryScene() {
        var wrong = new ArrayList<String>();
        var overlapping = 0;
        for (var kind : MeshContactScenes.KINDS) {
            var score = MeshContactGrader.grade(kind, 0, MeshContactGraderTest::makers);
            overlapping += score.overlapping;
            if (score.right != score.overlapping || score.falseContact > 0 || score.orderDisagrees > 0
            || score.threw > 0 || score.jumps > 0 || score.longerThanMaker > 0 || score.badNormal > 0
            || score.negativeDepth > 0) {
                wrong.add(kind.name() + ": " + score);
            }
        }

        assertTrue(overlapping > 4000, "scenes in overlap: " + overlapping);
        assertTrue(wrong.isEmpty(), String.join("\n", wrong));
    }

    /** The rule that answers a scene with what is left of the maker's way back. */
    private static Rule makers(Scene scene) {
        var offset = scene.offset();
        var still = MeshContactGrader.parts(scene.obstaclePieces(), offset);
        var pieces = MeshContactGrader.parts(scene.bodyPieces(), offset);
        var way = scene.way().get();
        var start = new Point3f(scene.body().corners().getFirst());
        start.add(offset);
        var body = new MeshShape[1]; // the grader's first question names the body first
        return (first, second) -> {
            if (body[0] == null) {
                body[0] = first;
            }
            var isBody = first == body[0];
            var at = body[0].getMeshData().getVertex(0);
            var moved = new Vector3d(at.x - start.x, at.y - start.y, at.z - start.z);
            if (offset.lengthSquared() > 0 && moved.length() > offset.length() / 2) {
                moved.set(0, 0, 0); // met before it was moved away
            }
            if (!MeshContactOracle.overlap(MeshContactGrader.moved(pieces, moved), still, scene.tolerance())) {
                return CollisionResult.noCollision();
            }
            var left = new Vector3d(way);
            left.sub(moved);
            var depth = (float) left.length();
            left.normalize();
            if (isBody) {
                left.negate();
            }
            return CollisionResult.collision(at, new Vector3f(left), depth);
        };
    }

    // The single checks, on scenes made by hand: a floor at y = 0 over 4 by 4, a unit box, the maker above

    private static final Model FLOOR = Model.of(List.of(new Point3f(-2, 0, -2), new Point3f(2, 0, -2),
                                                        new Point3f(2, 0, 2), new Point3f(-2, 0, 2)),
                                                new int[][] { { 0, 1, 2 }, { 0, 2, 3 } });

    private static Scene onFloor(Model body) {
        return new Scene("hand", body, FLOOR, List.of(body), FLOOR.triangles(), List.of(new Barrier(FLOOR, true)),
                         c -> c.y > 0, () -> new Vector3d(0, 2, 0), false, 5, 1e-4, 1, new Vector3f());
    }

    private static Model unitBox(float x, float y, float z) {
        return MeshContactScenes.box(x, y, z, x + 1, y + 1, z + 1);
    }

    /** What becomes of a box standing here if the rule leaves it where it is. */
    private static Score leftAt(float x, float y, float z) {
        var score = new Score();
        var scene = onFloor(unitBox(x, -0.5f, z));
        var target = y + 0.5f;
        BiFunction<MeshShape, MeshShape, CollisionResult> rule = (first, second) -> {
            var moved = first.getMeshData().getVertex(0).y - (-0.5f);
            var left = target - moved;
            if (Math.abs(left) < 1e-2f) {
                return CollisionResult.noCollision();
            }
            return CollisionResult.collision(new Point3f(), new Vector3f(0, -Math.signum(left), 0), Math.abs(left));
        };
        MeshContactGrader.grade(scene, 1, rule::apply, score);
        return score;
    }

    @Test
    void whereABodyEndsIsToldApart() {
        assertEquals(1, leftAt(0, 0.1f, 0).right, "over the floor");
        assertEquals(1, leftAt(0, -0.25f, 0).stillOverlapping, "through it still");
        assertEquals(1, leftAt(0, -1.6f, 0).tunnelled, "wholly under it");
        assertEquals(1, leftAt(0, 6, 0).tooFar, "far over it");

        var beside = onFloor(unitBox(3, -1.6f, 0));
        var pieces = MeshContactGrader.parts(beside.bodyPieces(), beside.offset());
        var clear = List.of(new double[] { 3.5, 1, 0.5 });
        assertFalse(MeshContactGrader.tunnelled(beside, pieces, List.of(), clear), "below, but past the floor's edge");
        assertFalse(MeshContactGrader.sided(beside, pieces), "and not where the maker put it");
    }

    @Test
    void aBodyWhollyInASolidHasTunnelled() {
        var solid = MeshContactScenes.box(-3, -3, -3, 3, 0, 3);
        var body = unitBox(0, -2, 0);
        var scene = new Scene("hand", body, solid, List.of(body), List.of(solid), List.of(), c -> c.y > 0,
                              () -> new Vector3d(0, 3, 0), false, 5, 1e-4, 1, new Vector3f());
        var score = new Score();

        MeshContactGrader.grade(scene, 1, (first, second) -> CollisionResult.noCollision(), score);

        assertEquals(1, score.tunnelled, score.toString());
    }

    @Test
    void aManifoldPointMustBeOnOrBetweenTheTwoSurfaces() {
        var scene = onFloor(unitBox(0, -0.2f, 0));
        var expected = new float[][] { { 0.5f, 0, 0 }, { 0.5f, -0.1f, 0.5f }, { 1, -0.2f, 1 }, { 0.5f, 0.3f, 0.5f },
                                       { 1.5f, 0, 0.5f }, { 0.5f, -0.5f, 0.5f } };
        var off = new int[] { 0, 0, 0, 2, 2, 2 }; // the last three: over the floor, beside the box, under the box
        for (var i = 0; i < expected.length; i++) {
            var at = new Point3f(expected[i]);
            var score = new Score();

            MeshContactGrader.grade(scene, 1, (first, second) -> {
                var up = first.getMeshData().getTriangleCount() == 2 ? 1 : -1;
                return CollisionResult.collision(at, new Vector3f(0, up, 0), 0.2f);
            }, score);

            assertEquals(off[i], score.offSurface, "at " + at);
        }
    }

    /** The contact point is held to the surfaces as the manifold is: each alone off them is counted. */
    @Test
    void theContactPointIsGradedAsWellAsTheManifold() {
        var on = new Point3f(0.5f, 0, 0);
        var off = new Point3f(0.5f, 0.3f, 0.5f); // over the floor, on neither surface
        var cases = new Point3f[][] { { on, on }, { off, on }, { on, off } }; // contact point, manifold point
        var counted = new int[] { 0, 1, 1 };
        for (var i = 0; i < cases.length; i++) {
            var given = cases[i];
            var score = new Score();

            MeshContactGrader.grade(onFloor(unitBox(0, -0.2f, 0)), 1, (first, second) -> {
                var up = first.getMeshData().getTriangleCount() == 2 ? 1 : -1;
                return CollisionResult.collision(given[0], new Vector3f(0, up, 0), 0.2f, List.of(given[1]));
            }, score);

            // one in each order of the names
            assertEquals(2 * counted[i], score.offSurface, "contact point " + given[0] + " manifold " + given[1]);
        }
    }

    /** Depth, normal, contact point or manifold: any part that is no number, or no finite one, is counted. */
    @ParameterizedTest
    @ValueSource(strings = { "nothing", "depth NaN", "depth infinite", "normal", "point", "manifold", "far point" })
    void anAnswerWithAPartThatIsNoNumberIsCounted(String spoiled) {
        var score = new Score();
        var fine = new Point3f(0.5f, 0, 0.5f);
        var none = new Point3f(0.5f, Float.NaN, 0.5f);

        MeshContactGrader.grade(onFloor(unitBox(0, -0.2f, 0)), 1, (first, second) -> {
            var up = first.getMeshData().getTriangleCount() == 2 ? 1f : -1f;
            var normal = new Vector3f(spoiled.equals("normal") ? Float.NaN : 0, up, 0);
            var depth = spoiled.equals("depth NaN") ? Float.NaN
                                                    : spoiled.equals("depth infinite") ? Float.POSITIVE_INFINITY : 0.2f;
            var point = spoiled.equals("point") ? none : fine;
            var other = spoiled.equals("manifold") ? none
                                                   : spoiled.equals("far point") ? new Point3f(
                                                   Float.NEGATIVE_INFINITY, 0, 0) : fine;
            return CollisionResult.collision(point, normal, depth, List.of(fine, other));
        }, score);

        assertEquals(spoiled.equals("nothing") ? 0 : 1, score.nonFinite, spoiled + ": " + score);
    }

    @Test
    void theOracleHasNoPointThatIsNoNumberInASolid() {
        var box = unitBox(0, 0, 0);
        var part = MeshContactOracle.Part.of(box.corners(), box.faces(), new Vector3f());
        var none = new double[] { Double.NaN, 0.5, 0.5 };

        assertTrue(part.contains(new double[] { 0.5, 0.5, 0.5 }, 0), "the middle is in");
        assertFalse(part.contains(none, 0));
        assertFalse(part.distance(none) <= 0);
    }

    /** A box as far into a wall from one side as from the other: a nudge may choose between the two ways out. */
    @Test
    void anotherWayOutOfTheSameLengthIsNotAJump() {
        var wall = Model.of(List.of(new Point3f(0, -2, -2), new Point3f(0, 2, -2), new Point3f(0, 2, 2),
                                    new Point3f(0, -2, 2)), new int[][] { { 0, 1, 2 }, { 0, 2, 3 } });
        var body = MeshContactScenes.box(-0.5f, -0.5f, -0.5f, 0.5f, 0.5f, 0.5f);
        var scene = new Scene("hand", body, wall, List.of(body), wall.triangles(), List.of(), c -> true,
                              () -> new Vector3d(1, 0, 0), false, 5, 1e-4, 1, new Vector3f());
        var asked = new int[1];
        for (var depth : new float[] { 0.501f, 0.8f }) {
            var score = new Score();
            asked[0] = 0;
            // every other question about the pair in this order is answered the other way
            MeshContactGrader.grade(scene, 1, (first, second) -> {
                if (first.getMeshData().getTriangleCount() != 12) {
                    return CollisionResult.collision(new Point3f(), new Vector3f(1, 0, 0), depth);
                }
                var way = asked[0]++ == 0 ? 1 : -1;
                return CollisionResult.collision(new Point3f(), new Vector3f(way, 0, 0), way > 0 ? 0.501f : depth);
            }, score);

            assertEquals(depth == 0.501f ? 1 : 0, score.ties, "other way " + depth + ": " + score);
            assertEquals(depth == 0.501f ? 0 : 1, score.jumps, "other way " + depth + ": " + score);
        }
    }
}
