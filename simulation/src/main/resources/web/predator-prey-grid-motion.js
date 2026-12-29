/**
 * Entity motion for predator-prey-grid.js: where each entity is drawn, which way it faces and how its body moves. The
 * server sends positions about 20 times a second and the browser draws 60 or more.
 * <p>
 * <b>Timeline.</b> Frames are placed on the server's tick, not on their arrival times, so a frame that arrives late or
 * early does not change the speed anything is drawn at. The page draws a little in the past (two frame intervals) and
 * interpolates between two received positions; it never extrapolates. The playhead holds at the newest frame when frames
 * stop, and jumps only after a gap too long to play through.
 * <p>
 * <b>Coming and going.</b> An entity appears when the playhead reaches the first frame that holds it, where it was then,
 * and one that a frame no longer holds is drawn until the playhead reaches that frame: a prey is there until the hunter
 * drawn beside it has reached it. After a restart of the timeline, what the new frame does not hold goes at once.
 * <p>
 * <b>Clock.</b> The playhead follows a recovered clock, not the arrivals: each frame is due one frame interval after the
 * last, and an arrival only nudges that due time a little. The interval is the slope of arrival against tick over about
 * the last second, so frames that are batched, queued behind a busy page or jittered leave both almost unmoved. A stream
 * that has really paused or changed pace is taken up after a few frames (one that is now faster, after half a second,
 * or a second when it follows late frames). What arrives closer together than the stream's pace right after a long gap is
 * read as what queued up behind a blocked page, and is not measured until the gaps are the stream's own again, or for a
 * minute at most. When frames are running late against the clock, the display runs further behind, by
 * however much more than half a frame they are late.
 * <p>
 * Whatever else a frame carries that is drawn (the entity boxes) is queued with the frame and read back for the same
 * playhead: {@code attached()}. It may describe the simulation some ticks before its frame does, as the server's boxes
 * do (they are taken one tick before the moves), and is then read that much later on the frames' timeline.
 * <p>
 * <b>Heading.</b> The velocity over one frame either side of the playhead, followed at a bounded turn rate and held when
 * the entity is nearly still. The entity's up vector is carried along with each turn and then rolled toward upright
 * plus a bank, at a bounded rate, so there is no flip when it swims straight up or down.
 * <p>
 * No import, no DOM and no Three.js here, so the module runs under any JavaScript engine (the tests run it under
 * GraalJS; see TEST_FRAMEWORK_GUIDE.md). Drawing allocates nothing: results go into the caller's typed arrays.
 */

const isNumber = (value) => typeof value === 'number' && Number.isFinite(value);

const clamp = (value, lo, hi) => Math.min(hi, Math.max(lo, value));

const TWO_PI = 2 * Math.PI;

/**
 * How each species swims and turns. Speeds are simulation units per simulation second; turn and roll rates are radians
 * per simulation second (at playback speed 2 they look twice as fast); tail beats are per wall second.
 * <p>
 * The tail follows the speed in body lengths, of the body as it is drawn: `length` model units times the scale write() is
 * given. Its beat is `beat + beatPerLength * pace` a second and its sweep `amplitude + amplitudePerLength * pace` of the
 * body, where pace is body lengths per simulation second, up to maxPace. A speed-up of `surge` body lengths a second
 * over the recent speed adds the whole of beatBurst and amplitudeBurst for a moment. So a prey cruising at 1.5 body
 * lengths a second beats 2 times a second and one bursting at 4.5 beats 4.4 times, with nearly twice the sweep.
 * <p>
 * The limits sit at or above what the demo's animals can do (`PreyBehavior.TURN_RATE` 4.5 rad/s, which fleeing prey
 * reach, and `PackHuntingBehavior.TURN_RATE` 1.6), so a heading keeps up with its path, and a slow fish whose velocity
 * swings round still does not spin.
 */
export const SPECIES = {
    PREY: {
        length: 6, maxTurn: 4.5, maxRoll: 2.0, maxBank: 0.7, bankGain: 0.55,
        beat: 0.8, beatPerLength: 0.8, beatBurst: 2.0, maxPace: 6, surge: 0.5,
        amplitude: 0.04, amplitudePerLength: 0.016, amplitudeBurst: 0.02,
        bendGain: 0.09, maxBend: 0.22
    },
    PREDATOR: {
        length: 12.5, maxTurn: 2.0, maxRoll: 1.2, maxBank: 0.45, bankGain: 0.45,
        beat: 0.4, beatPerLength: 0.5, beatBurst: 1.0, maxPace: 5, surge: 0.4,
        amplitude: 0.03, amplitudePerLength: 0.012, amplitudeBurst: 0.012,
        bendGain: 0.07, maxBend: 0.13
    },
    DEFAULT: {
        length: 5, maxTurn: 2.5, maxRoll: 1.5, maxBank: 0.5, bankGain: 0.5,
        beat: 0.7, beatPerLength: 0.7, beatBurst: 1.6, maxPace: 6, surge: 0.5,
        amplitude: 0.03, amplitudePerLength: 0.012, amplitudeBurst: 0.015,
        bendGain: 0.05, maxBend: 0.1
    }
};

