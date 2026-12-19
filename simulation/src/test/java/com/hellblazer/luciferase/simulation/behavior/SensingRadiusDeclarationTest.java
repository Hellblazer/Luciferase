package com.hellblazer.luciferase.simulation.behavior;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-024 step 1b (Luciferase-rfxk9.2): {@link EntityBehavior#sensingRadius()} is declared here and
 * enforced in step 1c. Prey and pack hunters declare the radius they query with; every other behaviour
 * keeps the default of zero.
 */
class SensingRadiusDeclarationTest {

    private static final WorldBounds WORLD = new WorldBounds(0f, 512f);

    @Test
    void aBehaviourThatDeclaresNothingSensesItsOwnBubbleOnly() {
        EntityBehavior plain = new EntityBehavior() {
            @Override
            public Vector3f computeVelocity(String entityId, Point3f position, Vector3f velocity,
                                            EnhancedBubble bubble, float deltaTime) {
                return velocity;
            }

            @Override
            public float getAoiRadius() {
                return 35f;
            }

            @Override
            public float getMaxSpeed() {
                return 1f;
            }
        };

        assertEquals(0f, plain.sensingRadius());
    }

    @Test
    void preyDeclareTheRadiusTheyQueryWith_notTheirAoi() {
        var prey = new PreyBehavior(35.0f, 18.0f, 25.0f, 0.6f, 1.5f, 1.0f, 1.0f, 3.0f, WORLD, new Random(1));

        assertEquals(42f, prey.sensingRadius(), 1e-4f, "1.2 times an area of interest of 35");
        assertEquals(35f, prey.getAoiRadius(), "getAoiRadius is unchanged");
        assertTrue(prey.sensingRadius() > prey.getAoiRadius(), "the AOI would under-ghost by 7");
    }

    @Test
    void preyRadiusFollowsTheirAoi() {
        var prey = new PreyBehavior(10.0f, 18.0f, 25.0f, 0.6f, 1.5f, 1.0f, 1.0f, 3.0f, WORLD, new Random(1));

        assertEquals(12f, prey.sensingRadius(), 1e-4f);
    }

    @Test
    void packHuntersDeclareTheirAoi() {
        var pack = new PackHuntingBehavior(45.0f, 13.0f, 18.0f, 0.8f, WORLD, new Random(2));

        assertEquals(45f, pack.sensingRadius());
        assertEquals(pack.getAoiRadius(), pack.sensingRadius());
    }

    @Test
    void theOtherBehavioursKeepTheDefaultOfZero() {
        assertEquals(0f, new PredatorBehavior().sensingRadius());
        assertEquals(0f, new FlockingBehavior().sensingRadius());
        assertEquals(0f, new RandomWalkBehavior(1L).sensingRadius());
    }
}
