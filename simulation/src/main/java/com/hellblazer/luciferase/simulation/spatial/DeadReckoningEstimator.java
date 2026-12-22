package com.hellblazer.luciferase.simulation.spatial;

import com.hellblazer.luciferase.simulation.ghost.*;

import com.hellblazer.luciferase.lucien.entity.EntityID;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Dead reckoning estimator for smooth ghost entity position prediction.
 * <p>
 * Two positions exist for a ghost:
 * <ul>
 *   <li>the <b>estimate</b>, {@code lastKnownPosition + velocity × (time - lastUpdateTime)}, from the newest
 *       authoritative state alone ({@link #estimate}); and</li>
 *   <li>the <b>drawn position</b>, the estimate less the correction still pending ({@link #predict}).</li>
 * </ul>
 * An authoritative update moves the estimate at once. The drawn position does not move with it: the difference
 * becomes pending correction, which frames ({@link #advanceFrame}) consume.
 * <pre>
 * // on an authoritative update
 * pending = pending + (authoritativePosition - previousEstimate(updateTime))
 *
 * // on each frame
 * step = pending / max(1, framesRemaining)          // framesRemaining starts at CORRECTION_FRAMES
 * if (velocity is not zero and step.length() &gt; velocity.length() × MAX_CORRECTION_PER_FRAME)
 *     step = clamp(step, velocity.length() × MAX_CORRECTION_PER_FRAME)
 * pending = pending - step                          // carried until it is zero
 *
 * // on each read
 * drawn = estimate(time) - pending
 * </pre>
 * A small error is gone after {@link #CORRECTION_FRAMES} frames. A larger one takes
 * {@code error / (velocity.length() × MAX_CORRECTION_PER_FRAME)} frames, rounded up, and there is no distance at
 * which the ghost jumps. A ghost that is not moving has no velocity to scale the clamp by, so its error is spread
 * over {@link #CORRECTION_FRAMES} frames whatever its size.
 * <p>
 * The drawn position is continuous across an update read at the update's own time, and across any later time when
 * the velocity did not change. When it did, a read after the update time also moves by the velocity change times
 * the elapsed time.
 * <p>
 * Reads have no effect: two reads between two frames return the same position.
 * <p>
 * Performance targets:
 * - Prediction error < 10% of actual movement
 * - Position delta per frame < 5% of velocity
 * - Works with up to 200ms latency
 * - No visible jitter during normal operation
 * <p>
 * Thread-safe: each ghost's state is one immutable value, replaced atomically.
 *
 * @author hal.hildebrand
 */
public class DeadReckoningEstimator {

    /**
     * Number of frames to spread error correction over.
     * <p>
     * Smaller = faster convergence, higher jitter
     * Larger = slower convergence, smoother animation
     */
    public static final int CORRECTION_FRAMES = 3;

    /**
     * Maximum correction per frame as percentage of velocity.
     * <p>
     * Prevents jarring snaps when large prediction errors occur.
     */
    public static final float MAX_CORRECTION_PER_FRAME = 0.05f;  // 5%

    /**
     * Prediction state for an entity.
     * <p>
     * Tracks last known authoritative state for linear extrapolation.
     *
     * @param position Last known authoritative position
     * @param velocity Last known velocity (units per second)
     * @param timestamp When this state was observed (milliseconds)
     */
    public record PredictionState(
        Point3f position,
        Vector3f velocity,
        long timestamp
    ) {
    }

    /**
     * Correction state for an entity.
     * <p>
     * Tracks ongoing error correction to smooth out prediction mismatches.
     *
     * @param totalError      Remaining error to correct
     * @param framesRemaining Number of frames to spread correction over; stays at 1 while the clamp holds the
     *                        remainder back
     */
    public record CorrectionState(
        Vector3f totalError,
        int framesRemaining
    ) {
    }

    /** The newest authoritative state of a ghost and the correction still pending, or {@code null} when none is. */
    private record Track(PredictionState prediction, CorrectionState correction) {
    }

    /** Errors below this are not smoothed: 1mm. */
    private static final float NEGLIGIBLE_ERROR = 0.001f;

    private final Map<EntityID, Track> tracks = new ConcurrentHashMap<>();

    /**
     * The position to draw at the given time: the estimate less the correction still pending. Reading changes
     * nothing; {@link #advanceFrame} moves the correction on.
     *
     * @param ghost         Ghost entity to predict
     * @param currentTimeMs Current time in milliseconds
     * @return the drawn position, or the ghost's own position when nothing has been heard about it
     */
    public Point3f predict(GhostEntity ghost, long currentTimeMs) {
        var track = tracks.get(ghost.id());
        if (track == null) {
            return new Point3f(ghost.position());
        }
        var drawn = extrapolate(track.prediction(), currentTimeMs);
        if (track.correction() != null) {
            drawn.sub(track.correction().totalError());
        }
        return drawn;
    }

    /**
     * The dead-reckoned position at the given time from the newest authoritative state alone, without the smoothing
     * of {@link #predict}. This is the value to compare with the truth.
     *
     * @param ghost         Ghost entity to estimate
     * @param currentTimeMs Current time in milliseconds
     * @return the estimate, or the ghost's own position when nothing has been heard about it
     */
    public Point3f estimate(GhostEntity ghost, long currentTimeMs) {
        var track = tracks.get(ghost.id());
        return track == null ? new Point3f(ghost.position()) : extrapolate(track.prediction(), currentTimeMs);
    }

    /**
     * Advance every pending correction by one frame. Call once per simulation tick.
     */
    public void advanceFrame() {
        for (var id : tracks.keySet()) {
            tracks.computeIfPresent(id, (key, track) -> advance(track));
        }
    }

    /**
     * Handle authoritative position update.
     * <p>
     * Moves the estimate to the new state and adds the difference to the pending correction, so the drawn position
     * carries on from where it was.
     *
     * @param ghost         Ghost entity that received update
     * @param authoritative Authoritative position from server
     */
    public void onAuthoritativeUpdate(GhostEntity ghost, Point3f authoritative) {
        var next = new PredictionState(new Point3f(authoritative), new Vector3f(ghost.velocity()), ghost.timestamp());
        tracks.compute(ghost.id(), (id, track) -> {
            // First update - nothing drawn yet, nothing to correct
            if (track == null) {
                return new Track(next, null);
            }
            var pending = new Vector3f();
            pending.sub(authoritative, extrapolate(track.prediction(), next.timestamp()));
            if (track.correction() != null) {
                pending.add(track.correction().totalError());
            }
            var correction = pending.length() > NEGLIGIBLE_ERROR ? new CorrectionState(pending, CORRECTION_FRAMES)
                                                                 : null;
            return new Track(next, correction);
        });
    }

    private static Point3f extrapolate(PredictionState state, long timeMs) {
        float deltaSec = (timeMs - state.timestamp()) / 1000f;
        var position = new Point3f(state.position());
        position.scaleAdd(deltaSec, state.velocity(), position);
        return position;
    }

    private static Track advance(Track track) {
        var correction = track.correction();
        if (correction == null) {
            return track;
        }
        var step = new Vector3f(correction.totalError());
        step.scale(1f / correction.framesRemaining());

        float speed = track.prediction().velocity().length();
        if (speed > NEGLIGIBLE_ERROR) {
            float maxStep = speed * MAX_CORRECTION_PER_FRAME;
            if (step.length() > maxStep) {
                step.normalize();
                step.scale(maxStep);
            }
        }

        var remaining = new Vector3f(correction.totalError());
        remaining.sub(step);
        var next = remaining.length() > NEGLIGIBLE_ERROR
                   ? new CorrectionState(remaining, Math.max(1, correction.framesRemaining() - 1))
                   : null;
        return new Track(track.prediction(), next);
    }

    /**
     * Clear prediction state for an entity.
     * <p>
     * Use when entity is removed or no longer tracked.
     *
     * @param entityId Entity to clear
     */
    public void clearEntity(EntityID entityId) {
        tracks.remove(entityId);
    }

    /**
     * Clear all prediction and correction state.
     */
    public void clear() {
        tracks.clear();
    }

    /**
     * Get number of entities being tracked.
     *
     * @return Entity count
     */
    public int getTrackedEntityCount() {
        return tracks.size();
    }

    /**
     * Check if entity has active correction in progress.
     *
     * @param entityId Entity to check
     * @return true if correction active
     */
    public boolean hasActiveCorrection(EntityID entityId) {
        var track = tracks.get(entityId);
        return track != null && track.correction() != null;
    }

    @Override
    public String toString() {
        var correcting = tracks.values().stream().filter(t -> t.correction() != null).count();
        return String.format("DeadReckoningEstimator{tracked=%d, correcting=%d}", tracks.size(), correcting);
    }
}
