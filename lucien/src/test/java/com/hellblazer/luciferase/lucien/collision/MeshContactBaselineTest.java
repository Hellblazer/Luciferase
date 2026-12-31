// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.collision.CollisionShape.CollisionResult;
import com.hellblazer.luciferase.lucien.collision.MeshContactGrader.Score;
import com.hellblazer.luciferase.lucien.collision.MeshContactScenes.Kind;
import com.hellblazer.luciferase.lucien.collision.MeshContactScenes.Model;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the mesh against mesh contact of this build scores, over {@link MeshContactScenes} graded by
 * {@link MeshContactGrader}, against what is recorded in {@code mesh-contact-main-baseline.tsv}. The counts are exact:
 * a change to the contact shows here, and the record of {@code main} is what a later rule is compared with.
 * <p>
 * {@code -Dmeshcontact.shifts=n} grades {@code n} shifts of the seeds. Those past the three recorded are printed and
 * not asserted.
 */
@Timeout(60)
class MeshContactBaselineTest {

    private static final int[]  RECORDED = { 0, 1000, 2000 };
    private static final String RECORD   = "mesh-contact-main-baseline.tsv";

    static Stream<String> kinds() {
        return MeshContactScenes.KINDS.stream().map(Kind::name);
    }

    @ParameterizedTest
    @MethodSource("kinds")
    void theContactScoresAsRecorded(String name) {
        var kind = MeshContactScenes.KINDS.stream().filter(k -> k.name().equals(name)).findFirst().orElseThrow();
        var differ = new int[1];
        MeshContactGrader.Rule rule = (first, second) -> {
            var result = first.collidesWith(second);
            if (!same(result, MainMeshContact.meshVsMesh(first, second))) {
                differ[0]++;
            }
            return result;
        };
        var rows = new ArrayList<String>();
        for (var i = 0; i < Math.max(RECORDED.length, Integer.getInteger("meshcontact.shifts", 0)); i++) {
            var shift = i * 1000;
            Score score = MeshContactGrader.grade(kind, shift, rule);
            var row = name + "\t" + shift + "\t" + score.row().replace(' ', '\t');
            System.out.println(row);
            if (i < RECORDED.length) {
                rows.add(row);
            }
        }

        assertEquals(String.join("\n", recorded(name + "\t")), String.join("\n", rows),
                     "columns: kind shift " + Score.COLUMNS);
        assertEquals(0, differ[0], "answers that are not those of the frozen copy of main");
    }

    private static boolean same(CollisionResult a, CollisionResult b) {
        return a.collides == b.collides && Float.compare(a.penetrationDepth, b.penetrationDepth) == 0
        && Objects.equals(a.contactPoint, b.contactPoint) && Objects.equals(a.normalFromFirst(), b.normalFromFirst())
        && a.contactManifold.equals(b.contactManifold);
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

    // Corners that are no numbers: what is done with them is recorded, and nothing is said of what should be

    private static final int BAD_SCENES = 40;

    /** A floor scene with one corner of the body or the floor, one that a triangle has or not, no number. */
    @Test
    void whatIsDoneWithCornersThatAreNoNumbers() {
        var floor = MeshContactScenes.KINDS.getFirst();
        var rows = new ArrayList<String>();
        for (var variant = 0; variant < 8; variant++) {
            var ofBody = (variant & 1) == 0;
            var used = (variant & 2) == 0;
            var infinite = (variant & 4) != 0;
            var name = "bad vertex: " + (ofBody ? "body" : "floor") + (used ? " used " : " unused ")
                       + (infinite ? "infinite" : "NaN");
            for (var shift : RECORDED) {
                // built, answered: threw building, threw answering, contact, contact of no number, no contact, and
                // of those last, where the scene as it was has the body in the floor
                var count = new int[6];
                for (var index = 0; index < BAD_SCENES; index++) {
                    var scene = floor.scene(shift, index);
                    var random = MeshContactScenes.random(floor.seed(shift, index) * 8 + variant);
                    var bad = infinite ? random.nextBoolean() ? Float.POSITIVE_INFINITY : Float.NEGATIVE_INFINITY
                                       : Float.NaN;
                    var body = ofBody ? spoiled(scene.body(), used, bad, random) : scene.body();
                    var obstacle = ofBody ? scene.obstacle() : spoiled(scene.obstacle(), used, bad, random);
                    var sunk = !scene.kind().equals("resting");
                    MeshShape first;
                    MeshShape second;
                    try {
                        first = body.mesh();
                        second = obstacle.mesh();
                    } catch (RuntimeException e) {
                        count[0]++;
                        continue;
                    }
                    try {
                        var result = first.collidesWith(second);
                        assertTrue(same(result, MainMeshContact.meshVsMesh(first, second)), name);
                        if (!result.collides) {
                            count[4]++;
                            count[5] += sunk ? 1 : 0;
                        } else if (finite(result)) {
                            count[2]++;
                        } else {
                            count[3]++;
                        }
                    } catch (RuntimeException e) {
                        count[1]++;
                    }
                }
                rows.add(name + "\t" + shift + "\t" + count[0] + "\t" + count[1] + "\t" + count[2] + "\t" + count[3]
                         + "\t" + count[4] + "\t" + count[5]);
            }
        }
        rows.forEach(System.out::println);

        assertEquals(String.join("\n", recorded("bad vertex:")), String.join("\n", rows));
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

    private static boolean finite(CollisionResult result) {
        var normal = result.contactNormal;
        var point = result.contactPoint;
        return Float.isFinite(result.penetrationDepth) && Float.isFinite(normal.x + normal.y + normal.z)
        && Float.isFinite(point.x + point.y + point.z);
    }
}