// Frames kept per entity. The playhead trails the newest by two intervals and reads one more either side; the rest is
// room to play through a burst of frames without jumping.
const HISTORY = 16;
// Behind the newest frame by more than this many intervals, the playhead jumps instead of playing through.
const MAX_BEHIND = 10;
// The frame interval is measured from the newest mark (a frame's arrival and tick) at least this old, so that jitter and
// batching are spread over many frames; and over no less than the second figure, or the slope is mostly jitter.
const SPAN_MS = 1000, MIN_SPAN_MS = 500;
const MARKS = 64;
// How fast a new measurement is taken up: the weight of one is the time it covers over that time plus this.
const SETTLE_MS = 1200;
// How far a frame's arrival moves the due time toward itself.
const CLOCK_GAIN = 0.05;
// The lateness the display makes room for fades by this each frame.
const LATE_DECAY = 0.995;
// This many frames in a row far from the clock, and not coming back to it, re-anchor it: the stream paused or changed.
const OFF_FRAMES = 4;
// A frame that arrives sooner than this after the last one, and sooner than 0.6 of the running interval, had queued up
// behind a busy page: its gap says nothing about the stream. The demo does not send frames closer than 33 ms apart.
const QUEUED_MS = 25;
// Gaps that give each tick PACE_STEP times the running time, or one PACE_STEP'th of it, are a change of pace if they
// go on: SLOW_FRAMES of the long ones in a row are a stream that has slowed down. A run of short ones (queued or not)
// that keeps that average for MIN_SPAN_MS and runs ahead of the clock, which no queue or delay can do, is a stream that
// has sped up. Either way the run's own pace is taken up.
const PACE_STEP = 1.3, SLOW_FRAMES = 6;
// After a gap of over PAUSE_FRAMES intervals, frames closer together than PACED of an interval are a backlog being
// worked off: they are not measured. That ends with two gaps of the stream's own in a row, or when the last SLOW_FRAMES
// gaps average that much (a jittered stream has no two in a row). It ends at the latest DRAIN_SPANS times the gap
// later, which is long enough to work off a backlog at four fifths of an interval a frame, and no later than
// DRAIN_MAX_MS, so that a stream that stayed faster after a long pause is taken up.
const PACED = 0.9, DRAIN_SPANS = 6, DRAIN_MAX_MS = 60000;
// The time constant the playhead closes on its delay with, ordinarily and while a backlog is worked off.
const FOLLOW_MS = 400, DRAIN_FOLLOW_MS = 100;
// The playhead takes this long to change its speed by the stream's own, so that what it closes on may move at once.
const SPEED_UP_MS = 120;
// A gap of this many intervals is a pause, if it is also over maxIntervalMs; so a slow stream, whose ordinary gap is
// seconds long, is not read as one pause after another. Until the interval is known (three measurements) the last gap
// stands for it, and the first gap after a start is never a pause.
const PAUSE_FRAMES = 4;
// The most a heading or a roll turns in a second of wall time, radians (0.15 in a 60th of a second), at playback speeds
// up to TURN_SPEED. The rates in SPECIES are per simulation second, so a fast playback would otherwise snap a body
// round. Above TURN_SPEED it grows with the square root of the speed: the paths turn faster on screen too, and a limit
// that stayed put would leave bodies sideways to them.
const MAX_TURN_RATE = 9, TURN_SPEED = 2;

// Offsets into a track's state array.
const FX = 0, FY = 1, FZ = 2;            // unit heading
const UX = 3, UY = 4, UZ = 5;            // unit up, at right angles to the heading
const HEADING = 6;                       // 1 once a heading has come from motion
const SPEED = 7;                         // smoothed speed
const YAW = 8;                           // smoothed yaw rate, positive turning left
const PHASE = 9, BURST = 10, AMPLITUDE = 11, BEND = 12;
const AGE = 13;                          // ms the entity has been shown
const PX = 14, PY = 15, PZ = 16;         // position at the playhead
// ms of playback since the display reached the frame without the entity, over which it shrinks away; -1 until then
const SHRINKING = 17;
const STATE_SIZE = 18;

// Offsets into the scratch array. The draw loop's helpers hand numbers to each other through it: a JavaScript engine
// may put every fraction passed to or returned from a function it has not inlined on the heap.
const POSITION = 0, BACK = 3, AHEAD = 6;    // three coordinates each
const VELOCITY = 9, SPEED_NOW = 12;
const AXIS = 13, ANGLE = 16;
const SCRATCH_SIZE = 17;

function hash(id) {
    let h = 2166136261;
    for (let i = 0; i < id.length; i++) {
        h = Math.imul(h ^ id.charCodeAt(i), 16777619);
    }
    return (h >>> 0) / 4294967296;
}

/**
 * Tracks entities across frames. Options, all optional:
 *   intervalMs       the frame interval assumed until two frames have arrived (50)
 *   maxIntervalMs    a gap between frames shorter than this is never a pause; after a pause, which is also
 *                    four frame intervals long, the entities jump to the new frame (2000)
 *   silentMs         after this long with no frame (or four intervals, if longer) the stream is
 *                    silent: the bodies stop swimming (3000)
 *   attachedLagTicks how many ticks before its own frame the thing attached to a frame describes (1)
 *   maxTurnRate      the most a heading or a roll turns, radians per second of wall time, at playback speeds up to 2;
 *                    above that, this times the square root of half the speed (6)
 *   delayIntervals   how many frame intervals behind the newest frame the display runs (2)
 *   secondsPerTick   simulation seconds in one tick of the frame's tick number (0.05)
 *   minSpeed         slower than this, in units per second, an entity keeps its heading (1.5)
 *   scaleInMs        how long a new entity takes to grow to full size, and one that has gone to shrink to nothing (400)
 *   species          per type, how it swims and turns ({@link SPECIES}; DEFAULT for a type it does not name)
 *   typeOf           entity -> the name of the group it is drawn in (its `type`, or 'DEFAULT')
 */
