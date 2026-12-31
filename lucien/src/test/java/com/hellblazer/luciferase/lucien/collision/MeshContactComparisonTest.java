// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.collision.CollisionShape.CollisionResult;
import com.hellblazer.luciferase.lucien.collision.MeshContactComparison.Bar;
import com.hellblazer.luciferase.lucien.collision.MeshContactComparison.Found;
import com.hellblazer.luciferase.lucien.collision.MeshContactComparison.Rules;
import com.hellblazer.luciferase.lucien.collision.MeshContactGrader.Fate;
import com.hellblazer.luciferase.lucien.collision.MeshContactGrader.Order;
import com.hellblazer.luciferase.lucien.collision.MeshContactGrader.Outcome;
import com.hellblazer.luciferase.lucien.collision.MeshContactGrader.Rule;
import com.hellblazer.luciferase.lucien.collision.MeshContactScenes.Kind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * The mesh against mesh contact of this build loses nothing that {@code main} does and does nothing worse, scene by scene
 * ({@link MeshContactComparison}), and jumps and disagrees between the orders of the names in no scene where {@code main}
 * does not. {@code main}'s outcomes are worked out as the test runs, from {@link MainMeshContact}. Every shift asked for
 * is run, and the test fails once, with every scene that failed.
 * <p>
 * What is asked for is set by properties ({@link Settings}). The scenes are those of the shifts numbered from
 * {@code meshcontact.from} (nought) for {@code meshcontact.shifts} (one) of them, shift number {@code n} being the shift
 * {@code 1000 n}; a range that has not been used before is scenes that nothing was fitted to. {@code meshcontact.bar} is
 * {@code same_order} (as it is taken to be) or {@code better_order} ({@link Bar});
 * {@code meshcontact.everyFailureLoses} is {@code true} (as it is taken to be) or {@code false}; and
 * {@code meshcontact.exclude} names, with commas between, kinds of scene that are not compared.
 */
class MeshContactComparisonTest {

    private static final Rules MAIN = (scene, order, index) -> MainMeshContact::meshVsMesh;

    record Settings(int from, int shifts, Bar bar, boolean everyFailureLoses, Set<String> exclude) {

        /**
         * The settings that the properties give, each as it is taken to be where its property is not set. A value that is
         * not one of those that a property takes is refused rather than read as something else.
         */
        static Settings read(UnaryOperator<String> property) {
            UnaryOperator<String> set = name -> property.apply("meshcontact." + name);
            var from = Integer.parseInt(Objects.requireNonNullElse(set.apply("from"), "0"));
            var shifts = Integer.parseInt(Objects.requireNonNullElse(set.apply("shifts"), "1"));
            if (shifts < 1) {
                throw new IllegalArgumentException("meshcontact.shifts leaves no scenes to compare: " + shifts);
            }
            var bar = Bar.valueOf(Objects.requireNonNullElse(set.apply("bar"), "same_order").toUpperCase(Locale.ROOT));
            var every = Objects.requireNonNullElse(set.apply("everyFailureLoses"), "true");
            if (!every.equals("true") && !every.equals("false")) {
                throw new IllegalArgumentException("meshcontact.everyFailureLoses is true or false, not " + every);
            }
            var exclude = Stream.of(Objects.requireNonNullElse(set.apply("exclude"), "").split(","))
                                .map(String::strip)
                                .filter(name -> !name.isEmpty())
                                .collect(Collectors.toSet());
            exclude.forEach(name -> {
                if (kinds().noneMatch(name::equals)) {
                    throw new IllegalArgumentException("meshcontact.exclude names no kind of scene: " + name);
                }
            });
            return new Settings(from, shifts, bar, Boolean.parseBoolean(every), exclude);
        }
    }

    private static final Map<String, Map<Order, List<Outcome>>> MAIN_DOES = new ConcurrentHashMap<>();

    /** What {@code main} does with the scenes of a kind and shift, worked out once for all the tests that ask. */
    private static Map<Order, List<Outcome>> mainOutcomes(Kind kind, int shift) {
        return MAIN_DOES.computeIfAbsent(kind.name() + " " + shift,
                                         key -> MeshContactComparison.outcomes(kind, shift, MAIN));
    }

    static Stream<String> kinds() {
        return MeshContactScenes.KINDS.stream().map(Kind::name);
    }

