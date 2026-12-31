// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.collision.CollisionShape.CollisionResult;
import com.hellblazer.luciferase.lucien.collision.MeshContactComparison.Bar;
import com.hellblazer.luciferase.lucien.collision.MeshContactComparison.Found;
import com.hellblazer.luciferase.lucien.collision.MeshContactGrader.Fate;
import com.hellblazer.luciferase.lucien.collision.MeshContactGrader.Order;
import com.hellblazer.luciferase.lucien.collision.MeshContactGrader.Outcome;
import com.hellblazer.luciferase.lucien.collision.MeshContactGrader.Rule;
import com.hellblazer.luciferase.lucien.collision.MeshContactScenes.Kind;
import com.hellblazer.luciferase.lucien.collision.MeshContactScenes.Scene;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The mesh against mesh contact of this build loses nothing that {@code main} does and does nothing worse, scene by scene
 * ({@link MeshContactComparison}). {@code main}'s outcomes are worked out as the test runs, from
 * {@link MainMeshContact}.
 * <p>
 * The scenes are those of the shifts numbered from {@code meshcontact.from} (nought) for {@code meshcontact.shifts}
 * (one) of them, shift number {@code n} being the shift {@code 1000 n}; a range that has not been used before is scenes
 * that nothing was fitted to. {@code meshcontact.bar} is {@code same_order} (as it is taken to be) or
 * {@code better_order} ({@link Bar}).
 */
class MeshContactComparisonTest {

    private static final Function<Scene, Rule> MAIN = scene -> MainMeshContact::meshVsMesh;

    static Stream<String> kinds() {
        return MeshContactScenes.KINDS.stream().map(Kind::name);
    }

    private static Kind kind(String name) {
        return MeshContactScenes.KINDS.stream().filter(k -> k.name().equals(name)).findFirst().orElseThrow();
    }

