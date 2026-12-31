// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.collision.CollisionShape.CollisionResult;
import com.hellblazer.luciferase.lucien.collision.MeshContactOracle.Part;
import com.hellblazer.luciferase.lucien.collision.MeshContactScenes.Kind;
import com.hellblazer.luciferase.lucien.collision.MeshContactScenes.Model;
import com.hellblazer.luciferase.lucien.collision.MeshContactScenes.Scene;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3d;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;

/**
 * Grades a mesh contact rule over {@link MeshContactScenes}. An answer is judged by moving the first mesh as it says and
 * asking {@link MeshContactOracle} about the convex pieces the meshes are made of, never by the code under test. Where a
 * body ought to be is what the maker of the scene says, never what its shape or its present place suggests.
 * <p>
 * The rule is asked, up to {@value #MOVES} times in turn, about the meshes as it has left them, until the pieces are
 * clear of one another or it reports no contact. Any answer with a part that is no number ends the scene: a depth, a
 * normal, a contact point or a manifold point, whether it is the first answer, the one with the names the other way
 * round, the one to the nudged body or one for a later move. Where a scene starts in overlap it ends in exactly one of:
 * <ul>
 * <li>threw: the rule threw</li>
 * <li>non-finite: it answered with a part that is no number, or no finite one</li>
 * <li>tunnelled: a piece of the body is wholly past a barrier of the scene, or wholly inside a solid</li>
 * <li>still overlapping: the pieces are still in one another</li>
 * <li>wrong side: clear, but not where the maker put the body</li>
 * <li>too far: clear and on its side, but moved farther than the scene allows</li>
 * <li>right</li>
 * </ul>
 * A normal that is not of unit length and a depth below none are counted, and change nothing about where the scene
 * ends. A manifold is graded for the first answer of each scene in each order of the names, the other counts of a
 * {@link Score} from the first answer.
 */
final class MeshContactGrader {

    /** The most times a rule is asked to move a body in one scene. */
    static final int MOVES = 8;

    /** How far a manifold point may be from both surfaces, in the length the body is measured in. */
    static final double ON = 0.01;

    /** How far a nudge is, and how far it may move the answer, in the same length. */
    static final double NUDGE = 1e-4;
    static final double STEADY = 0.02;

    /** How far the length of a normal may be from one. */
    static final double UNIT_LENGTH = 1e-3;

    /** What became of one scene. A scene that does not start in overlap is {@code APART} unless the rule failed. */
    enum Fate {
        APART, RIGHT, THREW, NON_FINITE, TUNNELLED, STILL_OVERLAPPING, WRONG_SIDE, TOO_FAR
    }

    /**
     * What became of one scene under one rule: the moves made, how far in all (in the length of the scene's body),
     * whether a contact with depth was reported where there was none, whether some answer was {@code malformed} (a
     * normal not of unit length, or a depth below none), whether a nudge made the answer jump, and whether the two orders
     * of the names were answered differently.
     */
    record Outcome(Fate fate, int moves, double distance, boolean falseContact, boolean malformed, boolean jumps,
                   boolean orderDisagrees) {

        /** Whether the rule did what the scene asks. */
        boolean handled() {
            return fate == Fate.RIGHT || fate == Fate.APART;
        }
    }

    interface Rule extends BiFunction<MeshShape, MeshShape, CollisionResult> {
    }

    /**
     * The order in which a rule is given the names of the two meshes. The grader names the body first; a rule taken
     * obstacle first is asked with the names the other way round and its normal turned back.
     */
    enum Order {
        BODY_FIRST, OBSTACLE_FIRST;

        Rule of(Rule rule) {
            if (this == BODY_FIRST) {
                return rule;
            }
            return (first, second) -> {
                var result = rule.apply(second, first);
                if (!result.collides) {
                    return result;
                }
                var normal = result.normalFromFirst();
                normal.negate();
                return CollisionResult.collision(result.contactPoint, normal, result.penetrationDepth,
                                                 result.contactManifold);
            };
        }
    }