    private static Kind kind(String name) {
        return MeshContactScenes.KINDS.stream().filter(k -> k.name().equals(name)).findFirst().orElseThrow();
    }

    /** Every way in which a rule fails against {@code main} over the shifts of one kind. */
    private static List<String> failures(Kind kind, Settings settings, Rules other) {
        var all = new ArrayList<String>();
        for (var n = settings.from(); n < settings.from() + settings.shifts(); n++) {
            var shift = n * 1000;
            assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
                var main = mainOutcomes(kind, shift);
                var mains = MeshContactComparison.compare(kind, shift, main, main, settings.bar(), true);
                var found = MeshContactComparison.compare(kind, shift, main,
                                                          MeshContactComparison.outcomes(kind, shift, other),
                                                          settings.bar(), settings.everyFailureLoses());
                found.lost().forEach(s -> all.add("lost: " + s));
                found.worse().forEach(s -> all.add("worse: " + s));
                beyond(found.jumps(), mains.jumps()).forEach(s -> all.add("jumps: " + s));
                beyond(found.disagreements(), mains.disagreements()).forEach(s -> all.add("disagrees: " + s));
            });
        }
        return all;
    }

    private static List<String> beyond(List<String> scenes, List<String> mains) {
        var known = Set.copyOf(mains);
        return scenes.stream().filter(s -> !known.contains(s)).toList();
    }

    @ParameterizedTest
    @MethodSource("kinds")
    void theContactLosesNothingOfMainAndDoesNothingWorse(String name) {
        var settings = Settings.read(System::getProperty);
        assumeFalse(settings.exclude().contains(name), "excluded by meshcontact.exclude");

        var failures = failures(kind(name), settings, (scene, order, index) -> (a, b) -> a.collidesWith(b));

        assertTrue(failures.isEmpty(), () -> failures.size() + " against main, " + settings + ":\n"
                                             + String.join("\n", failures));
    }

    @Test
    void theSettingsAreReadFromTheProperties() {
        assertEquals(new Settings(0, 1, Bar.SAME_ORDER, true, Set.of()), Settings.read(name -> null));
        var given = Map.of("meshcontact.from", "7", "meshcontact.shifts", "3", "meshcontact.bar", "better_order",
                           "meshcontact.everyFailureLoses", "false", "meshcontact.exclude",
                           "past its middle, floor");
        assertEquals(new Settings(7, 3, Bar.BETTER_ORDER, false, Set.of("past its middle", "floor")),
                     Settings.read(given::get));
        for (var bad : List.of(Map.entry("meshcontact.shifts", "0"), Map.entry("meshcontact.bar", "best"),
                               Map.entry("meshcontact.everyFailureLoses", "no"),
                               Map.entry("meshcontact.exclude", "past the middle"))) {
            assertThrows(IllegalArgumentException.class,
                         () -> Settings.read(name -> name.equals(bad.getKey()) ? bad.getValue() : null), bad.toString());
        }
    }

    @Test
    @Timeout(60)
    void theFailuresOfEveryShiftAreListed() {
        Rules silent = (scene, order, index) -> (a, b) -> CollisionResult.noCollision();
        var both = failures(floor(), new Settings(0, 2, Bar.SAME_ORDER, true, Set.of()), silent);
        var first = failures(floor(), new Settings(0, 1, Bar.SAME_ORDER, true, Set.of()), silent);
        var second = failures(floor(), new Settings(1, 1, Bar.SAME_ORDER, true, Set.of()), silent);

        assertFalse(first.isEmpty());
        assertFalse(second.isEmpty());
        assertEquals(Stream.concat(first.stream(), second.stream()).collect(Collectors.toSet()), Set.copyOf(both));
    }

    // That the comparison can fail: rules planted to lose or to do worse

    /** Planted faults that the comparison must find in every kind of scene. */
    private enum Planted {
        /** {@code main}'s answers with a normal twice as long and half the depth, so that the moves are the same. */
        LONG_NORMAL_HALF_DEPTH(false, result -> {
            var twice = result.normalFromFirst();
            twice.scale(2);
            return CollisionResult.collision(result.contactPoint, twice, result.penetrationDepth / 2,
                                             result.contactManifold);
        }),
        /** The same with the normal turned round and the depth below none, so that the moves are the same. */
        REVERSED_NEGATIVE_DEPTH(false, result -> {
            var turned = result.normalFromFirst();
            turned.negate();
            return CollisionResult.collision(result.contactPoint, turned, -result.penetrationDepth,
                                             result.contactManifold);
        }),
        NAN_WHERE_MAIN_FAILS(true, result -> CollisionResult.collision(new Point3f(), new Vector3f(0, 1, 0), Float.NaN)),
        THROWS_WHERE_MAIN_FAILS(true, result -> {
            throw new IllegalStateException("planted");
        }),
        NEGATIVE_DEPTH_WHERE_MAIN_FAILS(true, result -> CollisionResult.collision(new Point3f(),
                                                                                  new Vector3f(0, 1, 0), -0.5f)),
        LONG_NORMAL_WHERE_MAIN_FAILS(true, result -> CollisionResult.collision(new Point3f(), new Vector3f(0, 2, 0),
                                                                               0.5f));

        /**
         * Whether the fault is answered only in the scenes where {@code main} fails, there whatever {@code main} says,
         * and {@code main}'s own answer everywhere else; if not, {@code main}'s contacts are changed everywhere.
         */
        private final boolean                        whereMainFails;
        private final UnaryOperator<CollisionResult> fault;

        Planted(boolean whereMainFails, UnaryOperator<CollisionResult> fault) {
            this.whereMainFails = whereMainFails;
            this.fault = fault;
        }

        Map<Order, List<Outcome>> outcomes(Kind kind, Map<Order, List<Outcome>> main) {
            if (!whereMainFails) {
                return MeshContactComparison.outcomes(kind, 0, (scene, order, index) -> (a, b) -> {
                    var result = MainMeshContact.meshVsMesh(a, b);
                    return result.collides ? fault.apply(result) : result;
                });
            }
            var all = new EnumMap<Order, List<Outcome>>(Order.class);
            main.forEach((order, outcomes) -> {
                var each = new ArrayList<Outcome>(outcomes);
                for (var index = 0; index < each.size(); index++) {
                    // where the rule is main's its outcome is main's, and is not worked out again
                    if (!each.get(index).handled() || each.get(index).falseContact()) {
                        each.set(index, MeshContactComparison.outcome(kind, 0, order, index,
                                                                      (scene, o, i) -> (a, b) -> fault.apply(null)));
                    }
                }
                all.put(order, each);
            });
            return all;
        }
    }

    /** {@code main} against itself finds nothing, and each planted fault is found, in every kind. */
    @ParameterizedTest
    @MethodSource("kinds")
    void thePlantedFaultsAreFoundAndMainItselfIsNot(String name) {
        var kind = kind(name);
        var main = mainOutcomes(kind, 0);
        var again = MeshContactComparison.compare(kind, 0, main, MeshContactComparison.outcomes(kind, 0, MAIN),
                                                  Bar.SAME_ORDER, true);
        assertEquals(List.of(), again.lost());
        assertEquals(List.of(), again.worse());

        assertAll(Stream.of(Planted.values()).map(planted -> () -> {
            var found = MeshContactComparison.compare(kind, 0, main, planted.outcomes(kind, main), Bar.SAME_ORDER,
                                                      true);
            System.out.println("planted\t" + planted + "\t" + name + "\t" + found.lost().size() + "\t"
                               + found.worse().size());
            assertFalse(found.lost().isEmpty() && found.worse().isEmpty(), planted + " is not found");
        }));
    }

    /** The comparison looks at every scene in both orders: a rule that loses the last one, named second, is found. */
    @Test
    @Timeout(60)
    void aRuleThatLosesOnlyTheLastSceneObstacleFirstLosesExactlyThat() {
        var kind = MeshContactScenes.KINDS.stream()
                                          .filter(k -> MeshContactComparison.outcome(k, 0, Order.OBSTACLE_FIRST,
                                                                                     k.count() - 1, MAIN).fate()
                                                       == Fate.RIGHT)
                                          .findFirst()
                                          .orElseThrow();
        var main = mainOutcomes(kind, 0);
        var other = MeshContactComparison.outcomes(kind, 0, (scene, order, index) ->
        order == Order.OBSTACLE_FIRST && index == kind.count() - 1 ? (a, b) -> CollisionResult.noCollision()
                                                                   : MainMeshContact::meshVsMesh);

        var found = MeshContactComparison.compare(kind, 0, main, other, Bar.SAME_ORDER, false);

        assertEquals(1, found.lost().size(), found.lost().toString());
        assertTrue(found.lost().getFirst().contains("seed " + kind.seed(0, kind.count() - 1) + " OBSTACLE_FIRST"));
        assertEquals(List.of(), found.worse());
    }

    private static Kind floor() {
        return kind("floor");
    }

    private static Found onTheFloor(Rules rules, Bar bar, boolean everyFailureLoses) {
        return MeshContactComparison.compare(floor(), 0, mainOutcomes(floor(), 0),
                                             MeshContactComparison.outcomes(floor(), 0, rules), bar, everyFailureLoses);
    }

    @Test
    @Timeout(60)
    void aRuleThatSaysNothingLoses() {
        var found = onTheFloor((scene, order, index) -> (a, b) -> CollisionResult.noCollision(), Bar.SAME_ORDER, false);

        assertFalse(found.lost().isEmpty());
        assertEquals(List.of(), found.worse());
    }

    @Test
    @Timeout(60)
    void aRuleThatStepsBackFirstDoesWorse() {
        var found = onTheFloor((scene, order, index) -> {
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
        var found = onTheFloor((scene, order, index) -> (a, b) -> {
            var result = MainMeshContact.meshVsMesh(a, b);
            return result.collides ? result : CollisionResult.collision(new Point3f(), new Vector3f(0, 1, 0), 0.5f);
        }, Bar.SAME_ORDER, false);

        assertFalse(found.worse().isEmpty());
    }

    /** A failure of a kind that may not be counted is lost only where every failure is. */
    @Test
    @Timeout(60)
    void aRuleThatAnswersNoNumberLosesOnlyWhereEveryFailureDoes() {
        Rules none = (scene, order, index) -> (a, b) -> {
            var result = MainMeshContact.meshVsMesh(a, b);
            return result.collides ? CollisionResult.collision(result.contactPoint, result.normalFromFirst(), Float.NaN)
                                   : result;
        };

        assertFalse(onTheFloor(none, Bar.SAME_ORDER, true).lost().isEmpty());
        assertEquals(List.of(), onTheFloor(none, Bar.SAME_ORDER, false).lost());
    }

    /** {@code main} does not lose against itself in one order, and does against the better of its two. */
    @Test
    @Timeout(60)
    void theBetterOfMainsTwoOrdersIsAHigherBar() {
        var same = onTheFloor(MAIN, Bar.SAME_ORDER, true);
        var better = onTheFloor(MAIN, Bar.BETTER_ORDER, true);

        assertEquals(List.of(), same.lost());
        assertEquals(List.of(), same.worse());
        assertFalse(better.lost().isEmpty());
    }

    /** A depth that changes by a tenth when the body is nudged is a jump, and the scenes are listed. */
    @Test
    @Timeout(60)
    void aRuleThatJumpsIsListed() {
        Rules jitters = (scene, order, index) -> {
            var asked = new int[1];
            return (a, b) -> {
                var result = MainMeshContact.meshVsMesh(a, b);
                return asked[0]++ == 2 && result.collides ? CollisionResult.collision(result.contactPoint,
                                                                                      result.normalFromFirst(),
                                                                                      result.penetrationDepth + 0.1f)
                                                          : result;
            };
        };

        var jumps = failures(floor(), Settings.read(name -> null), jitters).stream()
                                                                              .filter(s -> s.startsWith("jumps: "))
                                                                              .count();

        assertTrue(jumps > 100, jumps + " jumps");
        assertEquals(List.of(), failures(floor(), Settings.read(name -> null), MAIN));
    }

    /** A rule that reports a contact with one name first and none with the other. */
    @Test
    @Timeout(60)
    void aRuleThatAnswersTheTwoOrdersDifferentlyIsListed() {
        Rules oneSided = (scene, order, index) -> {
            var asked = new int[1];
            return (a, b) -> {
                var result = MainMeshContact.meshVsMesh(a, b);
                if (asked[0]++ != 1) {
                    return result;
                }
                return result.collides ? CollisionResult.noCollision()
                                       : CollisionResult.collision(new Point3f(), new Vector3f(0, 1, 0), 0);
            };
        };

        var apart = failures(floor(), Settings.read(name -> null), oneSided).stream()
                                                                               .filter(s -> s.startsWith("disagrees: "))
                                                                               .count();

        assertTrue(apart > 0, apart + " disagreements");
    }

    @Test
    void worseIsBothMoreMovesAndMoreDistance() {
        var main = outcome(Fate.RIGHT, 2, 1.0, false);

        assertFalse(MeshContactComparison.worse(main, outcome(Fate.RIGHT, 3, 1.0, false)));
        assertFalse(MeshContactComparison.worse(main, outcome(Fate.RIGHT, 3, 0.9, false)));
        assertFalse(MeshContactComparison.worse(main, outcome(Fate.RIGHT, 2, 1.1, false)));
        assertTrue(MeshContactComparison.worse(main, outcome(Fate.RIGHT, 3, 1.1, false)));
        assertTrue(MeshContactComparison.worse(main, outcome(Fate.RIGHT, 2, 1.0, true)));
    }

    /** A malformed answer, a throw or no number is worse whether or not {@code main} does what the scene asks. */
    @Test
    void worseIsAMalformedAnswerOrNoneWhereMainHasOne() {
        var failed = outcome(Fate.STILL_OVERLAPPING, 8, 1, false);
        var malformed = new Outcome(Fate.STILL_OVERLAPPING, 8, 1, false, true, false, false);

        assertTrue(MeshContactComparison.worse(failed, malformed));
        assertFalse(MeshContactComparison.worse(malformed, malformed));
        assertTrue(MeshContactComparison.worse(outcome(Fate.RIGHT, 1, 1, false),
                                               new Outcome(Fate.RIGHT, 1, 1, false, true, false, false)));
        assertTrue(MeshContactComparison.worse(failed, outcome(Fate.THREW, 0, 0, false)));
        assertTrue(MeshContactComparison.worse(failed, outcome(Fate.NON_FINITE, 0, 0, false)));
        assertFalse(MeshContactComparison.worse(outcome(Fate.THREW, 0, 0, false), outcome(Fate.NON_FINITE, 0, 0, false)));
        assertFalse(MeshContactComparison.worse(failed, outcome(Fate.TUNNELLED, 8, 9, false)));
    }

    @Test
    void lostIsWhatMainDoesAndTheOtherDoesNot() {
        var right = outcome(Fate.RIGHT, 1, 1, false);
        var apart = outcome(Fate.APART, 0, 0, false);
        for (var fate : Fate.values()) {
            var other = outcome(fate, 1, 1, false);
            var failed = fate != Fate.RIGHT && fate != Fate.APART;
            assertEquals(failed, MeshContactComparison.lost(right, other, true), fate.name());
            assertEquals(failed, MeshContactComparison.lost(apart, other, true), fate.name());
            assertEquals(fate == Fate.THREW || fate == Fate.STILL_OVERLAPPING || fate == Fate.WRONG_SIDE,
                         MeshContactComparison.lost(right, other, false), fate.name());
            assertFalse(MeshContactComparison.lost(outcome(Fate.TUNNELLED, 1, 1, false), other, true), fate.name());
        }
    }

    /** What the scene asks, then no false contact, then fewer moves, then less distance, each before the next. */
    @Test
    void theBetterOfTwoOutcomes() {
        assertBetter(outcome(Fate.RIGHT, 8, 9, true), outcome(Fate.STILL_OVERLAPPING, 1, 1, false));
        assertBetter(outcome(Fate.APART, 0, 0, false), outcome(Fate.THREW, 0, 0, false));
        assertBetter(outcome(Fate.RIGHT, 8, 9, false), outcome(Fate.RIGHT, 1, 1, true));
        assertBetter(outcome(Fate.RIGHT, 1, 9, false), outcome(Fate.RIGHT, 2, 1, false));
        assertBetter(outcome(Fate.RIGHT, 2, 1, false), outcome(Fate.RIGHT, 2, 2, false));
    }

    private static void assertBetter(Outcome better, Outcome than) {
        assertEquals(better, MeshContactComparison.better(better, than));
        assertEquals(better, MeshContactComparison.better(than, better));
    }

    private static Outcome outcome(Fate fate, int moves, double distance, boolean falseContact) {
        return new Outcome(fate, moves, distance, falseContact, false, false, false);
    }
}