    @ParameterizedTest
    @MethodSource("kinds")
    void theContactLosesNothingOfMainAndDoesNothingWorse(String name) {
        var kind = kind(name);
        var from = Integer.getInteger("meshcontact.from", 0);
        var shifts = Integer.getInteger("meshcontact.shifts", 1);
        var bar = Bar.valueOf(System.getProperty("meshcontact.bar", "same_order").toUpperCase(Locale.ROOT));
        assertTrue(shifts > 0, "no scenes to compare");
        for (var n = from; n < from + shifts; n++) {
            var shift = n * 1000;
            assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
                var found = MeshContactComparison.compare(kind, shift,
                                                          MeshContactComparison.outcomes(kind, shift, MAIN),
                                                          MeshContactComparison.outcomes(kind, shift,
                                                                                         scene -> (a, b) -> a.collidesWith(
                                                                                         b)), bar, true);
                assertEquals(List.of(), found.lost(), "lost against main, " + bar);
                assertEquals(List.of(), found.worse(), "worse than main, " + bar);
            });
        }
    }

    // That the comparison can fail: rules planted to lose or to do worse, on the floor scenes of shift nought

    private static final class Floor {
        private static final Kind                      KIND = kind("floor");
        private static final Map<Order, List<Outcome>> MAIN_DOES = MeshContactComparison.outcomes(KIND, 0, MAIN);

        private static Found of(Function<Scene, Rule> rules, Bar bar, boolean everyFailureLoses) {
            return MeshContactComparison.compare(KIND, 0, MAIN_DOES,
                                                 MeshContactComparison.outcomes(KIND, 0, rules), bar, everyFailureLoses);
        }
    }

    @Test
    @Timeout(60)
    void aRuleThatSaysNothingLoses() {
        var found = Floor.of(scene -> (a, b) -> CollisionResult.noCollision(), Bar.SAME_ORDER, false);

        assertFalse(found.lost().isEmpty());
        assertEquals(List.of(), found.worse());
    }

    @Test
    @Timeout(60)
    void aRuleThatStepsBackFirstDoesWorse() {
        var found = Floor.of(scene -> {
            var asked = new int[1];
            return (a, b) -> {
                var result = MainMeshContact.meshVsMesh(a, b);
                if (asked[0]++ > 0 || !result.collides) {
                    return result;
                }
                var back = result.normalFromFirst();
                back.negate();
                return CollisionResult.collision(result.contactPoint, back, 0.25f * result.penetrationDepth,
                                                 result.contactManifold);
            };
        }, Bar.SAME_ORDER, true);

        assertFalse(found.worse().isEmpty(), "lost " + found.lost().size());
    }

    @Test
    @Timeout(60)
    void aRuleThatReportsAContactWhereThereIsNoneDoesWorse() {
        var found = Floor.of(scene -> (a, b) -> {
            var result = MainMeshContact.meshVsMesh(a, b);
            return result.collides ? result : CollisionResult.collision(new Point3f(), new Vector3f(0, 1, 0), 0.5f);
        }, Bar.SAME_ORDER, false);

        assertFalse(found.worse().isEmpty());
    }

    /** A failure of a kind that may not be counted is lost only where every failure is. */
    @Test
    @Timeout(60)
    void aRuleThatAnswersNoNumberLosesOnlyWhereEveryFailureDoes() {
        Function<Scene, Rule> none = scene -> (a, b) -> {
            var result = MainMeshContact.meshVsMesh(a, b);
            return result.collides ? CollisionResult.collision(result.contactPoint, result.normalFromFirst(), Float.NaN)
                                   : result;
        };

        assertFalse(Floor.of(none, Bar.SAME_ORDER, true).lost().isEmpty());
        assertEquals(List.of(), Floor.of(none, Bar.SAME_ORDER, false).lost());
    }

    /** {@code main} does not lose against itself in one order, and does against the better of its two. */
    @Test
    @Timeout(60)
    void theBetterOfMainsTwoOrdersIsAHigherBar() {
        var same = Floor.of(MAIN, Bar.SAME_ORDER, true);
        var better = Floor.of(MAIN, Bar.BETTER_ORDER, true);

        assertEquals(List.of(), same.lost());
        assertEquals(List.of(), same.worse());
        assertFalse(better.lost().isEmpty());
    }

    @Test
    void worseIsBothMoreMovesAndMoreDistance() {
        var main = new Outcome(Fate.RIGHT, 2, 1.0, false);

        assertFalse(MeshContactComparison.worse(main, new Outcome(Fate.RIGHT, 3, 1.0, false)));
        assertFalse(MeshContactComparison.worse(main, new Outcome(Fate.RIGHT, 3, 0.9, false)));
        assertFalse(MeshContactComparison.worse(main, new Outcome(Fate.RIGHT, 2, 1.1, false)));
        assertTrue(MeshContactComparison.worse(main, new Outcome(Fate.RIGHT, 3, 1.1, false)));
        assertTrue(MeshContactComparison.worse(main, new Outcome(Fate.RIGHT, 2, 1.0, true)));
    }

    @Test
    void lostIsWhatMainDoesAndTheOtherDoesNot() {
        var right = new Outcome(Fate.RIGHT, 1, 1, false);
        var apart = new Outcome(Fate.APART, 0, 0, false);
        for (var fate : Fate.values()) {
            var other = new Outcome(fate, 1, 1, false);
            var failed = fate != Fate.RIGHT && fate != Fate.APART;
            assertEquals(failed, MeshContactComparison.lost(right, other, true), fate.name());
            assertEquals(failed, MeshContactComparison.lost(apart, other, true), fate.name());
            assertEquals(fate == Fate.THREW || fate == Fate.STILL_OVERLAPPING || fate == Fate.WRONG_SIDE,
                         MeshContactComparison.lost(right, other, false), fate.name());
            assertFalse(MeshContactComparison.lost(new Outcome(Fate.TUNNELLED, 1, 1, false), other, true), fate.name());
        }
    }
}
