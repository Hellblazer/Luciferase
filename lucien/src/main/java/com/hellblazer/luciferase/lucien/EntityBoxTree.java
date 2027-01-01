// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.entity.EntityManager;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.function.BiPredicate;
import java.util.function.ToDoubleBiFunction;

/**
 * The boxes of an index's entities in a {@link BoxTree}, for the two queries that go by boxes and not by cells: {@link AbstractSpatialIndex#nearestEntity} and {@link AbstractSpatialIndex#visitEntitiesIn}.
 * The tree is built over the entities' boxes and does not read the index's cells or nodes. A node does keep the union of
 * the boxes of its entities, but a flat index has no hierarchy over its cells by which to prune with those unions, so
 * these queries take their hierarchy from the boxes themselves. It is the same for every kind of index and does not
 * depend on the level an entity was inserted at.
 * <p>
 * An entity's box is its bounds, or with none its position, as for {@link AbstractSpatialIndex#entitiesInRegion}. An
 * entity whose box has a coordinate that is no number meets no region and is at no distance, and is left out.
 * <p>
 * A tree is a snapshot: it is made at one {@link EntityManager#modificationCount()}, never changes, and is current while
 * the count is the same.
 *
 * @param <ID>      the entity identifier type
 * @param <Content> the entity content type
 */
final class EntityBoxTree<ID extends EntityID, Content> {

    private final long      version;
    private final ID[]      ids;
    private final Content[] contents;
    private final BoxTree   tree;

    @SuppressWarnings("unchecked")
    private EntityBoxTree(ArrayList<ID> found, ArrayList<Content> with, float[] corners, long version) {
        this.version = version;
        ids = (ID[]) found.toArray(new EntityID[0]);
        contents = (Content[]) with.toArray();
        // not BoxTree.of: a box an entity was given with its corners the wrong way round is taken as it is
        tree = new BoxTree(corners);
    }

    /** The tree of the entities as the manager holds them, at the count {@code version} read before this call. */
    static <Key extends SpatialKey<Key>, ID extends EntityID, Content> EntityBoxTree<ID, Content> of(
    EntityManager<Key, ID, Content> entities, long version) {
        var found = new ArrayList<ID>(entities.getEntityCount());
        var with = new ArrayList<Content>(entities.getEntityCount());
        var corners = new float[6 * entities.getEntityCount()];
        for (var id : entities.getAllEntityIds()) {
            var bounds = entities.getEntityBounds(id);
            float loX, loY, loZ, hiX, hiY, hiZ;
            if (bounds != null) {
                loX = bounds.getMinX();
                loY = bounds.getMinY();
                loZ = bounds.getMinZ();
                hiX = bounds.getMaxX();
                hiY = bounds.getMaxY();
                hiZ = bounds.getMaxZ();
            } else {
                var p = entities.getEntityPosition(id);
                if (p == null) {
                    continue;
                }
                loX = hiX = p.x;
                loY = hiY = p.y;
                loZ = hiZ = p.z;
            }
            if (Float.isNaN(loX) || Float.isNaN(loY) || Float.isNaN(loZ) || Float.isNaN(hiX) || Float.isNaN(hiY)
            || Float.isNaN(hiZ)) {
                continue;
            }
            var at = 6 * found.size();
            if (at + 6 > corners.length) {
                corners = Arrays.copyOf(corners, 2 * at + 6);
            }
            corners[at] = loX;
            corners[at + 1] = loY;
            corners[at + 2] = loZ;
            corners[at + 3] = hiX;
            corners[at + 4] = hiY;
            corners[at + 5] = hiZ;
            found.add(id);
            with.add(entities.getEntityContent(id));
        }
        return new EntityBoxTree<>(found, with, Arrays.copyOf(corners, 6 * found.size()), version);
    }

    long version() {
        return version;
    }

    /** See {@link AbstractSpatialIndex#visitEntitiesIn}. */
    boolean visit(VolumeBounds region, BiPredicate<? super ID, ? super Content> visitor) {
        return tree.visit(region.minX(), region.minY(), region.minZ(), region.maxX(), region.maxY(), region.maxZ(),
                          i -> visitor.test(ids[i], contents[i]));
    }

    /** See {@link AbstractSpatialIndex#nearestEntity}. */
    AbstractSpatialIndex.NearestEntity<ID, Content> nearest(Point3f query, double maxDistance,
                                                           ToDoubleBiFunction<? super ID, ? super Content> distance) {
        var found = tree.nearest(query.x, query.y, query.z, maxDistance, i -> {
            var here = distance.applyAsDouble(ids[i], contents[i]);
            if (here < 0) {
                throw new IllegalArgumentException("distance to " + ids[i] + " is negative: " + here);
            }
            return here;
        }, (a, b) -> ids[a].compareTo(ids[b]));
        return found == null ? null : new AbstractSpatialIndex.NearestEntity<>(ids[found.box()], contents[found.box()],
                                                                               found.distance());
    }
}
