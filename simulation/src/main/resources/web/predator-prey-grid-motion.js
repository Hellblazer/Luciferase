/**
 * Entity motion between frames for predator-prey-grid.js. The server sends entity positions about 20 times a second and
 * the browser draws 60 or more, so the page draws each entity on the line from where it was shown when a frame arrived
 * to that frame's position, reaching it one frame interval later. What is shown therefore trails the newest frame by
 * up to one interval. No import, no DOM and no Three.js here, so the module runs under any JavaScript engine (the tests
 * run it under GraalJS; see TEST_FRAMEWORK_GUIDE.md).
 */

const isNumber = (value) => typeof value === 'number' && Number.isFinite(value);

const clamp = (value, lo, hi) => Math.min(hi, Math.max(lo, value));

/**
 * Tracks entities across frames. Options, all optional:
 *   intervalMs     the frame interval assumed until two frames have arrived (50)
 *   minIntervalMs  the shortest interval a measured gap can give (10)
 *   maxIntervalMs  the longest; a longer gap between frames is a pause, not a rate: the entities jump to the new
 *                  frame and the interval is left as it was (2000, so frames up to 2 s apart, as at a playback
 *                  speed of 0.025, are still drawn between)
 *   smoothing      weight of the newest gap in the running interval, above 0 and at most 1 (0.2)
 *   minMove        a move shorter than this, in world units, keeps the entity's last heading (0.01)
 *   typeOf         entity -> the name of the group it is drawn in (its `type`, or 'DEFAULT')
 */
export function createEntityMotion(options = {}) {
    const minIntervalMs = options.minIntervalMs ?? 10;
    const maxIntervalMs = options.maxIntervalMs ?? 2000;
    const smoothing = options.smoothing ?? 0.2;
    const minMove = options.minMove ?? 0.01;
    const typeOf = options.typeOf ?? ((entity) => entity.type || 'DEFAULT');

    const tracks = new Map();   // id -> track
    let groups = new Map();     // type -> tracks in frame order
    let intervalMs = clamp(options.intervalMs ?? 50, minIntervalMs, maxIntervalMs);
    let arrivedAt = null;
    let serial = 0;
    let skipped = 0;

    // How far along the way to the newest frame the display is at `now`: 0 when it arrived, 1 an interval later.
    function progress(now) {
        if (arrivedAt === null) {
            return 1;
        }
        return clamp((now - arrivedAt) / intervalMs, 0, 1);
    }

    /**
     * Takes a frame's entities ({id, x, y, z, type}) that arrived at `now` (ms). An entity seen before starts from
     * where it is shown at `now`; a new one starts at its position. Entities not in the frame are forgotten. An entry
     * without an id or with a coordinate that is not a finite number is left out and counted by skipped().
     */
    function frame(entities, now) {
        const shown = progress(now);
        let paused = false;
        if (arrivedAt !== null) {
            const gap = now - arrivedAt;
            if (gap > maxIntervalMs) {
                paused = true;
            } else if (gap > 0) {
                // One long gap (a stall) counts as at most four intervals, so it does not slow the motion for long.
                const counted = Math.min(gap, 4 * intervalMs);
                intervalMs = clamp(intervalMs + smoothing * (counted - intervalMs), minIntervalMs, maxIntervalMs);
            }
        }
        serial++;
        groups = new Map();
        for (const entity of Array.isArray(entities) ? entities : []) {
            if (!entity || entity.id === undefined || entity.id === null
                || !isNumber(entity.x) || !isNumber(entity.y) || !isNumber(entity.z)) {
                skipped++;
                continue;
            }
            let track = tracks.get(entity.id);
            if (track === undefined) {
                track = { fx: entity.x, fy: entity.y, fz: entity.z, tx: entity.x, ty: entity.y, tz: entity.z,
                          dx: 0, dy: 0, dz: 1, serial: 0 };
                tracks.set(entity.id, track);
            } else if (track.serial === serial) {
                // The id is in this frame twice: the first entry is drawn.
                skipped++;
                continue;
            } else {
                const mx = entity.x - track.tx, my = entity.y - track.ty, mz = entity.z - track.tz;
                const moved = Math.sqrt(mx * mx + my * my + mz * mz);
                if (moved > minMove) {
                    track.dx = mx / moved;
                    track.dy = my / moved;
                    track.dz = mz / moved;
                }
                if (paused) {
                    track.fx = entity.x;
                    track.fy = entity.y;
                    track.fz = entity.z;
                } else {
                    track.fx += (track.tx - track.fx) * shown;
                    track.fy += (track.ty - track.fy) * shown;
                    track.fz += (track.tz - track.fz) * shown;
                }
                track.tx = entity.x;
                track.ty = entity.y;
                track.tz = entity.z;
            }
            track.serial = serial;
            const type = typeOf(entity);
            let group = groups.get(type);
            if (group === undefined) {
                group = [];
                groups.set(type, group);
            }
            group.push(track);
        }
        for (const [id, track] of tracks) {
            if (track.serial !== serial) {
                tracks.delete(id);
            }
        }
        arrivedAt = now;
    }

    /**
     * Calls visit(index, x, y, z, dx, dy, dz) for each entity of `type`, in the order of the newest frame, with its
     * position at `now` and its unit heading. Returns how many there are.
     */
    function draw(type, now, visit) {
        const group = groups.get(type);
        if (group === undefined) {
            return 0;
        }
        const a = progress(now);
        for (let i = 0; i < group.length; i++) {
            const t = group[i];
            visit(i, t.fx + (t.tx - t.fx) * a, t.fy + (t.ty - t.fy) * a, t.fz + (t.tz - t.fz) * a, t.dx, t.dy, t.dz);
        }
        return group.length;
    }

    return {
        frame,
        draw,
        /** Entities of `type` in the newest frame. */
        count: (type) => groups.get(type)?.length ?? 0,
        /** True when every entity is drawn at its newest position, so drawing again changes nothing. */
        settled: (now) => progress(now) >= 1,
        /** The running frame interval, ms. */
        intervalMs: () => intervalMs,
        /** Entries left out of frames so far. */
        skipped: () => skipped
    };
}