    /** The counts a rule can be faulted on. Each has a planted fault that raises it. */
    enum Check {
        THREW(s -> s.threw), NON_FINITE(s -> s.nonFinite), TUNNELLED(s -> s.tunnelled),
        STILL_OVERLAPPING(s -> s.stillOverlapping), WRONG_SIDE(s -> s.wrongSide), TOO_FAR(s -> s.tooFar),
        FALSE_CONTACT(s -> s.falseContact), MOVES_MADE(s -> s.moves), DISTANCE(s -> s.distance),
        ORDER(s -> s.orderDisagrees), OVERSTATED(s -> s.overstated), BAD_COUNT(s -> s.badCount),
        OFF_SURFACE(s -> s.offSurface), SPREAD(s -> s.spread), JUMPS(s -> s.jumps), BAD_NORMAL(s -> s.badNormal),
        NEGATIVE_DEPTH(s -> s.negativeDepth), LONGER_THAN_MAKER(s -> s.longerThanMaker);

        private final ToDoubleFunction<Score> of;

        Check(ToDoubleFunction<Score> of) {
            this.of = of;
        }

        double of(Score score) {
            return of.applyAsDouble(score);
        }
    }

    /** The counts over the scenes of one kind. */
    static final class Score {
        int    scenes;
        int    overlapping;   // scenes whose meshes start in one another
        int    right;
        int    threw;
        int    nonFinite;
        int    tunnelled;
        int    stillOverlapping;
        int    wrongSide;
        int    tooFar;
        int    falseContact;  // a contact with depth reported where the meshes are apart or only touch
        int    moves;
        double distance;      // of all moves, in the length of each scene's body
        int    orderDisagrees; // naming the meshes the other way round gives no opposite normal and like depth
        int    overstated;    // half the depth is already enough
        int    contacts;      // manifolds graded: first answers that report a contact, in each order of the names
        int    badCount;      // a manifold of no points or more than four
        int    offSurface;    // a manifold with a point not on or between the two surfaces
        int    points;
        double spread;        // the widest of each manifold, summed
        int    jumps;         // a nudge moved the answer, and not to another way out of the same length
        int    ties;          // a nudge moved the answer to another way out of the same length
        int    badNormal;     // an answer whose normal is not of unit length
        int    negativeDepth; // an answer of a depth below none
        int    longerThanMaker; // right, but moved farther in all than the way back the maker knows

        static final String COLUMNS = "scenes overlapping right threw nonFinite tunnelled stillOverlapping wrongSide"
        + " tooFar falseContact moves distance orderDisagrees overstated contacts badCount offSurface points spread"
        + " jumps ties badNormal negativeDepth longerThanMaker";

        String row() {
            return String.format(Locale.ROOT,
                                 "%d %d %d %d %d %d %d %d %d %d %d %.3f %d %d %d %d %d %d %.3f %d %d %d %d %d", scenes,
                                 overlapping, right, threw, nonFinite, tunnelled, stillOverlapping, wrongSide, tooFar,
                                 falseContact, moves, distance, orderDisagrees, overstated, contacts, badCount,
                                 offSurface, points, spread, jumps, ties, badNormal, negativeDepth, longerThanMaker);
        }

        @Override
        public String toString() {
            var names = COLUMNS.split(" ");
            var values = row().split(" ");
            var line = new StringBuilder();
            for (var i = 0; i < names.length; i++) {
                line.append(names[i]).append('=').append(values[i]).append(' ');
            }
            return line.toString().trim();
        }
    }

    private MeshContactGrader() {
    }

    /** The scores of a rule over the scenes of one kind for one shift of the seeds. */
    static Score grade(Kind kind, int shift, Rule rule) {
        return grade(kind, shift, scene -> rule);
    }

    /** The same, with a rule that is made for each scene. */
    static Score grade(Kind kind, int shift, Function<Scene, Rule> rule) {
        var score = new Score();
        for (var index = 0; index < kind.count(); index++) {
            var scene = kind.scene(shift, index);
            grade(scene, kind.seed(shift, index), rule.apply(scene), score);
        }
        return score;
    }

