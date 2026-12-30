// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.collision.BoxShape;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.prism.PrismKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The level an entity was asked for goes with it from tree to tree, whatever cells hold it: in the new tree it is found
 * at that level, and a change of its box files it for that level.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class ForestRefileLevelTest {

    private static final byte    LEVEL = 10;
    /** In world 65536, inside one cell of level 10 (64 wide), and so is the place a migration takes it to. */
    private static final Point3f AT    = new Point3f(10_020, 9_010, 5_000);
    private static final Point3f FAR   = new Point3f(20_020, 9_010, 5_000);

    /** Prism boxes: one filed coarser than asked, and one filed in the root prisms. */
    enum Box {
        COARSENED(300), ROOT(40_000);

        private final float half;

        Box(float half) {
            this.half = half;
        }

        EntityBounds at(Point3f centre) {
            return new BoxShape(new Point3f(centre), half, half, half).getAABB();
        }
    }

    private final LongEntityID id = new LongEntityID(1);

    private static Prism<LongEntityID, String> prism() {
        return new Prism<>(new SequentialLongIDGenerator(), 65_536, 21);
    }

    private Prism<LongEntityID, String> prismHolding(Box box) {
        var source = prism();
        source.insert(id, AT, LEVEL, "a", box.at(AT));
        var cells = source.getEntityLocations(id);
        assertTrue(cells.stream().allMatch(key -> key.getLevel() < LEVEL), "filed coarser: " + cells);
        assertEquals(box == Box.ROOT, cells.stream().anyMatch(key -> key.getLevel() == 0), "at the root: " + cells);
        return source;
    }

    /** Found where asked, and filed for that level again when its box goes. */
    private void assertCarried(Prism<LongEntityID, String> target, Point3f at) {
        assertAll(() -> assertTrue(target.lookup(at, LEVEL).contains(id), "found at the level asked"),
                  () -> assertEquals(LEVEL, target.getEntityManager().getInsertLevel(id), "the level asked"));

        var small = new BoxShape(new Point3f(at), 10, 10, 10);
        target.setCollisionShape(id, small);

        assertTrue(target.getEntityLocations(id).stream().allMatch(key -> key.getLevel() == LEVEL),
                   "a small box is filed at the level asked: " + target.getEntityLocations(id));
        target.setCollisionShape(id, null);
        assertTrue(target.lookup(at, LEVEL).contains(id), "a point again, found at the level asked");
    }

    @ParameterizedTest
    @EnumSource(Box.class)
    void aCopyCarriesTheLevelAsked(Box box) {
        var forest = new Forest<PrismKey, LongEntityID, String>();
        var source = prismHolding(box);
        var target = prism();
        var node = forest.getTree(forest.addTree(target));

        forest.copyEntity(source, id, AT, node);

        assertCarried(target, AT);
    }

    @ParameterizedTest
    @EnumSource(Box.class)
    void aMigrationCarriesTheLevelAsked(Box box) {
        var forest = new Forest<PrismKey, LongEntityID, String>();
        var to = new String[1];
        var manager = new ForestEntityManager<>(forest, new SequentialLongIDGenerator(),
                                                new ForestEntityManager.RoundRobinStrategy<>() {
                                                    @Override
                                                    public String shouldMigrate(LongEntityID entityId,
                                                                                String currentTree,
                                                                                Point3f newPosition,
                                                                                Forest<PrismKey, LongEntityID, String> in) {
                                                        return to[0];
                                                    }
                                                });
        var source = prism();
        var target = prism();
        var first = forest.addTree(source);
        var second = forest.addTree(target);
        manager.insertInto(first, id, "a", AT, null);
        source.updateEntity(id, AT, LEVEL);
        source.setCollisionShape(id, new BoxShape(new Point3f(AT), box.half, box.half, box.half));
        assertTrue(source.getEntityLocations(id).stream().allMatch(key -> key.getLevel() < LEVEL),
                   "filed coarser: " + source.getEntityLocations(id));
        to[0] = second;

        assertTrue(manager.updatePosition(id, FAR));

        assertCarried(target, FAR);
    }

    @ParameterizedTest
    @EnumSource(Box.class)
    void aLoadBalancerMoveCarriesTheLevelAsked(Box box) {
        var source = prismHolding(box);
        var target = prism();
        var plan = new ForestLoadBalancer.MigrationPlan<>(0, 1, Set.of(id), 0.5);

        new ForestLoadBalancer<PrismKey, LongEntityID, String>().executeMigration(plan, Map.of(0, source, 1, target),
                                                                                  (entity, point) -> point.set(AT));

        assertCarried(target, AT);
    }

    /** A split passes a point down; a copy files it in the cell it was held in, and keeps the level asked for. */
    @Test
    void aLoadBalancerMoveOfAPointASplitPassedDownKeepsTheLevelAsked() {
        var ids = new SequentialLongIDGenerator();
        var source = new Octree<LongEntityID, String>(ids, 1, (byte) 21, EntitySpanningPolicy.withSpanning());
        var target = new Octree<LongEntityID, String>(ids, 1, (byte) 21, EntitySpanningPolicy.withSpanning());
        source.insert(id, AT, LEVEL, "a");
        source.insert(new LongEntityID(2), new Point3f(AT.x - 1400, AT.y, AT.z), LEVEL, "b");
        source.insert(new LongEntityID(3), new Point3f(AT.x - 1400, AT.y - 700, AT.z), LEVEL, "c");
        assertTrue(source.getEntityLocations(id).stream().allMatch(key -> key.getLevel() > LEVEL),
                   "passed down: " + source.getEntityLocations(id));
        var plan = new ForestLoadBalancer.MigrationPlan<>(0, 1, Set.of(id), 0.5);

        new ForestLoadBalancer<MortonKey, LongEntityID, String>().executeMigration(plan, Map.of(0, source, 1, target),
                                                                                  (entity, point) -> point.set(AT));

        assertTrue(target.containsEntity(id));
        assertEquals(LEVEL, target.getEntityManager().getInsertLevel(id));
    }
}
