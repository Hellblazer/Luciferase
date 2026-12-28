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
 * before = pending
 * pending = pending + (authoritativePosition - previousEstimate(updateTime))
 * if (nothing was pending)
 *     framesLeft = MAX_CORRECTION_FRAMES, minStep = 0
 * else if (|pending| &gt; |before| + 1 mm)                           // a larger error restarts the count,
 *     framesLeft = MAX_CORRECTION_FRAMES, minStep = the next step // and does not slow the correction
 *
 * // on each frame, until pending is zero
 * floor = velocity.length() × MAX_CORRECTION_PER_FRAME            // the 5% step
 * share = |pending| / framesLeft
 * step = min(|pending|, max(floor, share, minStep))               // toward the estimate
 * pending = pending - step
 * framesLeft = framesLeft - 1
 *
 * // on each read
 * drawn = estimate(time) - pending
 * </pre>
 * <b>Every correction is finished within {@link #MAX_CORRECTION_FRAMES} (30) frames of the last update that
 * increased the error</b>, whatever the speed, a ghost at rest included. An update that agrees with the estimate, or
 * leaves less to correct, keeps the count, so frequent updates do not postpone convergence. A larger error restarts
 * the count but never takes a smaller step than the correction under way was taking, so a stream of small new errors
 * cannot slow a large correction. An increase of 1 mm or less counts as none (rounding and jitter), so the last steps
 * can carry a few millimetres more than the figures below.
 * <p>
 * The 5% step is a smoothness target, not a limit: an error larger than {@code 1.5 × speed} units (thirty 5% steps,
 * that is 1.5 seconds of travel) is taken in thirty equal steps, each more than 5% of the velocity. No step is larger
 * than the greatest of 5% of the velocity, {@code error / 30} (the error being the one pending after the update that
 * started the count) and the step of the correction that update replaced. An error smaller than 5% of the velocity is
 * applied in a single frame; this is intended.
 * <p>
 * The drawn position is continuous across an update read at the update's own time, and across any later time when
 * the velocity did not change. When it did, a read after the update time also moves by the velocity change times
 * the elapsed time.
 * <p>
 * {@link #predict} has no effect: two reads between two frames return the same position. Only
 * {@link #advanceFrame} moves a correction on, once per call.
 * <p>
 * Performance targets:
 * - Prediction error < 10% of actual movement
 * - Correction per frame 5% of velocity, more when the 30-frame bound needs it
 * - Works with up to 200ms latency
 * <p>
 * Thread-safe: each ghost's state is one immutable value, replaced atomically.
 *
 * @author hal.hildebrand
 */
public class DeadReckoningEstimator {

    /**
     * The most frames a correction takes, counted from the last update that increased the error.
     */
    public static final int MAX_CORRECTION_FRAMES = 30;

    /**
     * The share of the velocity a correction moves each frame, while that is enough to finish within
     * {@link #MAX_CORRECTION_FRAMES}.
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
     * @param framesRemaining Frames left to finish it in, at least 1
     * @param minStep         The least a frame takes: the step of the correction this one replaced, 0 if none
     */
    public record CorrectionState(
        Vector3f totalError,
        int framesRemaining,
        float minStep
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
        // Most ghosts have nothing pending, and reading that costs far less than rewriting their entry. A correction
        // that arrives while this runs is advanced on the next frame.
        for (var entry : tracks.entrySet()) {
            if (entry.getValue().correction() != null) {
                tracks.computeIfPresent(entry.getKey(), (key, track) -> advance(track));
            }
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
            var frames = MAX_CORRECTION_FRAMES;
            var minStep = 0f;
            var underWay = track.correction();
            if (underWay != null) {
                var before = underWay.totalError();
                pending.add(before);
                if (pending.length() <= before.length() + NEGLIGIBLE_ERROR) {
                    frames = underWay.framesRemaining();             // no new error: the count carries on
                    minStep = underWay.minStep();
                } else {
                    minStep = nextStep(underWay, track.prediction().velocity());   // a restart never slows it
                }
            }
            var correction = pending.length() > NEGLIGIBLE_ERROR ? new CorrectionState(pending, frames, minStep) : null;
            return new Track(next, correction);
        });
    }

    private static Point3f extrapolate(PredictionState state, long timeMs) {
        float deltaSec = (timeMs - state.timestamp()) / 1000f;
        var position = new Point3f(state.position());
        position.scaleAdd(deltaSec, state.velocity(), position);
        return position;
    }

    /** The distance the next frame moves a correction, before it is cut to what is left. */
    private static float nextStep(CorrectionState correction, Vector3f velocity) {
        float floor = velocity.length() * MAX_CORRECTION_PER_FRAME;
        float share = correction.totalError().length() / correction.framesRemaining();
        return Math.max(Math.max(floor, share), correction.minStep());
    }

    private static Track advance(Track track) {
        var correction = track.correction();
        if (correction == null) {
            return track;
        }
        var error = correction.totalError();
        float length = error.length();
        float step = nextStep(correction, track.prediction().velocity());
        // the last frame's share is the whole remainder, so framesRemaining never passes 1 with an error pending
        if (step >= length - NEGLIGIBLE_ERROR) {
            return new Track(track.prediction(), null);
        }

        var remaining = new Vector3f(error);
        remaining.scale((length - step) / length);
        return new Track(track.prediction(),
                         new CorrectionState(remaining, correction.framesRemaining() - 1, correction.minStep()));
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