    /** Grade one scene, adding to the score, and say what became of it. */
    static Outcome grade(Scene scene, long seed, Rule rule, Score score) {
        score.scenes++;
        var offset = scene.offset();
        var still = parts(scene.obstaclePieces(), offset);
        var pieces = parts(scene.bodyPieces(), offset);
        var overlapping = MeshContactOracle.overlap(pieces, still, scene.tolerance());
        if (overlapping) {
            score.overlapping++;
        }
        var tally = new Tally();
        Fate fate;
        try {
            fate = judge(scene, seed, rule, score, tally, still, pieces, overlapping);
        } catch (NoNumber e) {
            score.nonFinite++;
            fate = Fate.NON_FINITE;
        } catch (RuntimeException e) {
            score.threw++;
            fate = Fate.THREW;
        }
        if (tally.badNormal) {
            score.badNormal++;
        }
        if (tally.negativeDepth) {
            score.negativeDepth++;
        }
        return new Outcome(fate, tally.moves, tally.distance, tally.falseContact,
                           tally.badNormal || tally.negativeDepth, tally.jumps, tally.orderDisagrees);
    }

    /** What is kept of one scene while it is judged. */
    private static final class Tally {
        private boolean badNormal;
        private boolean negativeDepth;
        private boolean falseContact;
        private boolean jumps;
        private boolean orderDisagrees;
        private int     moves;
        private double  distance;
    }

    /** An answer with a part that is no number. */
    private static final class NoNumber extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    /** A rule's answer: the move it asks of the first mesh, nothing where it reports no contact. */
    private record Answer(boolean collides, double depth, Vector3d normal, Vector3d move, CollisionResult result) {
    }

    /** Whether the depth, the normal, the contact point and every manifold point are finite numbers. */
    static boolean finite(CollisionResult result) {
        return Float.isFinite(result.penetrationDepth) && finite(result.contactNormal.x, result.contactNormal.y,
                                                                 result.contactNormal.z)
        && (result.contactPoint == null || finite(result.contactPoint.x, result.contactPoint.y, result.contactPoint.z))
        && result.contactManifold.stream().allMatch(p -> finite(p.x, p.y, p.z));
    }

    private static boolean finite(float x, float y, float z) {
        return Float.isFinite(x) && Float.isFinite(y) && Float.isFinite(z);
    }

    private static Answer answer(Rule rule, MeshShape first, MeshShape second, Tally tally) {
        var result = rule.apply(first, second);
        if (!result.collides) {
            return new Answer(false, 0, new Vector3d(), new Vector3d(), result);
        }
        if (!finite(result)) {
            throw new NoNumber();
        }
        tally.badNormal |= Math.abs(result.contactNormal.length() - 1) > UNIT_LENGTH;
        tally.negativeDepth |= result.penetrationDepth < 0;
        var normal = new Vector3d(result.normalFromFirst());
        var move = new Vector3d(normal);
        move.scale(-result.penetrationDepth);
        return new Answer(true, result.penetrationDepth, normal, move, result);
    }

