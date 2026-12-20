package com.hellblazer.luciferase.simulation.bubble;

import javax.vecmath.Point3d;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks and updates bubble spatial bounds based on entity positions.
 * Implements EntityChangeListener to react to entity changes.
 * <p>
 * <b>Rebuild on read (RDR-024 step 1a, Luciferase-1510l).</b> A move or remove records the new position
 * and marks the box stale; the box is rebuilt from every position the next time something needs it
 * ({@link #bounds()}, an add, or {@link #recalculateBounds()}). Before this, every move rebuilt the box
 * from all positions, so moving n entities cost n times n. The values {@link #bounds()} returns are
 * unchanged: an add expands the current box and keeps its root key, so an add that follows a move or
 * remove first rebuilds the stale box, as the eager rebuild would already have done.
 * <p>
 * <b>Threading.</b> Writers arrive from {@link BubbleEntityStore}, which calls the listener methods
 * while holding its mutation lock, so they are serialized. All state changes happen under {@code monitor}.
 * {@link #bounds()} is called from other threads (ghost coordinator, VON, topology, visualization) and
 * takes {@code monitor} only when the box is stale; an up-to-date box is returned from the volatile
 * field. A reader holds {@code monitor} and nothing else, so it cannot deadlock against a writer that
 * holds the store lock and then {@code monitor}.
 *
 * @author hal.hildebrand
 */
public class BubbleBoundsTracker implements EntityChangeListener {

    private final byte spatialLevel;
    private final Map<String, Point3f> entityPositions;  // For recalculation and centroid
    private final Object monitor = new Object();
    private volatile BubbleBounds bounds;
    // True when a move or remove has changed positions since bounds was last built from them.
    // Written under monitor; volatile so that bounds() can skip the lock when it is false. A rebuild
    // writes bounds before it clears stale, so a reader that sees false also sees the rebuilt box.
    private volatile boolean stale;
    private long rebuildCount;  // guarded by monitor; counts rebuilds from all entity positions

    /**
     * Create a bounds tracker at the specified spatial level. A new tracker holds no entity and so has no bounds:
     * {@link #bounds()} is {@code null} until the first entity is added, and then is the box of that entity
     * (Luciferase-59ui2). It used to start at the level root tetrahedron at the origin, which every later bounds
     * only grew, so the bounds of any two bubbles overlapped.
     *
     * @param spatialLevel Tetree refinement level
     */
    public BubbleBoundsTracker(byte spatialLevel) {
        this.spatialLevel = spatialLevel;
        this.entityPositions = new ConcurrentHashMap<>();
        this.bounds = null;
    }

    /**
     * Get the current bounds of this bubble, rebuilding them first if a move or remove has made them stale.
     *
     * A position that makes the rebuild throw (the rebuild is where positions are converted to bounds) now throws
     * from the next read or add, not from the move or remove that recorded it, and keeps throwing until that
     * entity is moved or removed.
     *
     * @return BubbleBounds or null if no entities
     */
    public BubbleBounds bounds() {
        if (!stale) {
            return bounds;
        }
        synchronized (monitor) {
            rebuildIfStale();
            return bounds;
        }
    }

    /**
     * Get the centroid of this bubble based on entity positions.
     * Returns the average position of all entities, or tetrahedral centroid if no entities.
     *
     * @return Centroid point or null if no bounds
     */
    public Point3d centroid() {
        synchronized (monitor) {
            // A stale box is null exactly when no entity remains, so null-ness needs no rebuild.
            if (stale ? entityPositions.isEmpty() : bounds == null) {
                return null;
            }

            // If there are entities, compute centroid from their positions
            if (!entityPositions.isEmpty()) {
                double sumX = 0, sumY = 0, sumZ = 0;
                int count = 0;

                for (var position : entityPositions.values()) {
                    sumX += position.x;
                    sumY += position.y;
                    sumZ += position.z;
                    count++;
                }

                if (count > 0) {
                    return new Point3d(sumX / count, sumY / count, sumZ / count);
                }
            }

            // Fall back to tetrahedral centroid if no entities
            return bounds.centroid();
        }
    }

    /**
     * Recalculate bounds from current entity positions now.
     */
    public void recalculateBounds() {
        synchronized (monitor) {
            rebuild();
        }
    }

    /**
     * Number of times the bounds were rebuilt from all entity positions. A probe for tests.
     */
    long rebuildCount() {
        synchronized (monitor) {
            return rebuildCount;
        }
    }

    @Override
    public void onEntityAdded(String entityId, Point3f position) {
        synchronized (monitor) {
            // An add expands the box and keeps its root key, so the box it expands must be the one a
            // rebuild after the last move or remove would have produced.
            rebuildIfStale();
            entityPositions.put(entityId, position);

            // Update bounds atomically with the position write. The first entity of an empty tracker (new, or emptied
            // by removes) starts the box; later ones expand it.
            if (bounds == null) {
                bounds = BubbleBounds.fromEntityPositions(List.of(position), spatialLevel);
            } else {
                bounds = bounds.expand(position);
            }
        }
    }

    @Override
    public void onEntityRemoved(String entityId) {
        synchronized (monitor) {
            entityPositions.remove(entityId);

            // Rebuilt on the next read; null then if no entity remains.
            stale = true;
        }
    }

    @Override
    public void onEntityMoved(String entityId, Point3f oldPosition, Point3f newPosition) {
        synchronized (monitor) {
            entityPositions.put(entityId, newPosition);

            // Rebuilt from scratch on the next read, so bounds can shrink as entities migrate inward
            // (expand-only would permanently overestimate spatial extent).
            stale = true;
        }
    }

    // Caller holds monitor.
    private void rebuildIfStale() {
        if (stale) {
            rebuild();
        }
    }

    // Caller holds monitor.
    private void rebuild() {
        if (entityPositions.isEmpty()) {
            bounds = null;
        } else {
            bounds = BubbleBounds.fromEntityPositions(new ArrayList<>(entityPositions.values()), spatialLevel);
            rebuildCount++;
        }
        stale = false;
    }
}
