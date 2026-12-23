package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.lucien.entity.EntityData;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.entity.StringEntityID;
import com.hellblazer.luciferase.simulation.ghost.EntityBox;
import com.hellblazer.luciferase.simulation.ghost.GhostChannel;
import com.hellblazer.luciferase.simulation.ghost.GhostStateManager;
import com.hellblazer.luciferase.simulation.ghost.GhostStore;
import com.hellblazer.luciferase.simulation.ghost.InMemoryGhostChannel;
import javax.vecmath.Point3d;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Enhanced Bubble with tetrahedral bounds, spatial index, and VON integration.
 * Acts as orchestrator composing focused components for clean separation of concerns.
 * <p>
 * Enhancements over basic Bubble:
 * - Internal Tetree spatial index for entity storage (BubbleEntityStore)
 * - BubbleBounds for tetrahedral bounding volumes (BubbleBoundsTracker)
 * - VON neighbor tracking for distributed bubble discovery (BubbleVonCoordinator)
 * - Frame time monitoring with split detection (BubbleFrameMonitor)
 * - Ghost entity synchronization (BubbleGhostCoordinator)
 * <p>
 * Component Architecture:
 * - BubbleFrameMonitor: Performance tracking and split detection
 * - BubbleVonCoordinator: VON neighbor discovery
 * - BubbleBoundsTracker: Spatial extent management (implements EntityChangeListener)
 * - BubbleEntityStore: Entity lifecycle and spatial queries (notifies EntityChangeListeners)
 * - BubbleGhostCoordinator: Ghost channel and state management
 * <p>
 * Observer Pattern: BubbleEntityStore notifies BubbleBoundsTracker via EntityChangeListener
 * interface, enabling loose coupling for bounds updates on entity changes.
 * <p>
 * Thread-safe for concurrent entity operations via component delegation.
 * <p>
 * Per-tick driving: this class does NOT have a {@code tick(bucket)} entry point.
 * Per-tick work is wired externally:
 * <ul>
 *   <li>Ghost state updates: {@link BubbleGhostCoordinator} registers a
 *       {@link RealTimeController.TickListener} on construction and calls
 *       {@link #tickGhosts(long)} internally on each tick.</li>
 *   <li>Entity updates: {@link com.hellblazer.luciferase.simulation.tick.SimulationTickOrchestrator}
 *       iterates bubbles and invokes its injected {@code BubbleEntityUpdater} callback.</li>
 * </ul>
 * Note: the old {@code tick(bucket)} stub listed 'interaction handling' as one of its four
 * responsibilities. That bullet was NEVER IMPLEMENTED — the method body was a comment-only
 * placeholder. No interaction-handling logic was dropped when the stub was deleted; it was
 * never live. Per-tick interaction/physics is not currently a responsibility of this class.
 *
 * @author hal.hildebrand
 */
public class EnhancedBubble implements AutoCloseable {

    private final UUID id;
    private final byte spatialLevel;
    private final RealTimeController realTimeController;
    private final BubbleFrameMonitor frameMonitor;
    private final BubbleVonCoordinator vonCoordinator;
    private final BubbleBoundsTracker boundsTracker;
    private final BubbleEntityStore entityStore;
    private final BubbleGhostCoordinator ghostCoordinator;
    /**
     * The ghosts this bubble holds for the tick (RDR-024 step 3b), sent by neighbouring bubbles. Not the
     * {@link #ghostCoordinator}'s state, which the bubble grid demo does not use.
     */
    private final GhostStore ghostStore = new GhostStore();
    /** True only when this bubble created (owns) the RealTimeController. */
    private final boolean ownsController;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /**
     * The grid registration key — the FIXED partition cell this bubble owns (RDR-015). Assigned by
     * {@link TetreeBubbleGrid} when the bubble is registered; {@code null} for a bubble not in a grid.
     * Migration containment must test entities against this cell's bounds (which do not move), not the
     * adaptive entity-derived {@link #bounds()} (which re-wrap the entities every tick and so can never
     * report an escape).
     */
    private volatile TetreeKey<?> spatialKey;

    /**
     * The entity box and R of the last snapshot taken of this bubble ({@link #recordSnapshot}), in one immutable object
     * behind one reference, so a reader off the tick thread sees the box and the R of one snapshot and never a new box with
     * the old R. {@link EntityBox#EMPTY} and 0 until the first snapshot.
     */
    private volatile BoxAndReach boxAndReach = BoxAndReach.NONE;

    /**
     * The entity box and R of one snapshot of a bubble: R is the largest sensing radius of the records the box was built from,
     * 0 for an empty box.
     *
     * @param box   the box; never null
     * @param reach R, zero or greater
     */
    public record BoxAndReach(EntityBox box, float reach) {
        /** What a bubble holds before its first snapshot. */
        public static final BoxAndReach NONE = new BoxAndReach(EntityBox.EMPTY, 0f);

        public BoxAndReach {
            Objects.requireNonNull(box, "box");
        }
    }

    /**
     * Create an enhanced bubble with spatial indexing and monitoring.
     * This constructor creates and owns its own RealTimeController.
     *
     * @param id                   Unique bubble identifier
     * @param spatialLevel         Tetree refinement level for spatial index
     * @param targetFrameMs        Target frame time budget in milliseconds
     */
    public EnhancedBubble(UUID id, byte spatialLevel, long targetFrameMs) {
        this(id, spatialLevel, targetFrameMs,
             new RealTimeController(id, "bubble-" + id.toString().substring(0, 8)),
             new InMemoryGhostChannel<>(),
             true);
    }

    /**
     * Create an enhanced bubble with spatial indexing and monitoring.
     * Uses an externally-managed RealTimeController (not owned by this bubble).
     *
     * @param id                   Unique bubble identifier
     * @param spatialLevel         Tetree refinement level for spatial index
     * @param targetFrameMs        Target frame time budget in milliseconds
     * @param realTimeController   RealTimeController for simulation time management
     */
    public EnhancedBubble(UUID id, byte spatialLevel, long targetFrameMs, RealTimeController realTimeController) {
        this(id, spatialLevel, targetFrameMs, realTimeController, new InMemoryGhostChannel<>(), false);
    }

    /**
     * Create an enhanced bubble with spatial indexing, monitoring, and custom ghost channel.
     * Uses an externally-managed RealTimeController (not owned by this bubble).
     * <p>
     * This constructor allows injection of different GhostChannel implementations:
     * - InMemoryGhostChannel: For testing and single-bubble scenarios (default)
     * - P2PGhostChannel: For production distributed multi-bubble simulation (VON-based P2P)
     * <p>
     * <strong>Distributed Integration:</strong> for distributed operation, prefer
     * {@link com.hellblazer.luciferase.simulation.von.Bubble} (which extends EnhancedBubble)
     * rather than injecting a channel here: P2PGhostChannel is constructed <em>from</em> a von
     * Bubble, not the other way around. See P2PGhostChannelTest and
     * BubbleGhostManagerP2PIntegrationTest for canonical usage.
     *
     * @param id                   Unique bubble identifier
     * @param spatialLevel         Tetree refinement level for spatial index
     * @param targetFrameMs        Target frame time budget in milliseconds
     * @param realTimeController   RealTimeController for simulation time management
     * @param ghostChannel         GhostChannel for cross-bubble ghost transmission
     */
    @SuppressWarnings("rawtypes") // EntityData used as raw type throughout EnhancedBubble
    public EnhancedBubble(UUID id, byte spatialLevel, long targetFrameMs, RealTimeController realTimeController,
                          GhostChannel<StringEntityID, EntityData> ghostChannel) {
        this(id, spatialLevel, targetFrameMs, realTimeController, ghostChannel, false);
    }

    @SuppressWarnings("rawtypes")
    private EnhancedBubble(UUID id, byte spatialLevel, long targetFrameMs, RealTimeController realTimeController,
                           GhostChannel<StringEntityID, EntityData> ghostChannel, boolean ownsController) {
        this.id = id;
        this.spatialLevel = spatialLevel;
        this.realTimeController = realTimeController;
        this.ownsController = ownsController;
        this.frameMonitor = new BubbleFrameMonitor(targetFrameMs);
        this.vonCoordinator = new BubbleVonCoordinator();
        this.boundsTracker = new BubbleBoundsTracker(spatialLevel);
        this.entityStore = new BubbleEntityStore(spatialLevel, realTimeController);

        // Register boundsTracker as listener to entity changes
        this.entityStore.addEntityChangeListener(boundsTracker);

        // Create ghost coordinator with channel, bounds, and real-time controller
        this.ghostCoordinator = new BubbleGhostCoordinator(
            Objects.requireNonNull(ghostChannel, "ghostChannel must not be null"),
            boundsTracker::bounds,
            realTimeController
        );
    }

    /**
     * Release resources held by this bubble.
     * Deregisters the ghost coordinator's tick listener, and stops the RealTimeController
     * only if this bubble created it (3-arg constructor). Idempotent.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        ghostCoordinator.close();
        if (ownsController) {
            realTimeController.stop();
        }
    }

    /**
     * Get the bubble ID.
     *
     * @return Unique bubble identifier
     */
    public UUID id() {
        return id;
    }

    /**
     * Get the number of entities in this bubble.
     *
     * @return Entity count
     */
    public int entityCount() {
        return entityStore.entityCount();
    }

    /**
     * Get the spatial level used for tetree refinement.
     *
     * @return Spatial level (tetree refinement depth)
     */
    public byte getSpatialLevel() {
        return spatialLevel;
    }

    /**
     * Get the target frame time budget in milliseconds.
     *
     * @return Target frame time in milliseconds
     */
    public long getTargetFrameMs() {
        return frameMonitor.getTargetFrameMs();
    }

    /**
     * Get the current bounds of this bubble.
     *
     * @return BubbleBounds or null if no entities
     */
    public BubbleBounds bounds() {
        return boundsTracker.bounds();
    }

    /**
     * The entity box of this bubble: the tight axis-aligned box, in Cartesian coordinates, around the positions of
     * the entities it owned when its last snapshot was taken (RDR-024 step 2; the entity box is a term of the RDR).
     * <p>
     * <b>It is the box taken at this bubble's last snapshot, and nothing newer.</b> It is computed at the snapshot,
     * from the snapshot's positions, and does not follow a move, an add, a take or a split that happens afterwards;
     * it changes only when {@link #recordSnapshot} is called with the next snapshot. The demo records a snapshot of
     * every leaf at the start of each tick, of every leaf at construction (after the spawn), and of every leaf a
     * split or collapse made when the topology phase ends. After the tick's apply phase an older leaf's box therefore
     * lags its positions by one tick.
     * <p>
     * <b>The box can be stale in two ways, and the demo leaves both until the next snapshot.</b>
     * <ul>
     *   <li>Empty at the snapshot, populated since (an entity moved in, or was added): the box is
     *       {@link EntityBox#EMPTY} although the bubble holds entities.</li>
     *   <li>Populated at the snapshot, emptied since (its entities moved out, or were taken): the box is still the
     *       non-empty box of the snapshot although the bubble holds nothing.</li>
     * </ul>
     * The box is also EMPTY when no snapshot of the bubble has been taken. A reader that must know whether the bubble
     * holds entities now compares {@link #entityCount()}; a caller that makes a leaf another way has no snapshot of it
     * until it records one.
     * <p>
     * <b>Not {@link #bounds()}.</b> {@code bounds()} is a box in RDG coordinates, which is skewed in Cartesian
     * space, and is rebuilt from the live positions on read; its values and readers are unchanged by this method.
     * This box is not derived from it.
     *
     * @return the box; never null
     */
    public EntityBox entityBox() {
        return boxAndReach.box();
    }

    /**
     * R of this bubble as of its last snapshot: the largest sensing radius of the records the {@link #entityBox()}
     * was built from, 0 for an empty snapshot and before the first one. It is set by {@link #recordSnapshot} beside the
     * box and is stale in the same ways: an entity that moved in since carries no weight here, and one that moved out
     * still does.
     *
     * @return R, zero or greater
     */
    public float sensingReach() {
        return boxAndReach.reach();
    }

    /**
     * The box and R of this bubble's last snapshot as one value: one read of one reference. A reader that needs both
     * (the entity frame the server sends from a thread other than the tick's) takes them here, since two calls, to
     * {@link #entityBox()} and {@link #sensingReach()}, can straddle a {@link #recordSnapshot}.
     *
     * @return the box and R; never null
     */
    public BoxAndReach boxAndReach() {
        return boxAndReach;
    }

    /**
     * Takes the entity box and R of {@code snapshot} as this bubble's entity box and R until the next call. The snapshot itself
     * is not kept: a caller that needs it later holds it. A snapshot that could not be built (a record with a
     * non-finite position or velocity makes the build throw) never reaches this method, so the previous box stays.
     *
     * @param snapshot a snapshot of this bubble's records, made with {@link BubbleSnapshot#forBubble}
     * @throws IllegalArgumentException if the snapshot was taken from another bubble, or from a bare list of records
     *                                  and so from no bubble; the box is unchanged
     */
    public void recordSnapshot(BubbleSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        if (!id.equals(snapshot.ownerId())) {
            throw new IllegalArgumentException("Bubble " + id + " was given a snapshot taken from "
                                               + (snapshot.ownerId() == null ? "no bubble (a bare list of records)"
                                                                             : "bubble " + snapshot.ownerId()));
        }
        boxAndReach = new BoxAndReach(snapshot.entityBox(), snapshot.sensingReach());
    }

    /**
     * The ghosts this bubble holds for the current tick of the bubble grid demo (RDR-024 step 3b, Luciferase-rfxk9.7):
     * entities its neighbours own that some entity of this bubble can sense. Empty outside a tick that exchanged
     * ghosts. {@link #addEntity} and {@link #putRecord} drop the ghost of the id they take, in the same tick-thread
     * operation, and the demo's receive step leaves out a ghost of an id the bubble owns.
     *
     * @return the store; never null
     */
    public GhostStore ghostStore() {
        return ghostStore;
    }

    /**
     * The grid registration key (FIXED partition cell), or {@code null} if this bubble is not registered
     * in a {@link TetreeBubbleGrid}. Set by the grid at registration time.
     *
     * @return the registration {@link TetreeKey}, or {@code null}
     */
    public TetreeKey<?> spatialKey() {
        return spatialKey;
    }

    /**
     * Record the grid registration key (FIXED partition cell). Called by {@link TetreeBubbleGrid} on
     * registration; not for general use.
     *
     * @param spatialKey the registration key
     */
    void setSpatialKey(TetreeKey<?> spatialKey) {
        this.spatialKey = spatialKey;
    }

    /**
     * Get the ghost channel for cross-bubble communication.
     *
     * @return GhostChannel instance
     */
    @SuppressWarnings("rawtypes") // EntityData used as raw type
    public GhostChannel<StringEntityID, EntityData> getGhostChannel() {
        return ghostCoordinator.getGhostChannel();
    }

    /**
     * Get the ghost state manager (Phase 7B.3).
     * Provides access to ghost tracking and dead reckoning.
     *
     * @return GhostStateManager instance
     */
    public GhostStateManager getGhostStateManager() {
        return ghostCoordinator.getGhostStateManager();
    }

    /**
     * Get the real-time controller used by this bubble.
     * Needed by LifecycleCoordinator for proper shutdown ordering.
     *
     * @return RealTimeController instance
     */
    public RealTimeController getRealTimeController() {
        return realTimeController;
    }

    /**
     * Expose the entity store's mutation lock for cross-bubble atomic sequences.
     * Callers (e.g. TetrahedralMigration) must acquire multiple bubble locks in a
     * consistent total order (by bubble UUID) to avoid deadlock.
     *
     * @return the ReentrantLock that serializes add/remove/update on this bubble's entity store
     */
    public ReentrantLock getMutationLock() {
        return entityStore.getMutationLock();
    }

    /**
     * Tick ghost state on simulation step (Phase 7B.3).
     * Updates ghost positions via dead reckoning and culls stale ghosts.
     * Should be called once per simulation tick.
     *
     * @param currentTime Current simulation time (milliseconds)
     */
    public void tickGhosts(long currentTime) {
        ghostCoordinator.tickGhosts(currentTime);
    }

    /**
     * Get the set of VON neighbors.
     *
     * @return Set of neighbor bubble UUIDs
     */
    public Set<UUID> getVonNeighbors() {
        return vonCoordinator.getVonNeighbors();
    }

    /**
     * Whether this bubble holds {@code entityId} as an owned entity, without the copy {@link #getEntities()} makes.
     *
     * @param entityId the entity id
     * @return true when the bubble holds the id
     */
    public boolean hasEntity(String entityId) {
        return entityStore.hasEntity(entityId);
    }

    /**
     * Get all entity IDs in this bubble.
     *
     * @return Set of entity IDs
     */
    public Set<String> getEntities() {
        return entityStore.getEntities();
    }

    /**
     * Get all entities with their data (position, content, bucket).
     * This avoids coordinate issues with large radius queries.
     *
     * @return List of all entity records
     */
    public List<EntityRecord> getAllEntityRecords() {
        var bubbleRecords = entityStore.getAllEntityRecords();
        var results = new ArrayList<EntityRecord>();
        for (var record : bubbleRecords) {
            results.add(toEntityRecord(record));
        }
        return results;
    }

    /**
     * Add an entity to this bubble.
     * Inserts into spatial index and updates bounds.
     * Uses RealTimeController's simulation time for entity timestamp.
     * <p>
     * The record this makes has zero velocity, a type taken from the content when it is an {@link EntityType}
     * (otherwise none), and a sensing radius of zero. An entity that already has a record, because it comes from
     * another bubble, is put with {@link #putRecord} instead, so that nothing is reset.
     *
     * @param entityId Entity identifier
     * @param position Entity position
     * @param content  Entity content
     */
    public void addEntity(String entityId, Point3f position, Object content) {
        entityStore.addEntity(entityId, position, content);
        ghostStore.purge(entityId);
    }

    /**
     * Put an entity's whole record into this bubble: position, content, time stamp, velocity, type and sensing
     * radius, all as given. This is the arrival half of an owner change; {@link #takeRecord} is the other half.
     * Inserts into the spatial index and updates bounds, as {@link #addEntity} does.
     *
     * @param record the record to store; its position and velocity are copied
     * @throws IllegalStateException if this bubble already holds an entity with the record's id (see
     *                               {@link BubbleEntityStore#putRecord})
     */
    public void putRecord(EntityRecord record) {
        entityStore.putRecord(new BubbleEntityStore.BubbleEntityRecord(record.id(), record.position(), record.content(),
                                                                       record.addedBucket(), record.velocity(),
                                                                       record.type(), record.sensingRadius(),
                                                                       record.memory()));
        // Taking ownership and dropping the ghost of the same id are one operation on the tick thread (RDR-024 step 3b).
        // A ghost of an id this bubble already owns is refused when the batch arrives, not here.
        ghostStore.purge(record.id());
    }

    /**
     * Remove an entity from this bubble and return its whole record: the departure half of an owner change.
     * Removes from the spatial index; the bounds are rebuilt from the remaining entities the next time they are
     * read.
     *
     * @param entityId Entity to take
     * @return the record as it was stored, or {@code null} if this bubble does not hold the entity
     */
    public EntityRecord takeRecord(String entityId) {
        var record = entityStore.takeRecord(entityId);
        return record == null ? null : toEntityRecord(record);
    }

    /**
     * Remove an entity from this bubble.
     * Removes from spatial index; the bounds are rebuilt from the remaining entities the next time they are read.
     *
     * @param entityId Entity to remove
     */
    public void removeEntity(String entityId) {
        entityStore.removeEntity(entityId);
    }

    /**
     * Update an entity's position.
     * Updates spatial index; the bounds are rebuilt from the entity positions the next time they are read.
     *
     * @param entityId    Entity to update
     * @param newPosition New position
     */
    public void updateEntityPosition(String entityId, Point3f newPosition) {
        entityStore.updateEntityPosition(entityId, newPosition);
    }

    /**
     * Update an entity's position and velocity; its type and sensing radius stay. The index work is the same as
     * for the position alone.
     *
     * @param entityId    Entity to update
     * @param newPosition New position
     * @param newVelocity New velocity (copied)
     */
    public void updateEntityPosition(String entityId, Point3f newPosition, Vector3f newVelocity) {
        entityStore.updateEntityPosition(entityId, newPosition, newVelocity);
    }

    /**
     * As {@link #updateEntityPosition(String, Point3f, Vector3f)}, replacing what the entity remembers in the same
     * write.
     *
     * @param newMemory what the entity remembers from now, or {@code null} to keep what it has
     */
    public void updateEntityPosition(String entityId, Point3f newPosition, Vector3f newVelocity,
                                     BehaviourMemory newMemory) {
        entityStore.updateEntityPosition(entityId, newPosition, newVelocity, newMemory);
    }

    /**
     * What {@code entityId} remembers from its last decision, or {@code null} when this bubble does not hold it.
     */
    public BehaviourMemory behaviourMemory(String entityId) {
        return entityStore.memoryOf(entityId);
    }

    /** Replaces what {@code entityId} remembers, leaving it where it is; nothing when this bubble does not hold it. */
    public void rememberBehaviour(String entityId, BehaviourMemory memory) {
        entityStore.remember(entityId, memory);
    }

    /**
     * Query entities within a radius of a center point.
     *
     * @param center Center point
     * @param radius Search radius
     * @return List of entities within radius
     */
    public List<EntityRecord> queryRange(Point3f center, float radius) {
        var bubbleRecords = entityStore.queryRange(center, radius);
        var results = new ArrayList<EntityRecord>();
        for (var record : bubbleRecords) {
            results.add(toEntityRecord(record));
        }
        return results;
    }

    /**
     * Find k nearest neighbors to a query point.
     *
     * @param query Query point
     * @param k     Number of neighbors
     * @return List of k nearest entities
     */
    public List<EntityRecord> kNearestNeighbors(Point3f query, int k) {
        var bubbleRecords = entityStore.kNearestNeighbors(query, k);
        var results = new ArrayList<EntityRecord>();
        for (var record : bubbleRecords) {
            results.add(toEntityRecord(record));
        }
        return results;
    }

    /**
     * Recalculate bounds from current entity positions.
     */
    public void recalculateBounds() {
        boundsTracker.recalculateBounds();
    }

    /**
     * Get the centroid of this bubble based on entity positions.
     * Returns the average position of all entities, or {@code null} when the bubble holds none (it then has no bounds
     * either; Luciferase-59ui2). {@code von.Bubble.position()} places an empty bubble at the origin.
     *
     * @return Centroid point or null if the bubble holds no entity
     */
    public Point3d centroid() {
        return boundsTracker.centroid();
    }

    /**
     * Add a VON neighbor.
     *
     * @param neighborId Neighbor bubble UUID
     */
    public void addVonNeighbor(UUID neighborId) {
        vonCoordinator.addVonNeighbor(neighborId);
    }

    /**
     * Remove a VON neighbor.
     *
     * @param neighborId Neighbor bubble UUID to remove
     */
    public void removeVonNeighbor(UUID neighborId) {
        vonCoordinator.removeVonNeighbor(neighborId);
    }

    /**
     * Record the time taken for a simulation frame.
     *
     * @param frameTimeNs Frame time in nanoseconds
     */
    public void recordFrameTime(long frameTimeNs) {
        frameMonitor.recordFrameTime(frameTimeNs);
    }

    /**
     * Get the current frame utilization as a fraction of the target budget.
     *
     * @return Utilization (0.0 to 1.0+, >1.0 means over budget)
     */
    public float frameUtilization() {
        return frameMonitor.frameUtilization();
    }

    /**
     * Check if this bubble needs to split due to frame time overrun.
     * Split threshold: 120% of target frame time (1.2x budget).
     *
     * @return true if bubble should split
     */
    public boolean needsSplit() {
        return frameMonitor.needsSplit();
    }

    private static EntityRecord toEntityRecord(BubbleEntityStore.BubbleEntityRecord record) {
        return new EntityRecord(record.id(), record.position(), record.content(), record.addedBucket(),
                                record.velocity(), record.type(), record.sensingRadius(), record.memory());
    }

    /**
     * An entity's record: what a bubble holds for it, what its queries return, and what moves whole when the
     * entity's owner changes ({@link #takeRecord}, {@link #putRecord}).
     * <p>
     * Like the position, the velocity is not copied by the record itself; the bubble copies both when it stores a
     * record and when it returns one.
     *
     * @param id            entity id
     * @param position      position
     * @param content       content (the demo stores the entity's {@link EntityType})
     * @param addedBucket   simulation time the entity was first added; it is kept when the entity moves
     * @param velocity      velocity; zero for an entity added without one
     * @param type          entity type, or {@code null} when none is known
     * @param sensingRadius the largest distance at which another entity can change this entity's next move; zero
     *                      for an entity that senses its own bubble only; negative or NaN is refused
     * @param memory        what the entity's behaviour carries between ticks; it moves with the record.
     *                      {@code null} is {@link BehaviourMemory#NONE}
     */
    public record EntityRecord(String id, Point3f position, Object content, long addedBucket, Vector3f velocity,
                               EntityType type, float sensingRadius, BehaviourMemory memory) {

        public EntityRecord {
            if (!(sensingRadius >= 0f)) {
                throw new IllegalArgumentException("sensingRadius must be zero or positive, got " + sensingRadius);
            }
            memory = memory == null ? BehaviourMemory.NONE : memory;
        }

        /** A record that remembers nothing. */
        public EntityRecord(String id, Point3f position, Object content, long addedBucket, Vector3f velocity,
                            EntityType type, float sensingRadius) {
            this(id, position, content, addedBucket, velocity, type, sensingRadius, BehaviourMemory.NONE);
        }

        /** A record with zero velocity, a type taken from the content when it is an {@link EntityType}, and radius zero. */
        public EntityRecord(String id, Point3f position, Object content, long addedBucket) {
            this(id, position, content, addedBucket, new Vector3f(), content instanceof EntityType t ? t : null, 0f);
        }

        /** The same record with a new position and velocity. */
        public EntityRecord withMotion(Point3f newPosition, Vector3f newVelocity) {
            return new EntityRecord(id, newPosition, content, addedBucket, newVelocity, type, sensingRadius, memory);
        }
    }
}