    private static Fate judge(Scene scene, long seed, Rule rule, Score score, Tally tally, List<Part> still,
                              List<Part> pieces, boolean overlapping) {
        var body = scene.body().mesh();
        var obstacle = scene.obstacle().mesh();
        var offset = scene.offset();
        if (offset.lengthSquared() > 0) {
            rule.apply(body, obstacle); // a mesh is met near where it was built before it is moved away
            body.translate(offset);
            obstacle.translate(offset);
        }
        var unit = scene.unit();
        var tolerance = scene.tolerance();
        var lastPlace = lastPlace(scene.body(), offset);
        var way = scene.way().get();
        var clear = pieces.stream().map(p -> add(p.centre(), way)).toList();

        var first = answer(rule, body, obstacle, tally);
        var swapped = answer(rule, obstacle, body, tally);
        if (disagrees(first, swapped, scene)) {
            score.orderDisagrees++;
            tally.orderDisagrees = true;
        }
        if (first.collides) {
            score.contacts++;
            manifold(scene, first.result, pieces, still, clear, ON * unit + 4 * lastPlace, score);
            if (overlapping && first.depth > 4 * tolerance) {
                var half = new Vector3d(first.move);
                half.scale(0.5);
                if (!MeshContactOracle.overlap(moved(pieces, half), still, tolerance)) {
                    score.overstated++;
                }
            }
        }
        if (swapped.collides) {
            score.contacts++;
            manifold(scene, swapped.result, pieces, still, clear, ON * unit + 4 * lastPlace, score);
        }
        steadiness(scene, seed, rule, score, tally, body, obstacle, first, pieces, still, lastPlace);

        if (!overlapping) {
            if (first.collides && first.depth > Math.max(1e-3 * unit, 2 * tolerance)) {
                score.falseContact++;
                tally.falseContact = true;
            }
            return Fate.APART;
        }
        var margin = 1e-4 * unit;
        var moved = new Vector3d();
        var at = pieces;
        var answer = first;
        for (var move = 0; move < MOVES && MeshContactOracle.overlap(at, still, tolerance); move++) {
            if (move > 0) {
                answer = answer(rule, body, obstacle, tally);
            }
            if (!answer.collides) {
                break;
            }
            var step = new Vector3f(answer.normal);
            step.scale((float) -(answer.depth * 1.001 + margin));
            body.translate(step);
            var by = new Vector3d(step);
            at = moved(at, by);
            moved.add(by);
            score.moves++;
            tally.moves++;
            score.distance += by.length() / unit;
            tally.distance += by.length() / unit;
        }
        if (tunnelled(scene, at, still, clear)) {
            score.tunnelled++;
            return Fate.TUNNELLED;
        }
        if (MeshContactOracle.overlap(at, still, tolerance)) {
            score.stillOverlapping++;
            return Fate.STILL_OVERLAPPING;
        }
        if (!sided(scene, at)) {
            score.wrongSide++;
            return Fate.WRONG_SIDE;
        }
        if (moved.length() > scene.reach()) {
            score.tooFar++;
            return Fate.TOO_FAR;
        }
        score.right++;
        // the padding of each move, and the rounding of where the body is, are not moving farther
        if (!scene.searched()
        && tally.distance > (1.002 * way.length() + 4 * lastPlace) / unit + 2e-4 * tally.moves) {
            score.longerThanMaker++;
        }
        return Fate.RIGHT;
    }

    /** Whether the answers to the two orders of the names are not one contact seen from each side. */
    private static boolean disagrees(Answer first, Answer swapped, Scene scene) {
        if (first.collides != swapped.collides) {
            return true;
        }
        if (!first.collides) {
            return false;
        }
        var sum = new Vector3d(first.normal);
        sum.add(swapped.normal);
        return Math.abs(first.depth - swapped.depth) > Math.max(1e-3 * scene.unit(), 2 * scene.tolerance())
        || sum.length() > 1e-3;
    }

    /**
     * A manifold is 1 to 4 points, each on or between the two surfaces: in or on a piece of the body, and in or on a
     * piece of the obstacle, or past one of its sheets.
     */
    private static void manifold(Scene scene, CollisionResult result, List<Part> pieces, List<Part> still,
                                 List<double[]> clear, double on, Score score) {
        var manifold = result.contactManifold;
        if (manifold.isEmpty() || manifold.size() > 4) {
            score.badCount++;
        }
        score.points += manifold.size();
        var widest = 0.0;
        for (var p : manifold) {
            for (var q : manifold) {
                widest = Math.max(widest, p.distance(q));
            }
        }
        score.spread += widest / scene.unit();
        var all = new ArrayList<>(manifold);
        if (result.contactPoint != null) {
            all.add(result.contactPoint);
        }
        for (var p : all) {
            if (!between(scene, p, pieces, still, clear, on)) {
                score.offSurface++;
                return;
            }
        }
    }

    private static boolean between(Scene scene, Point3f point, List<Part> pieces, List<Part> still, List<double[]> clear,
                                   double on) {
        var p = new double[] { point.x, point.y, point.z };
        var nearest = -1;
        var least = Double.MAX_VALUE;
        for (var i = 0; i < pieces.size(); i++) {
            var distance = pieces.get(i).distance(p);
            if (distance < least) {
                least = distance;
                nearest = i;
            }
        }
        if (least > on) {
            return false;
        }
        for (var part : still) {
            if (part.distance(p) <= on) {
                return true;
            }
        }
        for (var barrier : scene.barriers()) {
            if (barrier.sheet() && MeshContactOracle.across(clear.get(nearest), p,
                                                            parts(barrier.surface().triangles(), scene.offset()),
                                                            scene.unit())) {
                return true;
            }
        }
        return false;
    }

