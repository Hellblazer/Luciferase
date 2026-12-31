// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.collision.CollisionShape.CollisionResult;
import com.hellblazer.luciferase.lucien.collision.MeshContactScenes.Kind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import javax.vecmath.Tuple3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * That the mesh against mesh contact of this build is still the one {@link MainMeshContact} is a copy of, answer for
 * answer and bit for bit. The change that gives the production code another rule deletes this class; the record of what
 * {@code main} scored ({@link MeshContactBaselineTest}) and the copy stay.
 */
@Timeout(60)
class MeshContactMainCopyTest {

    static Stream<String> kinds() {
        return MeshContactScenes.KINDS.stream().map(Kind::name);
    }

    /** Where the scene is met, where it is moved to if it is, and half way back out, in both orders of the names. */
    @ParameterizedTest
    @MethodSource("kinds")
    void theContactAnswersAsTheCopyOfMain(String name) {
        var kind = MeshContactScenes.KINDS.stream().filter(k -> k.name().equals(name)).findFirst().orElseThrow();
        for (var shift : new int[] { 0, 1000, 2000 }) {
            for (var index = 0; index < kind.count(); index++) {
                var scene = kind.scene(shift, index);
                var body = scene.body().mesh();
                var obstacle = scene.obstacle().mesh();
                var at = name + " seed " + kind.seed(shift, index);
                assertSameBothWays(body, obstacle, at);
                if (scene.offset().lengthSquared() > 0) {
                    body.translate(scene.offset());
                    obstacle.translate(scene.offset());
                    assertSameBothWays(body, obstacle, at + " moved away");
                }
                var back = new Vector3f(scene.way().get());
                back.scale(0.5f);
                body.translate(back);
                assertSameBothWays(body, obstacle, at + " half way back");
            }
        }
    }

    @Test
    void theContactAnswersAsTheCopyWhereACornerIsNoNumber() {
        for (var variant = 0; variant < MeshContactBaselineTest.BAD_VARIANTS; variant++) {
            for (var shift : new int[] { 0, 1000, 2000 }) {
                for (var index = 0; index < MeshContactBaselineTest.BAD_SCENES; index++) {
                    var models = MeshContactBaselineTest.spoiled(variant, shift, index);
                    assertSameBothWays(models[0].mesh(), models[1].mesh(),
                                       "variant " + variant + " shift " + shift + " index " + index);
                }
            }
        }
    }

    /** Bits are compared, so that an answer that is no number is one answer and a turned normal another. */
    @Test
    void answersAreToldApartByTheirBits() {
        var point = new Point3f(1, 2, 3);
        var up = new Vector3f(0, 1, 0);
        var none = new Point3f(Float.NaN, 2, 3);

        assertEquals(bits(CollisionResult.collision(none, up, 1)), bits(CollisionResult.collision(none, up, 1)));
        assertNotEquals(bits(CollisionResult.collision(point, up, 1)),
                        bits(CollisionResult.collision(point, new Vector3f(0, -1, 0), 1)));
        assertNotEquals(bits(CollisionResult.collision(point, up, 1)),
                        bits(CollisionResult.collision(point, up, Math.nextUp(1f))));
        assertNotEquals(bits(CollisionResult.collision(point, up, 1)),
                        bits(CollisionResult.collision(point, up, 1, List.of(point, point))));
    }

    private static void assertSameBothWays(MeshShape first, MeshShape second, String at) {
        assertEquals(bits(MainMeshContact.meshVsMesh(first, second)), bits(first.collidesWith(second)), at);
        assertEquals(bits(MainMeshContact.meshVsMesh(second, first)), bits(second.collidesWith(first)),
                     at + ", named the other way");
    }

    private static List<Integer> bits(CollisionResult result) {
        var bits = new ArrayList<Integer>();
        bits.add(result.collides ? 1 : 0);
        bits.add(Float.floatToIntBits(result.penetrationDepth));
        add(bits, result.contactPoint);
        add(bits, result.contactNormal);
        add(bits, result.normalFromFirst());
        bits.add(result.contactManifold.size());
        result.contactManifold.forEach(p -> add(bits, p));
        return bits;
    }

    private static void add(List<Integer> bits, Tuple3f tuple) {
        bits.add(tuple == null ? 0 : 1);
        if (tuple != null) {
            bits.add(Float.floatToIntBits(tuple.x));
            bits.add(Float.floatToIntBits(tuple.y));
            bits.add(Float.floatToIntBits(tuple.z));
        }
    }
}
