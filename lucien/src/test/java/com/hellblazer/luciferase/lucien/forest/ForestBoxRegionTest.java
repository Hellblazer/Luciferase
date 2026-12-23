// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A forest's region query answers by an entity's box, as its trees' indexes do, and by the position of an entity that
 * has none. The boxes reach out of the cells they are filed in and out of the boxes of their trees.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class ForestBoxRegionTest {

    private static final int TREE = 16_384;

    @Test
    void aRegionQueryFindsABoxWhereverItReaches() {
        var forest = new Forest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig());
        var boxes = new LinkedHashMap<LongEntityID, EntityBounds>();
        var ids = new SequentialLongIDGenerator();
        var random = new Random(0xf0e);
        for (int tree = 0; tree < 2; tree++) {
            AbstractSpatialIndex<MortonKey, LongEntityID, String> index = new Octree<>(new SequentialLongIDGenerator());
            var treeId = forest.addTree(index);
            var low = tree * TREE;
            forest.getTree(treeId)
                  .expandGlobalBounds(new EntityBounds(new Point3f(low, 0, 0), new Point3f(low + TREE, TREE, TREE)));
            for (int i = 0; i < 200; i++) {
                var p = new Point3f(low + 2000 + random.nextFloat() * (TREE - 4000),
                                    2000 + random.nextFloat() * (TREE - 4000),
                                    2000 + random.nextFloat() * (TREE - 4000));
                var id = ids.generateID();
                if (i % 2 == 0) {
                    var half = 10 + random.nextFloat() * 1900;
                    var box = new EntityBounds(new Point3f(p.x - half, p.y - half, p.z - half),
                                               new Point3f(p.x + half, p.y + half, p.z + half));
                    index.insert(id, p, (byte) 10, "e", box);
                    boxes.put(id, box);
                } else {
                    index.insert(id, p, (byte) 10, "e");
                    boxes.put(id, new EntityBounds(p, p));
                }
            }
        }

        var missed = new TreeSet<String>();
        var all = boxes.entrySet().stream().toList();
        for (int query = 0; query < 300; query++) {
            var target = all.get(random.nextInt(all.size())).getValue();
            var max = target.getMax();
            var cube = new Spatial.Cube(max.x - 1.5f, max.y - 1.5f, max.z - 1.5f, 3);
            compare(forest, boxes, cube, "cube", missed);
            compare(forest, boxes, new Spatial.aabb(max.x - 1.5f, max.y - 1.5f, max.z - 1.5f, max.x + 1.5f,
                                                    max.y + 1.5f, max.z + 1.5f), "aabb", missed);
            compare(forest, boxes, new Spatial.Parallelepiped(max.x - 1.5f, max.y - 1.5f, max.z - 1.5f, 3, 3, 3),
                    "parallelepiped", missed);
            compare(forest, boxes, new Spatial.Sphere(max.x + 1, max.y + 1, max.z + 1, 2), "sphere", missed);
        }
        assertEquals(Set.of(), missed);
    }

    private static void compare(Forest<MortonKey, LongEntityID, String> forest, Map<LongEntityID, EntityBounds> boxes,
                                Spatial region, String shape, Set<String> missed) {
        var expected = boxes.entrySet()
                            .stream()
                            .filter(e -> meets(region, e.getValue()))
                            .map(Map.Entry::getKey)
                            .collect(Collectors.toSet());
        var found = forest.findEntitiesInRegion(region);
        if (!Set.copyOf(found).equals(expected)) {
            missed.add(shape);
        }
    }

    private static boolean meets(Spatial region, EntityBounds box) {
        var min = box.getMin();
        var max = box.getMax();
        if (region instanceof Spatial.Sphere sphere) {
            var x = Math.max(0, Math.max(min.x - sphere.centerX(), sphere.centerX() - max.x));
            var y = Math.max(0, Math.max(min.y - sphere.centerY(), sphere.centerY() - max.y));
            var z = Math.max(0, Math.max(min.z - sphere.centerZ(), sphere.centerZ() - max.z));
            return x * x + y * y + z * z <= sphere.radius() * sphere.radius();
        }
        var low = switch (region) {
            case Spatial.Cube c -> new float[] { c.originX(), c.originY(), c.originZ(), c.originX() + c.extent(),
                                                 c.originY() + c.extent(), c.originZ() + c.extent() };
            case Spatial.aabb a -> new float[] { a.originX(), a.originY(), a.originZ(), a.extentX(), a.extentY(),
                                                 a.extentZ() };
            case Spatial.Parallelepiped p -> new float[] { p.originX(), p.originY(), p.originZ(),
                                                           p.originX() + p.extentX(), p.originY() + p.extentY(),
                                                           p.originZ() + p.extentZ() };
            default -> throw new IllegalArgumentException(region.toString());
        };
        return min.x <= low[3] && max.x >= low[0] && min.y <= low[4] && max.y >= low[1] && min.z <= low[5]
        && max.z >= low[2];
    }
}
