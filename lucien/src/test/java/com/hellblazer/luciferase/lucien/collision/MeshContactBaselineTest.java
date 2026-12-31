// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.collision.CollisionShape.CollisionResult;
import com.hellblazer.luciferase.lucien.collision.MeshContactGrader.Fate;
import com.hellblazer.luciferase.lucien.collision.MeshContactGrader.Order;
import com.hellblazer.luciferase.lucien.collision.MeshContactGrader.Rule;
import com.hellblazer.luciferase.lucien.collision.MeshContactGrader.Score;
import com.hellblazer.luciferase.lucien.collision.MeshContactScenes.Model;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the mesh against mesh contact of {@code main} ({@link MainMeshContact}) scores over {@link MeshContactScenes}
 * graded by {@link MeshContactGrader}, in both orders of the names, against what is recorded in
 * {@code mesh-contact-main-baseline.tsv}. The counts are exact. A later rule is compared with {@code main} scene by
 * scene ({@link MeshContactComparison}); the record is what {@code main} scored and does not follow the production code.
 * <p>
 * A row is the kind, the sub-kind (where a kind is recorded by its sub-kinds, else {@code all}), the order, the shift
 * and the numbers of a {@link Score}. For scenes sunk past their middle there are also the indices of those that
 * {@code main} gets right.
 */
@Timeout(60)
class MeshContactBaselineTest {

    private static final int[]       SHIFTS  = { 0, 1000, 2000 };
    private static final String      RECORD  = "mesh-contact-main-baseline.tsv";
    private static final Set<String> BY_SUB  = Set.of("floor and solids", "damaged solids", "past its middle");
    private static final String      INDICES = "past its middle";

    /** One case for each kind, order and shift, so that no case comes near the hang guard on a slow machine. */
    static Stream<Arguments> cases() {
        return MeshContactScenes.KINDS.stream()
                                      .flatMap(kind -> Arrays.stream(Order.values())
                                                             .flatMap(order -> Arrays.stream(SHIFTS)
                                                                                     .mapToObj(shift -> Arguments.of(
                                                                                     kind.name(), order, shift))));
    }

    @ParameterizedTest
    @MethodSource("cases")
    void mainScoresAsRecorded(String name, Order order, int shift) {
        var kind = MeshContactScenes.KINDS.stream().filter(k -> k.name().equals(name)).findFirst().orElseThrow();
        var rows = new ArrayList<String>();
        var rule = order.of(MainMeshContact::meshVsMesh);
        var orderName = order == Order.BODY_FIRST ? "body first" : "obstacle first";
        var scores = new TreeMap<String, Score>();
        var right = new LinkedHashMap<String, List<String>>();
        for (var index = 0; index < kind.count(); index++) {
            var scene = kind.scene(shift, index);
            var sub = BY_SUB.contains(name) ? scene.kind() : "all";
            var outcome = MeshContactGrader.grade(scene, kind.seed(shift, index), rule,
                                                  scores.computeIfAbsent(sub, s -> new Score()));
            if (name.equals(INDICES)) {
                var of = right.computeIfAbsent(sub, s -> new ArrayList<>());
                if (outcome.fate() == Fate.RIGHT) {
                    of.add(Integer.toString(index));
                }
            }
        }
        scores.forEach((sub, score) -> rows.add(String.join("\t", name, sub, orderName, "" + shift,
                                                            score.row().replace(' ', '\t'))));
        right.forEach((sub, indices) -> rows.add(String.join("\t", name, "right " + sub, orderName, "" + shift,
                                                             String.join(",", indices))));
        rows.forEach(System.out::println);

        var recorded = recorded(name + "\t").stream().filter(line -> {
            var fields = line.split("\t");
            return fields[2].equals(orderName) && fields[3].equals("" + shift);
        }).toList();
        assertFalse(recorded.isEmpty(), "nothing is recorded for " + name + ", " + orderName + ", shift " + shift);
        assertEquals(String.join("\n", recorded), String.join("\n", rows),
                     "columns: kind sub-kind order shift " + Score.COLUMNS);
    }