export function createEntityMotion(options = {}) {
    const startInterval = options.intervalMs ?? 50;
    const maxIntervalMs = options.maxIntervalMs ?? 2000;
    const delayIntervals = options.delayIntervals ?? 2;
    const secondsPerTick = options.secondsPerTick ?? 0.05;
    const silentMs = options.silentMs ?? 3000;
    const attachedLag = options.attachedLagTicks ?? 1;
    const maxTurnRate = options.maxTurnRate ?? MAX_TURN_RATE;
    const minSpeed = options.minSpeed ?? 1.5;
    const scaleInMs = options.scaleInMs ?? 400;
    const species = options.species ?? SPECIES;
    const typeOf = options.typeOf ?? ((entity) => entity.type || 'DEFAULT');

    const tracks = new Map();       // id -> track
    let groups = new Map();         // type -> tracks in the newest frame, in its order
    let leaving = new Map();        // type -> tracks the newest frame has not, still to be drawn
    const swimming = new Map();     // type -> rows of the last write() that are not shrinking away
    let skipped = 0;

    // The frames: their place on the timeline (ticks, or frame counts when a frame has no tick), newest at `seq`.
    const times = new Float64Array(HISTORY);
    let seq = -1;                   // index of the newest frame
    let firstSeq = 0;               // the oldest frame the history runs back to
    let serial = 0;                 // one per call of frame()
    let ticked = false;
    let arrivedAt = null;
    let gaps = 0;
    let msPerUnit = startInterval;
    let unitsPerFrame = 1;
    let measured = 0;               // measurements of the interval since the last restart
    let lastGap = 0;                // ms between the last two frames
    // The recovered clock: when the newest frame was due, how late frames have lately run against it, and the marks
    // (arrival, place on the timeline) the interval is measured from.
    let due = 0;
    let lateness = 0;
    let offClock = 0, lastLate = 0, measuredAt = 0;
    const markAt = new Float64Array(MARKS), markTime = new Float64Array(MARKS);
    let marks = 0;
    // A backlog being worked off: until when at the latest, and the gaps of the stream's own seen in a row.
    let drainUntil = 0, paced = 0;
    // The last gaps of a backlog being worked off, their number and their sum.
    const recent = new Float64Array(SLOW_FRAMES);
    let drained = 0, recentSum = 0;
    // Whether the frame before this one came long after its own predecessor, and how long the current run of fast frames
    // has to last to be taken for a faster stream.
    let afterLong = false, closeSpan = 0;
    // The run of close frames and the run of far-apart ones: how many, and the arrival and place they are counted from.
    let close = 0, closeAt = 0, closeTime = 0;
    let far = 0, farAt = 0, farTime = 0;
    const extras = new Array(HISTORY).fill(null);   // what was attached to each frame
    const sample = { from: null, to: null, a: 0 };
    let still = false;              // the stream is silent

    let playhead = null;
    let bend = 0;                   // how much faster than the stream the playhead last ran, as a part of it
    let advancedAt = null;
    let step = 0;                   // one per advance; a track is integrated once per step
    let simDt = 0;                  // simulation seconds the last advance moved
    let wallDt = 0;                 // wall ms the last advance covered
    let turnLimit = 0;              // the most a body turns in the last advance, whatever the simulation covered
    let playedMs = 0;               // how much of the timeline the last advance played, as ms of the stream

    // The pair of frames the playhead is between, and the pairs either side of it that give the velocity.
    let atLo = 0, atHi = 0, atA = 0;
    let backLo = 0, backHi = 0, backA = 0, backTime = 0;
    let aheadLo = 0, aheadHi = 0, aheadA = 0, aheadTime = 0;

    function reset() {
        firstSeq = seq + 1;
        playhead = null;
        bend = 0;
        gaps = 0;
        measured = 0;
        marks = 0;
        lateness = 0;
        offClock = 0;
        lastLate = 0;
        drainUntil = 0;
        close = 0;
        far = 0;
        afterLong = false;
        msPerUnit = startInterval;
    }

    function mark(now, time) {
        markAt[marks % MARKS] = now;
        markTime[marks % MARKS] = time;
        marks++;
    }

    // Takes the wall time of a tick from the newest mark at least SPAN_MS old, or the oldest one kept.
    function measure(now, time) {
        const oldest = Math.max(0, marks - MARKS);
        let j = marks - 1;
        while (j > oldest && now - markAt[j % MARKS] < SPAN_MS) {
            j--;
        }
        const span = now - markAt[j % MARKS], units = time - markTime[j % MARKS];
        if (units <= 0 || span < MIN_SPAN_MS) {
            return;
        }
        const rate = span / units;
        measured++;
        // A stall covers a long time and says little: what one measurement covers counts as two frames at most.
        const covered = Math.min(now - measuredAt, 2 * msPerUnit * unitsPerFrame);
        const weight = Math.max(1 / (measured + 1), covered / (covered + SETTLE_MS));
        measuredAt = now;
        // Early on the assumed interval can be far out (a very slow playback): then the measured one is taken as it is.
        msPerUnit = measured <= 3 && (rate > 2 * msPerUnit || rate < 0.5 * msPerUnit) ? rate
            : msPerUnit + weight * (clamp(rate, 0.5 * msPerUnit, 2 * msPerUnit) - msPerUnit);
    }

    // Takes `rate` ms a unit as the stream's pace from this frame on: it has changed for good.
    function takeUp(now, time, rate) {
        msPerUnit = rate;
        gaps = Math.max(gaps, 2);
        due = now;
        marks = 0;
        mark(now, time);
        lateness = 0;
        offClock = 0;
        lastLate = 0;
        measured = Math.min(measured, 2);
        close = 0;
        far = 0;
        bend = 0;
    }

    // Counts the frames that come faster than the running pace; true when they have gone on so long, that fast, that
    // they are a stream and not jitter or a queue.
    function closeRun(now, time, gap, gapUnits) {
        const under = msPerUnit / PACE_STEP;
        if (close === 0) {
            if (gap >= gapUnits * under) {
                return false;
            }
            closeAt = now - gap;
            closeTime = time - gapUnits;
            // Frames that follow hard on a late one may be its queue: they have to go on for longer.
            closeSpan = afterLong ? SPAN_MS : MIN_SPAN_MS;
        }
        close++;
        if (now - closeAt >= (time - closeTime) * under) {
            close = 0;      // on average they are no faster than the pace
            return false;
        }
        return close >= OFF_FRAMES && now - closeAt >= closeSpan && time > closeTime;
    }

    // A gap of `gap` ms has just ended: what follows it may be what queued up behind it.
    function startDrain(now, gap) {
        drainUntil = now + Math.min(DRAIN_SPANS * gap, DRAIN_MAX_MS);
        paced = 0;
        drained = 0;
        recentSum = 0;
    }

    // Takes the gap of a frame that came during a backlog; true when the stream is back at its own pace.
    function drainedBy(gap, frameMs) {
        if (drained >= SLOW_FRAMES) {
            recentSum -= recent[drained % SLOW_FRAMES];
        }
        recent[drained % SLOW_FRAMES] = gap;
        recentSum += gap;
        drained++;
        paced = gap < PACED * frameMs ? 0 : paced + 1;
        return paced >= 2 || (drained >= SLOW_FRAMES && recentSum >= PACED * frameMs * SLOW_FRAMES);
    }

    // Keeps the clock for a frame that follows another: `gapUnits` further along the timeline, `gap` ms later.
    function tickClock(now, time, gap, gapUnits, interval) {
        const queued = gap < Math.min(QUEUED_MS, 0.6 * interval);
        if (gaps === 0 && queued) {
            // Queued before any ordinary gap (a burst that a restart landed in): the clock starts at its end.
            unitsPerFrame = gapUnits;
            msPerUnit = startInterval / gapUnits;
            due = now;
            marks = 0;
            mark(now, time);
            if (closeRun(now, time, gap, gapUnits)) {
                takeUp(now, time, (now - closeAt) / (time - closeTime));
            }
            return;
        }
        gaps++;
        if (gaps === 1) {
            unitsPerFrame = gapUnits;
            // The first gap may be a part of one (a client that joins gets the current frame at once).
            msPerUnit = startInterval / gapUnits;
            playhead = null;        // only now is it known how far behind to run
            due = now;
            mark(now, time);
            return;
        }
        unitsPerFrame += 0.2 * (Math.min(gapUnits, 4 * unitsPerFrame) - unitsPerFrame);
        const frameMs = msPerUnit * unitsPerFrame;
        due += gapUnits * msPerUnit;
        if (measured > 0 && gap > PAUSE_FRAMES * frameMs) {
            startDrain(now, gap);
        } else if (now < drainUntil) {
            if (drainedBy(gap, frameMs)) {
                // Back to the stream's own pace, from this frame: the clock is as far behind as the pause was long.
                drainUntil = 0;
                due = now;
                marks = 0;
                mark(now, time);
                lateness = 0;
                offClock = 0;
                lastLate = 0;
                close = 0;
                far = 0;
                afterLong = false;
                return;
            } else if (paced === 0) {
                // Part of a backlog: the clock runs on without it, a queued frame is never early, and the interval is
                // measured again from the end of the backlog, not across it.
                due = Math.min(due, now);
                lastLate = now - due;
                marks = 0;
                mark(now, time);
                offClock = 0;
                close = 0;
                far = 0;
                lateness *= LATE_DECAY;
                return;
            }
        }
        afterLong = far > 0;
        if (!queued && gap > PACE_STEP * gapUnits * msPerUnit) {
            if (far === 0) {
                farAt = now - gap;
                farTime = time - gapUnits;
            }
            if (++far >= SLOW_FRAMES && time > farTime) {
                takeUp(now, time, (now - farAt) / (time - farTime));
                return;
            }
        } else {
            far = 0;
        }
        const late = now - due;
        // (Ahead by the frames' own spacing: frameMs is by the old pace.)
        if (closeRun(now, time, gap, gapUnits) && late < -Math.max(2 * gap, 150)) {
            takeUp(now, time, (now - closeAt) / (time - closeTime));
            return;
        }
        const near = Math.abs(late) <= Math.max(4 * frameMs, 300);
        // Batching and jitter move a frame by less than this. One frame further out is a stall, which the clock and the
        // margin are not to follow; a second in a row is the stream changing.
        const usual = Math.abs(late) <= 1.5 * frameMs;
        const trusted = !queued && (usual || measured === 0 || Math.abs(lastLate) > 1.5 * frameMs);
        // No delay makes a frame early: one well ahead of the clock shows that the clock is behind.
        if (!queued && late < -Math.max(2 * frameMs, 150)) {
            due = now;
        }
        if (!queued) {
            // Far off and not coming back, at an ordinary spacing: not a queue draining, which closes in on the clock.
            offClock = !near && gap > 0.6 * frameMs && Math.abs(late) > Math.abs(lastLate) - 0.25 * frameMs
                ? offClock + 1 : 0;
            lastLate = late;
        }
        if (offClock >= OFF_FRAMES) {
            due = now;
            offClock = 0;
            marks = 0;
            lateness = 0;
            measured = Math.min(measured, 2);
            mark(now, time);
            return;
        }
        if (trusted) {
            measure(now, time);
            // A frame far off the clock is no place to measure from later.
            if (near) {
                mark(now, time);
            }
            due += CLOCK_GAIN * clamp(now - due, -2 * frameMs, 2 * frameMs);
        } else if (queued && usual) {
            due += CLOCK_GAIN * (now - due);
        }
        lateness = Math.max(lateness * LATE_DECAY, trusted && near ? Math.min(now - due - 0.5 * frameMs, 1.5 * frameMs) : 0);
    }

    // How long with no frame before the stream counts as silent. Until the interval is known, the last gap stands for it.
    function silentAfter() {
        const interval = msPerUnit * unitsPerFrame;
        return Math.max(silentMs, PAUSE_FRAMES * (measured >= 3 ? interval : Math.max(interval, lastGap)));
    }

    /**
     * Takes a frame's entities ({id, x, y, z, type}) that arrived at `now` (ms), with the frame's tick number if it has
     * one and whatever else of the frame is to be drawn on the same clock ({@link attached}). A new entity starts at its
     * position; one not in the frame goes on being drawn until the playhead gets to the frame, and there shrinks away.
     * An entry without an id or with a coordinate that is not a finite number is left out and counted by skipped().
     */
    function frame(entities, now, tick, attachment = null) {
        const hasTick = isNumber(tick);
        const newest = seq >= firstSeq ? times[seq % HISTORY] : null;
        const time = hasTick ? tick : (newest === null ? 0 : newest + 1);
        const gap = arrivedAt === null ? 0 : now - arrivedAt;
        const interval = msPerUnit * unitsPerFrame;
        // A pause taken for an ordinary gap before the interval is known would set it hundreds of times too long.
        const paused = (measured >= 3 || gaps > 0)
            && gap > Math.max(maxIntervalMs, PAUSE_FRAMES * (measured >= 3 ? interval : lastGap));
        const restart = arrivedAt === null || newest === null || hasTick !== ticked || paused || time < newest;
        // The same tick again (a server sends its current frame to a client that connects) replaces the newest frame.
        const repeat = !restart && time === newest;
        if (restart) {
            // A pause leaves the stream's pace as it was; what comes after it may be a backlog, which would measure as
            // a faster stream.
            const pace = paused && hasTick === ticked && time >= newest && measured >= 3
                ? [msPerUnit, unitsPerFrame, measured] : null;
            reset();
            ticked = hasTick;
            unitsPerFrame = 1;
            due = now;
            mark(now, time);
            if (pace !== null) {
                [msPerUnit, unitsPerFrame, measured] = pace;
                gaps = 2;
                startDrain(now, gap);
            }
        } else if (!repeat) {
            tickClock(now, time, gap, time - newest, interval);
        }
        if (!repeat) {
            seq++;
            arrivedAt = now;
            lastGap = gap;
        }
        const slot = seq % HISTORY;
        times[slot] = time;
        extras[slot] = attachment;

        serial++;
        groups = new Map();
        for (const entity of Array.isArray(entities) ? entities : []) {
            if (!entity || entity.id === undefined || entity.id === null
                || !isNumber(entity.x) || !isNumber(entity.y) || !isNumber(entity.z)) {
                skipped++;
                continue;
            }
            let track = tracks.get(entity.id);
            if (track === undefined || track.gone >= 0) {
                // New, or back after it had gone: it starts here, and is not on its way from anywhere.
                track = createTrack(String(entity.id));
                tracks.set(entity.id, track);
            } else if (track.serial === serial) {
                // The id is in this frame twice: the first entry is drawn.
                skipped++;
                continue;
            }
            track.serial = serial;
            track.seen = seq;
            track.history[3 * slot] = entity.x;
            track.history[3 * slot + 1] = entity.y;
            track.history[3 * slot + 2] = entity.z;
            const type = typeOf(entity);
            track.type = type;
            add(groups, type, track);
        }
        leaving = new Map();
        for (const [id, track] of tracks) {
            if (track.serial === serial) {
                continue;
            }
            if (track.gone < 0) {
                track.gone = seq;
                track.goneTime = time;
            }
            const shrunk = track.state[SHRINKING];
            // Nothing to wait for before the first render or after a restart, or for one that no earlier frame held, or
            // that has shrunk to nothing. One the display has not reached is dropped once the history it would be drawn
            // from has been written over, and one that was shrinking when the renders stopped some time after that.
            if (restart || advancedAt === null || track.born >= track.gone || shrunk >= scaleInMs
                || seq - track.gone >= (shrunk < 0 ? HISTORY - 3 : 2 * HISTORY)) {
                tracks.delete(id);
            } else {
                add(leaving, track.type, track);
            }
        }
    }

    function add(map, type, track) {
        let group = map.get(type);
        if (group === undefined) {
            group = [];
            map.set(type, group);
        }
        group.push(track);
    }

    function createTrack(id) {
        const random = hash(id);
        const state = new Float64Array(STATE_SIZE);
        // Until it has moved, an entity faces a direction of its own, level.
        state[FX] = Math.sin(TWO_PI * random);
        state[FZ] = Math.cos(TWO_PI * random);
        state[UY] = 1;
        state[PHASE] = TWO_PI * random;
        state[SHRINKING] = -1;
        // born, seen, gone: the first and last frames that held it, and the first that did not (-1 while it is in the
        // newest), with goneTime that frame's place on the timeline.
        return { state, history: new Float64Array(3 * HISTORY), born: seq, seen: seq, gone: -1, goneTime: 0, type: '',
                 serial: 0, step: 0 };
    }

    // The newest frame at or before `time`, as frame indices lo, hi and the fraction between them.
    function locate(time) {
        const oldest = Math.max(firstSeq, seq - HISTORY + 1);
        let lo = seq;
        while (lo > oldest && times[lo % HISTORY] > time) {
            lo--;
        }
        const hi = Math.min(seq, lo + 1);
        const span = times[hi % HISTORY] - times[lo % HISTORY];
        found[0] = lo;
        found[1] = hi;
        found[2] = span > 0 ? clamp((time - times[lo % HISTORY]) / span, 0, 1) : 0;
    }

    const found = new Float64Array(3);

    // Moves the playhead to `now`.
    function advance(now) {
        if (arrivedAt === null || now === advancedAt) {
            return;
        }
        const newest = times[seq % HISTORY];
        const delay = delayIntervals * unitsPerFrame;
        // The recovered clock, once there is one; until then the newest arrival stands for it.
        // While a backlog is worked off the newest frame is not the present, and the clock says nothing: the playhead
        // follows the delay behind the newest frame, and closely, or a queue that drains fast leaves it behind.
        const draining = now < drainUntil;
        // The newest frame steps on by a whole frame at each arrival; in between it is taken to move at the backlog's
        // own rate, so that a backlog worked off evenly, or a faster stream taken for one, is played evenly.
        const pace = draining && drained >= SLOW_FRAMES ? recentSum / SLOW_FRAMES : 0;
        const between = pace > 0 ? (Math.min(now - arrivedAt, pace) / pace - 0.5) * unitsPerFrame : 0;
        const target = draining ? newest + between - delay
            : newest + (now - (gaps < 2 ? arrivedAt : due + lateness)) / msPerUnit - delay;
        const elapsed = advancedAt === null ? 0 : Math.max(0, now - advancedAt);
        advancedAt = now;
        step++;
        wallDt = Math.min(elapsed, 100);
        still = now - arrivedAt > silentAfter();
        let moved = 0;
        if (playhead === null) {
            playhead = Math.min(target, newest);
        } else {
            const nominal = elapsed / msPerUnit;
            const error = target - (playhead + nominal);
            if (newest - playhead > MAX_BEHIND * unitsPerFrame) {
                playhead = Math.min(target, newest);    // too far to play through: a hidden tab
                bend = 0;
            } else {
                // A little fast or slow to stay on the delay; up to twice the speed after a burst left it well behind.
                const most = draining || error > 2 * unitsPerFrame ? nominal : 0.15 * nominal;
                const follow = 1 - Math.exp(-elapsed / (draining ? DRAIN_FOLLOW_MS : FOLLOW_MS));
                const wanted = nominal > 0 ? clamp(error * follow, -0.15 * nominal, most) / nominal : bend;
                const slew = elapsed / SPEED_UP_MS;
                bend = clamp(wanted, bend - slew, bend + slew);
                const correction = bend * nominal;
                const next = Math.max(playhead, Math.min(newest, playhead + nominal + correction));
                moved = next - playhead;
                playhead = next;
            }
        }
        simDt = moved * (ticked ? secondsPerTick : msPerUnit / 1000);
        playedMs = moved * msPerUnit;
        // Simulation seconds per wall second, as the stream has it: 1 without ticks, where the two are the same.
        const speed = ticked ? secondsPerTick * 1000 / msPerUnit : 1;
        turnLimit = maxTurnRate * Math.sqrt(Math.max(1, speed / TURN_SPEED)) * wallDt / 1000;

        locate(playhead);
        atLo = found[0]; atHi = found[1]; atA = found[2];
        const oldest = times[Math.max(firstSeq, seq - HISTORY + 1) % HISTORY];
        backTime = clamp(playhead - unitsPerFrame, oldest, newest);
        aheadTime = clamp(playhead + unitsPerFrame, oldest, newest);
        locate(backTime);
        backLo = found[0]; backHi = found[1]; backA = found[2];
        locate(aheadTime);
        aheadLo = found[0]; aheadHi = found[1]; aheadA = found[2];
        // What a frame carries describes `attachedLag` ticks before the frame: read it that much further on.
        locate(Math.min(newest, playhead + (ticked ? attachedLag : 0)));
        sample.from = extras[found[0] % HISTORY];
        sample.to = extras[found[1] % HISTORY];
        sample.a = found[2];
    }

    const work = new Float64Array(SCRATCH_SIZE);

    // A track's position between two frames, into the scratch array at `into`. A frame from before the track reads as
    // its first, and one from after it as its last.
    function read(track, lo, hi, a, into) {
        const from = 3 * (Math.max(Math.min(lo, track.seen), track.born) % HISTORY);
        const to = 3 * (Math.max(Math.min(hi, track.seen), track.born) % HISTORY);
        const history = track.history;
        work[into] = history[from] + (history[to] - history[from]) * a;
        work[into + 1] = history[from + 1] + (history[to + 1] - history[from + 1]) * a;
        work[into + 2] = history[from + 2] + (history[to + 2] - history[from + 2]) * a;
    }

    // Turns the vector at s[offset] about the unit axis at work[AXIS] by the angle at work[ANGLE].
    function rotate(s, offset) {
        const x = work[AXIS], y = work[AXIS + 1], z = work[AXIS + 2];
        const c = Math.cos(work[ANGLE]), n = Math.sin(work[ANGLE]);
        const vx = s[offset], vy = s[offset + 1], vz = s[offset + 2];
        const d = (x * vx + y * vy + z * vz) * (1 - c);
        s[offset] = vx * c + (y * vz - z * vy) * n + x * d;
        s[offset + 1] = vy * c + (z * vx - x * vz) * n + y * d;
        s[offset + 2] = vz * c + (x * vy - y * vx) * n + z * d;
    }

    function normalise(s, offset) {
        const length = Math.sqrt(s[offset] * s[offset] + s[offset + 1] * s[offset + 1] + s[offset + 2] * s[offset + 2]);
        s[offset] /= length;
        s[offset + 1] /= length;
        s[offset + 2] /= length;
    }

    // Upright, for a heading that has just been set.
    function level(s) {
        const fy = s[FY];
        if (Math.abs(fy) > 0.999) {
            s[UX] = 0; s[UY] = 0; s[UZ] = fy > 0 ? -1 : 1;
        } else {
            s[UX] = -fy * s[FX]; s[UY] = 1 - fy * fy; s[UZ] = -fy * s[FZ];
        }
    }

    // Turns a track toward the velocity at work[VELOCITY] and rolls it.
    function orient(s, kind) {
        const vx = work[VELOCITY], vy = work[VELOCITY + 1], vz = work[VELOCITY + 2], speed = work[SPEED_NOW];
        const yawBefore = Math.atan2(s[FX], s[FZ]);
        const flatBefore = Math.sqrt(s[FX] * s[FX] + s[FZ] * s[FZ]);
        if (speed >= minSpeed) {
            const dx = vx / speed, dy = vy / speed, dz = vz / speed;
            if (s[HEADING] === 0) {
                s[FX] = dx; s[FY] = dy; s[FZ] = dz;
                s[HEADING] = 1;
                level(s);
                normalise(s, UX);
                return;
            }
            let ax = s[FY] * dz - s[FZ] * dy, ay = s[FZ] * dx - s[FX] * dz, az = s[FX] * dy - s[FY] * dx;
            const sine = Math.sqrt(ax * ax + ay * ay + az * az);
            const cosine = s[FX] * dx + s[FY] * dy + s[FZ] * dz;
            const angle = Math.atan2(sine, cosine);
            const turn = Math.min(angle * (1 - Math.exp(-simDt / 0.15)), kind.maxTurn * simDt, turnLimit);
            if (sine > 1e-9) {
                ax /= sine; ay /= sine; az /= sine;
            } else {
                ax = s[UX]; ay = s[UY]; az = s[UZ];     // dead astern: turn about its own up
            }
            if (angle > 1e-9) {
                work[AXIS] = ax; work[AXIS + 1] = ay; work[AXIS + 2] = az; work[ANGLE] = turn;
                rotate(s, FX);
                rotate(s, UX);
            }
        }
        if (simDt > 0) {
            let yaw = Math.atan2(s[FX], s[FZ]) - yawBefore;
            yaw -= TWO_PI * Math.round(yaw / TWO_PI);
            const flat = Math.min(flatBefore, Math.sqrt(s[FX] * s[FX] + s[FZ] * s[FZ]));
            s[YAW] += (yaw * flat / simDt - s[YAW]) * (1 - Math.exp(-simDt / 0.25));
        }
        // Roll toward upright, leaning into the turn. Near vertical "upright" means little, so the roll rate fades out.
        const fy = s[FY];
        let tx = -fy * s[FX], ty = 1 - fy * fy, tz = -fy * s[FZ];
        const weight = Math.sqrt(tx * tx + ty * ty + tz * tz);
        if (weight > 1e-3) {
            tx /= weight; ty /= weight; tz /= weight;
            const lean = Math.tan(clamp(kind.bankGain * s[YAW], -kind.maxBank, kind.maxBank));
            // left = upright x heading
            const lx = ty * s[FZ] - tz * s[FY], ly = tz * s[FX] - tx * s[FZ], lz = tx * s[FY] - ty * s[FX];
            tx += lean * lx; ty += lean * ly; tz += lean * lz;
            const cosine = s[UX] * tx + s[UY] * ty + s[UZ] * tz;
            const sine = (s[UY] * tz - s[UZ] * ty) * s[FX] + (s[UZ] * tx - s[UX] * tz) * s[FY]
                + (s[UX] * ty - s[UY] * tx) * s[FZ];
            const most = Math.min(kind.maxRoll * weight * simDt, turnLimit);
            const roll = clamp(Math.atan2(sine, cosine) * (1 - Math.exp(-simDt / 0.2)), -most, most);
            work[AXIS] = s[FX]; work[AXIS + 1] = s[FY]; work[AXIS + 2] = s[FZ]; work[ANGLE] = roll;
            rotate(s, UX);
        }
        // Keep the two at right angles as rounding builds up.
        normalise(s, FX);
        const along = s[UX] * s[FX] + s[UY] * s[FY] + s[UZ] * s[FZ];
        s[UX] -= along * s[FX]; s[UY] -= along * s[FY]; s[UZ] -= along * s[FZ];
        normalise(s, UX);
    }

    // Brings a track to the playhead.
    function update(track, kind, bodyLength) {
        track.step = step;
        const s = track.state;
        // A track that began within the history, after the frames the others have: it shows once the playhead gets there.
        const recent = track.born > firstSeq && seq - track.born < HISTORY;
        const first = recent ? times[track.born % HISTORY] : -Infinity;
        if (playhead < first - 1e-9) {
            return;
        }
        s[AGE] += wallDt;
        read(track, atLo, atHi, atA, POSITION);
        s[PX] = work[POSITION];
        s[PY] = work[POSITION + 1];
        s[PZ] = work[POSITION + 2];

        const from = Math.max(backTime, first);
        const ahead = track.gone < 0 ? aheadTime : Math.min(aheadTime, times[track.seen % HISTORY]);
        const seconds = (ahead - from) * (ticked ? secondsPerTick : msPerUnit / 1000);
        let vx = 0, vy = 0, vz = 0;
        if (seconds > 1e-9) {
            read(track, backLo, backHi, backA, BACK);
            read(track, aheadLo, aheadHi, aheadA, AHEAD);
            vx = (work[AHEAD] - work[BACK]) / seconds;
            vy = (work[AHEAD + 1] - work[BACK + 1]) / seconds;
            vz = (work[AHEAD + 2] - work[BACK + 2]) / seconds;
        }
        const speed = Math.sqrt(vx * vx + vy * vy + vz * vz);
        work[VELOCITY] = vx; work[VELOCITY + 1] = vy; work[VELOCITY + 2] = vz; work[SPEED_NOW] = speed;

        let excess = 0;
        if (s[HEADING] === 0) {
            s[SPEED] = speed;
        } else {
            excess = (speed - s[SPEED]) / bodyLength;
            s[SPEED] += (speed - s[SPEED]) * (1 - Math.exp(-simDt / 0.3));
        }
        orient(s, kind);

        // The body: the tail beats faster and wider the more body lengths a second it swims, and harder for a moment
        // when it speeds up.
        const pace = Math.min(s[SPEED] / bodyLength, kind.maxPace);
        // The effort comes on over a quarter of a second and wears off more slowly, so the beat rate has no step in it.
        const effort = clamp(excess / kind.surge, 0, 1);
        s[BURST] *= Math.exp(-wallDt / 600);
        if (effort > s[BURST]) {
            s[BURST] += (effort - s[BURST]) * (1 - Math.exp(-wallDt / 250));
        }
        const beat = kind.beat + kind.beatPerLength * pace + kind.beatBurst * s[BURST];
        // A silent stream stops the swim: the entities hold where they are, as they were.
        s[PHASE] = (s[PHASE] + (still ? 0 : TWO_PI * beat * wallDt / 1000)) % TWO_PI;
        const amplitude = kind.amplitude + kind.amplitudePerLength * pace + kind.amplitudeBurst * s[BURST];
        const ease = 1 - Math.exp(-wallDt / 150);
        s[AMPLITUDE] += (amplitude - s[AMPLITUDE]) * (s[AMPLITUDE] === 0 ? 1 : ease);
        s[BEND] = clamp(kind.bendGain * s[YAW], -kind.maxBend, kind.maxBend);
    }

    /**
     * Writes the entities of `type` as they are at `now`, in the order of the newest frame and then those that have left
     * it and have not yet shrunk away: for each, a column-major 4x4
     * matrix into `matrices` (16 numbers: the body's +Z along its heading, +Y up, scaled by `scale`) and its body motion
     * into `swim` (3 numbers: tail-beat phase in radians, amplitude and bend as fractions of body length). An entity
     * that is not visible yet has scale 0. Those shrinking away come last. At most `max` are written. Returns how many.
     */
    function write(type, now, matrices, swim, scale, max = Infinity) {
        advance(now);
        const group = groups.get(type), gone = leaving.get(type);
        const present = group?.length ?? 0, all = present + (gone?.length ?? 0);
        const kind = species[type] ?? species.DEFAULT;
        const bodyLength = kind.length * scale;
        let n = 0;
        // Two passes: what is shrinking away is written after everything that is still swimming, so the swimming ones are
        // the first alive(type) rows.
        for (let pass = 0; pass < 2; pass++) {
            for (let k = 0; k < all && n < max; k++) {
                const track = k < present ? group[k] : gone[k - present];
                const s = track.state;
                // The playhead has reached the frame that does not hold it: it stays as it last was and shrinks away.
                const reached = k >= present && playhead !== null && playhead >= track.goneTime - 1e-9;
                if (reached !== (pass === 1)) {
                    continue;
                }
                if (track.step !== step) {
                    if (!reached) {
                        update(track, kind, bodyLength);
                    } else if (s[SHRINKING] < 0) {
                        update(track, kind, bodyLength);        // once more, to bring it to its last place
                        s[SHRINKING] = Math.max(0, playhead - track.goneTime) * msPerUnit;
                    } else {
                        track.step = step;
                        s[SHRINKING] += playedMs;
                    }
                }
                if (s[SHRINKING] >= scaleInMs) {
                    continue;
                }
                const i = n++;
                // Growing in and shrinking away follow the same curve.
                const grown = Math.min(1, s[AGE] / scaleInMs);
                const left = 1 - Math.max(0, s[SHRINKING]) / scaleInMs;
                const size = scale * grown * grown * (3 - 2 * grown) * left * left * (3 - 2 * left);
                const m = 16 * i;
                // Columns: right-handed side (up x heading), up, heading, position.
                matrices[m] = (s[UY] * s[FZ] - s[UZ] * s[FY]) * size;
                matrices[m + 1] = (s[UZ] * s[FX] - s[UX] * s[FZ]) * size;
                matrices[m + 2] = (s[UX] * s[FY] - s[UY] * s[FX]) * size;
                matrices[m + 3] = 0;
                matrices[m + 4] = s[UX] * size;
                matrices[m + 5] = s[UY] * size;
                matrices[m + 6] = s[UZ] * size;
                matrices[m + 7] = 0;
                matrices[m + 8] = s[FX] * size;
                matrices[m + 9] = s[FY] * size;
                matrices[m + 10] = s[FZ] * size;
                matrices[m + 11] = 0;
                matrices[m + 12] = s[PX];
                matrices[m + 13] = s[PY];
                matrices[m + 14] = s[PZ];
                matrices[m + 15] = 1;
                swim[3 * i] = s[PHASE];
                swim[3 * i + 1] = s[AMPLITUDE];
                swim[3 * i + 2] = s[BEND];
            }
            if (pass === 0) {
                swimming.set(type, n);
            }
        }
        return n;
    }

    return {
        frame,
        write,
        /** Entities of `type` in the newest frame. */
        count: (type) => groups.get(type)?.length ?? 0,
        /** How many rows of the last write() of `type` are not shrinking away: they come first. */
        alive: (type) => swimming.get(type) ?? 0,
        /** The most write() can draw of `type`: those in the newest frame and those still on their way out. */
        drawable: (type) => (groups.get(type)?.length ?? 0) + (leaving.get(type)?.length ?? 0),
        /**
         * What is to be drawn beside the entities as of the last write(): {from, to, a}, the attachments of the two
         * frames around that instant and the fraction of the way between them; null before anything is drawn. The same
         * object each time.
         */
        attached: () => playhead === null ? null : sample,
        /** Calls visit(id, x, y, z) for each entity the last write() drew that is not shrinking away, with where it was. */
        shown: (visit) => {
            for (const [id, track] of tracks) {
                const s = track.state;
                if (s[AGE] > 0 && s[SHRINKING] < 0) {
                    visit(id, s[PX], s[PY], s[PZ]);
                }
            }
        },
        /** Where the last write() drew the entity `id`, {x, y, z}; null when it is not there, or is shrinking away. */
        position: (id) => {
            const s = tracks.get(id)?.state;
            return s !== undefined && s[AGE] > 0 && s[SHRINKING] < 0 ? { x: s[PX], y: s[PY], z: s[PZ] } : null;
        },
        /** Forgets what was attached to the frames so far (the stream that sent it has closed). */
        dropAttached: () => {
            extras.fill(null);
            sample.from = null;
            sample.to = null;
        },
        /** True when no frame has come for so long that the stream counts as stopped; false before the first one. */
        silent: (now) => arrivedAt !== null && now - arrivedAt > silentAfter(),
        /** Where on the timeline the display is (a tick number), or null before anything is drawn. */
        playhead: () => playhead,
        /** The running wall time between frames, ms. */
        intervalMs: () => msPerUnit * unitsPerFrame,
        /** Entries left out of frames so far. */
        skipped: () => skipped
    };
}