    private static void steadiness(Scene scene, long seed, Rule rule, Score score, Tally tally, MeshShape body,
                                   MeshShape obstacle, Answer first, List<Part> pieces, List<Part> still,
                                   double lastPlace) {
        var unit = scene.unit();
        var nudge = Math.max(NUDGE * unit, 2 * lastPlace);
        var random = MeshContactScenes.random(seed ^ 0x5eed);
        var by = new Vector3d(random.nextGaussian(), random.nextGaussian(), random.nextGaussian());
        by.normalize();
        by.scale(nudge);
        var back = body.savePlacement();
        body.translate(new Vector3f(by));
        Answer near;
        try {
            near = answer(rule, body, obstacle, tally);
        } finally {
            back.run();
        }
        var change = new Vector3d(near.move);
        change.sub(first.move);
        if (!(change.length() > Math.max(STEADY * unit, 8 * lastPlace))) {
            return;
        }
        var tolerance = scene.tolerance();
        if (leavesClear(pieces, first.move, still, tolerance) && leavesClear(moved(pieces, by), near.move, still,
                                                                             tolerance)
        && Math.abs(first.move.length() - near.move.length()) <= 4 * nudge + 2 * tolerance) {
            score.ties++;
        } else {
            score.jumps++;
            tally.jumps = true;
        }
    }

    /** Whether the move, made as a resolver makes it, leaves the pieces out of one another. */
    private static boolean leavesClear(List<Part> pieces, Vector3d move, List<Part> still, double tolerance) {
        var full = new Vector3d(move);
        var length = move.length();
        if (length > 0) {
            full.scale((length * 1.001 + tolerance) / length);
        }
        return !MeshContactOracle.overlap(moved(pieces, full), still, tolerance);
    }

    /**
     * Whether a piece of the body is wholly past a barrier, seen from where the maker's way back takes it, or wholly
     * inside a solid of the obstacle.
     */
    static boolean tunnelled(Scene scene, List<Part> pieces, List<Part> still, List<double[]> clear) {
        for (var i = 0; i < pieces.size(); i++) {
            var piece = pieces.get(i);
            var centre = piece.centre();
            for (var barrier : scene.barriers()) {
                var surface = parts(barrier.surface().triangles(), scene.offset());
                if (MeshContactOracle.across(clear.get(i), centre, surface, scene.unit())
                && surface.stream().noneMatch(t -> piece.overlaps(t, scene.tolerance()))) {
                    return true;
                }
            }
            var inside = piece.points().length > 0;
            for (var p : piece.points()) {
                inside = inside && still.stream().anyMatch(s -> s.contains(p, scene.tolerance()));
            }
            if (inside) {
                return true;
            }
        }
        return false;
    }

    /** Whether the maker's side holds of where each piece of the body is. */
    static boolean sided(Scene scene, List<Part> pieces) {
        var offset = scene.offset();
        return pieces.stream().allMatch(piece -> {
            var centre = piece.centre();
            return scene.side()
                        .test(new Vector3d(centre[0] - offset.x, centre[1] - offset.y, centre[2] - offset.z));
        });
    }

    static List<Part> parts(List<Model> models, Vector3f offset) {
        return models.stream().map(m -> Part.of(m.corners(), m.faces(), offset)).toList();
    }

    static List<Part> moved(List<Part> pieces, Vector3d by) {
        return pieces.stream().map(p -> p.moved(by)).toList();
    }

    private static double[] add(double[] point, Vector3d way) {
        return new double[] { point[0] + way.x, point[1] + way.y, point[2] + way.z };
    }

    /** The last place of the farthest coordinate of the body, where it is met. */
    private static double lastPlace(Model body, Vector3f offset) {
        var far = 0f;
        for (var c : body.corners()) {
            far = Math.max(far, Math.abs(c.x + offset.x));
            far = Math.max(far, Math.abs(c.y + offset.y));
            far = Math.max(far, Math.abs(c.z + offset.z));
        }
        return Math.ulp(far);
    }
}
