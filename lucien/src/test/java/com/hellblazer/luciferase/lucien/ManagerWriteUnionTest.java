// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.collision.BoxShape;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityData;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A node keeps the union of its entities' boxes, and the cull, ray and plane queries go by it. A write straight to the
 * {@code EntityManager} that takes an entity's locations away leaves the node listing it with nothing to say which node
 * that is, so the node must not keep a union that a later write of the box would leave stale.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class ManagerWriteUnionTest {

    private static final Point3f      AT    = new Point3f(1000, 1000, 1000);
    private static final EntityBounds SMALL = new EntityBounds(AT, 5);
    /** Reaches far from the cell that holds the entity, to where the queries look. */
    private static final EntityBounds BIG   = new EntityBounds(new Point3f(900, 900, 900),
                                                               new Point3f(40_000, 1100, 1100));

    enum Index {
        OCTREE(10), TETREE(10), SFC_ARRAY(10), PYRAMID(10), PRISM(5);

        /** The level of cells 2048 wide. */
        private final byte level;

        Index(int level) {
            this.level = (byte) level;
        }

        AbstractSpatialIndex<?, LongEntityID, String> create() {
            var ids = new SequentialLongIDGenerator();
            var none = new EntitySpanningPolicy();
            return switch (this) {
                case OCTREE -> new Octree<>(ids, 100, (byte) 21, none);
                case TETREE -> new Tetree<>(ids, 100, (byte) 21, none);
                case SFC_ARRAY -> new SFCArrayIndex<>(ids, 100, (byte) 21, none);
                case PYRAMID -> new PyramidIndex<>(ids, 100, (byte) 21, none);
                case PRISM -> new Prism<>(ids, 65_536, 21);
            };
        }
    }

    private final LongEntityID id = new LongEntityID(1);

    /** What each query that goes by the unions finds far from the entity's cell. */
    private record Found(List<LongEntityID> culled, List<LongEntityID> hit, List<LongEntityID> cut) {
        private static Found in(AbstractSpatialIndex<?, LongEntityID, String> index) {
            var eye = new Point3f(30_000, 1000, -5000);
            var frustum = Frustum3D.createPerspective(eye, new Point3f(30_000, 1000, 1000), new Vector3f(0, 1, 0), 0.2f,
                                                      1f, 1f, 20_000f);
            var ray = new Ray3D(new Point3f(30_000, 1000, 0), new Vector3f(0, 0, 1));
            var plane = Plane3D.parallelToYZ(30_000);
            return new Found(index.frustumCullVisible(frustum, eye).stream().map(r -> r.entityId()).toList(),
                             index.rayIntersectAll(ray).stream().map(r -> r.entityId()).toList(),
                             index.planeIntersectAll(plane, 0).stream().map(r -> r.entityId()).toList());
        }
    }

    private void assertFoundEverywhere(AbstractSpatialIndex<?, LongEntityID, String> index) {
        var found = Found.in(index);
        assertAll(() -> assertEquals(List.of(id), found.culled(), "frustum cull"),
                  () -> assertEquals(List.of(id), found.hit(), "ray"),
                  () -> assertEquals(List.of(id), found.cut(), "plane"));
    }

    private static <K extends SpatialKey<K>> void forgetLocations(AbstractSpatialIndex<K, LongEntityID, String> index,
                                                                  LongEntityID id) {
        var manager = index.getEntityManager();
        for (var key : manager.getEntityLocations(id)) {
            manager.removeEntityLocation(id, key);
        }
    }

    private static <K extends SpatialKey<K>> void removeFromRecord(
    AbstractSpatialIndex<K, LongEntityID, String> index, LongEntityID id) {
        var record = index.getEntityManager().getEntity(id);
        for (var key : index.getEntityManager().getEntityLocations(id)) {
            record.removeLocation(key);
        }
    }

    private AbstractSpatialIndex<?, LongEntityID, String> holding(Index kind) {
        var index = kind.create();
        index.insert(id, AT, kind.level, "a", SMALL);
        assertEquals(new Found(List.of(), List.of(), List.of()), Found.in(index), "the small box reaches none of them");
        return index;
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void aBoxSetAfterTheLocationsAreRemovedIsSeen(Index kind) {
        var index = holding(kind);

        forgetLocations(index, id);
        index.getEntityManager().setEntityBounds(id, BIG);

        assertFoundEverywhere(index);
    }

    /** The record {@code getEntity} hands out tells of the locations removed through it, as the manager does. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aBoxSetAfterTheRecordsLocationsAreClearedIsSeen(Index kind) {
        var index = holding(kind);

        index.getEntityManager().getEntity(id).clearLocations();
        index.getEntityManager().setEntityBounds(id, BIG);

        assertFoundEverywhere(index);
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void aBoxSetAfterTheRecordsLocationsAreRemovedOneByOneIsSeen(Index kind) {
        var index = holding(kind);

        removeFromRecord(index, id);
        index.getEntityManager().setEntityBounds(id, BIG);

        assertFoundEverywhere(index);
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void theRecordsLocationSetCannotBeWritten(Index kind) {
        var index = holding(kind);
        var locations = index.getEntityManager().getEntity(id).getLocations();

        assertThrows(UnsupportedOperationException.class, locations::clear);
        assertFalse(locations.isEmpty());
    }

    /** A node whose location is forgotten and recorded again keeps its union again, and reads no bounds twice. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aNodeKeepsItsUnionAgainOnceItIsRecordedAgain(Index kind) {
        var index = holding(kind);

        assertUnionsKeptOnceRecordedAgain(index);
        index.getEntityManager().setEntityBounds(id, BIG);

        assertFoundEverywhere(index);
    }

    private <K extends SpatialKey<K>> void assertUnionsKeptOnceRecordedAgain(AbstractSpatialIndex<K, LongEntityID, String> index) {
        var manager = index.getEntityManager();
        var keys = manager.getEntityLocations(id);
        var reads = new AtomicInteger();
        Function<LongEntityID, EntityBounds> boundsOf = entity -> {
            reads.incrementAndGet();
            return manager.getEntityBounds(entity);
        };
        for (var key : keys) {
            manager.removeEntityLocation(id, key);
        }
        for (var key : keys) {
            manager.addEntityLocation(id, key);
        }
        for (var key : keys) {
            var node = index.spatialIndex.get(key);
            node.boundsUnion(boundsOf);
            reads.set(0);
            node.boundsUnion(boundsOf);
            assertEquals(0, reads.get(), "bounds read by the second union of " + key);
        }
    }

    /** A union read while a location was missing was made with the box of then: recording it again drops that union. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aBoxChangedWhileALocationWasMissingIsSeenOnceItIsRecordedAgain(Index kind) {
        removedQueriedChangedAndRecorded(holding(kind));
    }

    private <K extends SpatialKey<K>> void removedQueriedChangedAndRecorded(
    AbstractSpatialIndex<K, LongEntityID, String> index) {
        var manager = index.getEntityManager();
        var keys = List.copyOf(manager.getEntityLocations(id));
        keys.forEach(key -> manager.removeEntityLocation(id, key));
        Found.in(index);
        manager.setEntityBounds(id, BIG);

        keys.forEach(key -> manager.addEntityLocation(id, key));

        assertFoundEverywhere(index);
    }

    /** A record the manager has dropped tells nothing: its id is another entity's by now. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aWriteThroughADroppedRecordDoesNotSpeakForTheEntityMadeAgain(Index kind) {
        writtenThroughADroppedRecord(holding(kind));
    }

    private <K extends SpatialKey<K>> void writtenThroughADroppedRecord(
    AbstractSpatialIndex<K, LongEntityID, String> index) {
        var manager = index.getEntityManager();
        var dropped = manager.getEntity(id);
        var keys = List.copyOf(manager.getEntityLocations(id));
        manager.removeEntity(id);
        manager.createOrUpdateEntity(id, "a", AT, SMALL);
        Found.in(index);

        keys.forEach(dropped::removeLocation);
        keys.forEach(dropped::addLocation);
        Found.in(index);
        manager.setEntityBounds(id, BIG);

        assertFoundEverywhere(index);
    }

    /**
     * Every insert records a location, so the index hears of records only once a location has been removed with its node
     * still listing the entity: not from its own moves and removals, nor from a write it takes back.
     */
    @ParameterizedTest
    @EnumSource(Index.class)
    void theIndexHearsOfRecordsOnlyAfterALocationIsRemovedFromUnderItsNode(Index kind) throws Exception {
        var index = holding(kind);
        var manager = index.getEntityManager();
        var listeners = manager.getClass().getDeclaredField("recordedLocationListeners");
        listeners.setAccessible(true);
        var other = new LongEntityID(2);
        index.insert(other, AT, kind.level, "b", SMALL);
        index.updateEntity(id, new Point3f(3000, 3000, 3000), kind.level);
        index.setCollisionShape(id, new BoxShape(new Point3f(3000, 3000, 3000), 10, 10, 10));
        index.removeEntity(other);
        // a write taken back, which had moved an entity the index held
        var held = index.getEntityLocations(id);
        assertThrows(RuntimeException.class,
                     () -> movedThenRefused(index, new Point3f(7000, 7000, 7000), kind.level));
        assertEquals(held, index.getEntityLocations(id), "put back where it was");
        assertEquals(List.of(), listeners.get(manager), "no location has been removed from under a node");

        removeFromRecord(index, id);
        assertEquals(1, ((List<?>) listeners.get(manager)).size(), "heard of from the first such removal");
        removeFromRecord(index, id);
        assertEquals(1, ((List<?>) listeners.get(manager)).size(), "once");
    }

    private <K extends SpatialKey<K>> void movedThenRefused(AbstractSpatialIndex<K, LongEntityID, String> index,
                                                            Point3f to, byte level) {
        index.insertAllOrNothing(List.of(new EntityData<>(id, to, level, "a", null),
                                         new EntityData<>(new LongEntityID(9), null, level, "c", null)));
    }

    /** And when a query came between the two writes, and read the unions again. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aBoxSetAfterAQueryOfTheOrphanedNodeIsSeen(Index kind) {
        var index = holding(kind);

        forgetLocations(index, id);
        Found.in(index);
        index.getEntityManager().setEntityBounds(id, BIG);

        assertFoundEverywhere(index);
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void anEntityRemovedFromTheManagerAndMadeAgainIsSeen(Index kind) {
        var index = holding(kind);

        index.getEntityManager().removeEntity(id);
        index.getEntityManager().createOrUpdateEntity(id, "a", AT, BIG);

        assertFoundEverywhere(index);
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void anEntityMadeAgainAfterTheManagerIsClearedIsSeen(Index kind) {
        var index = holding(kind);

        index.getEntityManager().clear();
        index.getEntityManager().createOrUpdateEntity(id, "a", AT, SMALL);
        Found.in(index);
        index.getEntityManager().setEntityBounds(id, BIG);

        assertFoundEverywhere(index);
    }
}