    private static List<String> recorded(String start) {
        try (var in = new BufferedReader(new InputStreamReader(
        Objects.requireNonNull(MeshContactBaselineTest.class.getResourceAsStream("/" + RECORD), RECORD),
        StandardCharsets.UTF_8))) {
            return in.lines().filter(line -> line.startsWith(start)).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // Corners that are no numbers: what main does with them is recorded, and nothing is said of what should be

    static final int BAD_SCENES  = 40;
    static final int BAD_VARIANTS = 8;

    /**
     * The meshes of a floor scene with one corner no number, of the body or the floor (variant bit 1), one that a
     * triangle has or one that none has (bit 2), NaN or infinite (bit 4).
     */
    static Model[] spoiled(int variant, int shift, int index) {
        var floor = MeshContactScenes.KINDS.getFirst();
        var scene = floor.scene(shift, index);
        var random = MeshContactScenes.random(floor.seed(shift, index) * BAD_VARIANTS + variant);
        var bad = (variant & 4) != 0 ? random.nextBoolean() ? Float.POSITIVE_INFINITY : Float.NEGATIVE_INFINITY
                                     : Float.NaN;
        var used = (variant & 2) == 0;
        return (variant & 1) == 0 ? new Model[] { spoiled(scene.body(), used, bad, random), scene.obstacle() }
                                  : new Model[] { scene.body(), spoiled(scene.obstacle(), used, bad, random) };
    }

    private static Model spoiled(Model model, boolean used, float bad, Random random) {
        var corners = new ArrayList<>(model.corners());
        var at = used ? model.faces().get(random.nextInt(model.faces().size()))[random.nextInt(3)] : -1;
        var corner = new Point3f(used ? corners.get(at) : corners.getFirst());
        switch (random.nextInt(3)) {
            case 0 -> corner.x = bad;
            case 1 -> corner.y = bad;
            default -> corner.z = bad;
        }
        if (used) {
            corners.set(at, corner);
        } else {
            corners.add(corner);
        }
        return new Model(corners, model.faces());
    }

    /**
     * What a rule does with the spoiled scenes of one variant and shift: how many it threw building, threw answering,
     * reported a contact, reported a contact with a part that is no number, reported none, and of those last, where the
     * scene as it was has the body in the floor.
     */
    private static int[] count(Rule rule, int variant, int shift) {
        var floor = MeshContactScenes.KINDS.getFirst();
        var count = new int[6];
        for (var index = 0; index < BAD_SCENES; index++) {
            var models = spoiled(variant, shift, index);
            MeshShape first;
            MeshShape second;
            try {
                first = models[0].mesh();
                second = models[1].mesh();
            } catch (RuntimeException e) {
                count[0]++;
                continue;
            }
            try {
                var result = rule.apply(first, second);
                if (!result.collides) {
                    count[4]++;
                    count[5] += floor.scene(shift, index).kind().equals("resting") ? 0 : 1;
                } else if (MeshContactGrader.finite(result)) {
                    count[2]++;
                } else {
                    count[3]++;
                }
            } catch (RuntimeException e) {
                count[1]++;
            }
        }
        return count;
    }

    @Test
    void whatMainDoesWithCornersThatAreNoNumbersIsAsRecorded() {
        var rows = new ArrayList<String>();
        for (var variant = 0; variant < BAD_VARIANTS; variant++) {
            var name = "bad vertex: " + ((variant & 1) == 0 ? "body" : "floor") + ((variant & 2) == 0 ? " used "
                                                                                                      : " unused ")
                       + ((variant & 4) != 0 ? "infinite" : "NaN");
            for (var shift : SHIFTS) {
                var row = new StringBuilder(name).append('\t').append(shift);
                for (var n : count(MainMeshContact::meshVsMesh, variant, shift)) {
                    row.append('\t').append(n);
                }
                rows.add(row.toString());
            }
        }
        rows.forEach(System.out::println);

        assertEquals(String.join("\n", recorded("bad vertex:")), String.join("\n", rows));
    }

    /** The count of contacts with a part that is no number can be other than nought: such a contact is counted so. */
    @Test
    void aContactThatIsNoNumberIsCountedAsOne() {
        var none = new Point3f(Float.NaN, 0, 0);
        var count = count((first, second) -> CollisionResult.collision(none, new Vector3f(0, 1, 0), 1), 0,
                          0);

        assertEquals(BAD_SCENES, count[3]);
        assertTrue(count[2] == 0 && count[4] == 0);
    }
}
