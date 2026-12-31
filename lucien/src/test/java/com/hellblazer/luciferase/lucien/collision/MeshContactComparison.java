// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.collision.MeshContactGrader.Fate;
import com.hellblazer.luciferase.lucien.collision.MeshContactGrader.Order;
import com.hellblazer.luciferase.lucien.collision.MeshContactGrader.Outcome;
import com.hellblazer.luciferase.lucien.collision.MeshContactGrader.Rule;
import com.hellblazer.luciferase.lucien.collision.MeshContactGrader.Score;
import com.hellblazer.luciferase.lucien.collision.MeshContactScenes.Kind;
import com.hellblazer.luciferase.lucien.collision.MeshContactScenes.Scene;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * One rule against another, scene by scene. {@code main}'s rule is the one another is held to. A scene is <em>lost</em>
 * where {@code main} does what it asks and the other does not. It is <em>worse</em> where the other does one of these and
 * {@code main} does not: reports a contact with depth where there is none; gives a malformed answer (a normal not of unit
 * length, or a depth below none); throws or answers with no number. The last two count also in a scene that
 * {@code main} fails. It is worse too where both put the body right and the other takes both more moves and more
 * distance in all to do it. The scenes a rule jumps in, and those it answers differently by the order of the names, are
 * listed as well.
 */
final class MeshContactComparison {

    /**
     * What {@code main} is taken to do in a scene. {@code SAME_ORDER}: what it does with the meshes named in the order
     * the other rule is given them. {@code BETTER_ORDER}: what it does in the better of the two orders, which is the one
     * that does what the scene asks, then the one with no false contact, then fewer moves, then less distance.
     */
    enum Bar {
        SAME_ORDER, BETTER_ORDER
    }

    /**
     * The scenes lost and worse, each named with its kind, seed, order and both outcomes, and the scenes the other rule
     * jumps in and answers differently by the order of the names, each named with its kind, seed and order.
     */
    record Found(List<String> lost, List<String> worse, List<String> jumps, List<String> disagreements) {
    }

    /** The rule for one scene; {@code order} and {@code index} say which. The names are put in order by the caller. */
    @FunctionalInterface
    interface Rules {
        Rule of(Scene scene, Order order, int index);
    }

    /** How far apart two distances are before one is the greater: the last places of two sums. */
    private static final double SAME = 1e-9;

    private MeshContactComparison() {
    }

    /**
     * What becomes of every scene of a kind and shift under a rule, in each order of the names. Each scene is made anew
     * for each order, so that nothing one rule or order does to a mesh is met by another.
     */
    static Map<Order, List<Outcome>> outcomes(Kind kind, int shift, Rules rules) {
        var all = new EnumMap<Order, List<Outcome>>(Order.class);
        for (var order : Order.values()) {
            var each = new ArrayList<Outcome>(kind.count());
            for (var index = 0; index < kind.count(); index++) {
                each.add(outcome(kind, shift, order, index, rules));
            }
            all.put(order, each);
        }
        return all;
    }

    /** What becomes of one scene, made anew, under a rule in one order of the names. */
    static Outcome outcome(Kind kind, int shift, Order order, int index, Rules rules) {
        var scene = kind.scene(shift, index);
        return MeshContactGrader.grade(scene, kind.seed(shift, index), order.of(rules.of(scene, order, index)),
                                       new Score());
    }

    /**
     * The scenes of {@code candidate} that are lost or worse against {@code main}. Where {@code everyFailureLoses} is
     * false a scene that the candidate leaves tunnelled, too far off or answered with no number is not counted as lost:
     * only one it throws on, leaves overlapping or puts on the wrong side.
     */
    static Found compare(Kind kind, int shift, Map<Order, List<Outcome>> main, Map<Order, List<Outcome>> candidate,
                         Bar bar, boolean everyFailureLoses) {
        var lost = new ArrayList<String>();
        var worse = new ArrayList<String>();
        var jumps = new ArrayList<String>();
        var disagreements = new ArrayList<String>();
        for (var order : Order.values()) {
            for (var index = 0; index < kind.count(); index++) {
                var held = bar == Bar.SAME_ORDER ? main.get(order).get(index)
                                                 : better(main.get(Order.BODY_FIRST).get(index),
                                                          main.get(Order.OBSTACLE_FIRST).get(index));
                var other = candidate.get(order).get(index);
                var at = kind.name() + " seed " + kind.seed(shift, index) + " " + order + ": main " + held + ", other "
                         + other;
                if (lost(held, other, everyFailureLoses)) {
                    lost.add(at);
                }
                if (worse(held, other)) {
                    worse.add(at);
                }
                var scene = kind.name() + " seed " + kind.seed(shift, index) + " " + order;
                if (other.jumps()) {
                    jumps.add(scene);
                }
                if (other.orderDisagrees()) {
                    disagreements.add(scene);
                }
            }
        }
        return new Found(lost, worse, jumps, disagreements);
    }

    static boolean lost(Outcome main, Outcome other, boolean everyFailureLoses) {
        if (!main.handled() || other.handled()) {
            return false;
        }
        return everyFailureLoses || other.fate() == Fate.THREW || other.fate() == Fate.STILL_OVERLAPPING
               || other.fate() == Fate.WRONG_SIDE;
    }

    static boolean worse(Outcome main, Outcome other) {
        if (other.falseContact() && !main.falseContact() || other.malformed() && !main.malformed()
        || noAnswer(other) && !noAnswer(main)) {
            return true;
        }
        return main.fate() == Fate.RIGHT && other.fate() == Fate.RIGHT && other.moves() > main.moves()
               && other.distance() > main.distance() * (1 + SAME) + SAME;
    }

    private static boolean noAnswer(Outcome outcome) {
        return outcome.fate() == Fate.THREW || outcome.fate() == Fate.NON_FINITE;
    }

    static Outcome better(Outcome one, Outcome two) {
        if (one.handled() != two.handled()) {
            return one.handled() ? one : two;
        }
        if (one.falseContact() != two.falseContact()) {
            return one.falseContact() ? two : one;
        }
        if (one.moves() != two.moves()) {
            return one.moves() < two.moves() ? one : two;
        }
        return one.distance() <= two.distance() ? one : two;
    }
}
