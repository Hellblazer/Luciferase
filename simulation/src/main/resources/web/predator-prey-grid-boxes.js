/**
 * The parts of predator-prey-grid.js that do not need a browser: the reading and placing of entity boxes, the status rows,
 * and two small controllers (the entity boxes on screen, the status poll) whose collaborators are passed in, so the
 * page gives them Three.js, `fetch` and the timers and a test gives them fakes. No import, no DOM and no Three.js here, so
 * the module runs under any JavaScript engine (the tests run it under GraalJS; see TEST_FRAMEWORK_GUIDE.md).
 */

const DASH = '\u2013';

const isNumber = (value) => typeof value === 'number' && Number.isFinite(value);

const isPoint = (p) => p !== null && typeof p === 'object' && isNumber(p.x) && isNumber(p.y) && isNumber(p.z);

/**
 * Reads the entityBoxes of an entity frame. An entry is {id, empty:true} for a leaf whose box is empty, which has no
 * corners, or {id, empty:false, min, max, r}, or {id, empty:false, min, max, rUnbounded:true} for a leaf whose R is
 * infinite (JSON cannot hold it; the demo never sends one). The entry returned has `r` (a number) and `unbounded`
 * (false), or `r: null` and `unbounded: true`. An entry that is none of these (a missing or non-finite corner or R) is
 * left out, so one bad entry does not stop the others from being drawn. Anything but an array gives no entries.
 */
export function readEntityBoxes(entityBoxes) {
    if (!Array.isArray(entityBoxes)) {
        return [];
    }
    const entries = [];
    for (const entry of entityBoxes) {
        if (!entry || typeof entry.id !== 'string') {
            continue;
        }
        if (entry.empty === true) {
            entries.push({ id: entry.id, empty: true });
        } else if (entry.empty === false && isPoint(entry.min) && isPoint(entry.max)) {
            if (entry.rUnbounded === true) {
                entries.push({ id: entry.id, empty: false, min: entry.min, max: entry.max, r: null, unbounded: true });
            } else if (isNumber(entry.r)) {
                entries.push({ id: entry.id, empty: false, min: entry.min, max: entry.max, r: entry.r, unbounded: false });
            }
        }
    }
    return entries;
}

/**
 * How far to grow a box to draw its reach: the entry's R, or, for an unbounded R, `worldSize` (the reach then covers the
 * whole world; at least 1 so a page that does not know the world yet still grows it).
 */
export function reachGrowth(entry, worldSize) {
    return entry.unbounded ? Math.max(worldSize, 1) : entry.r;
}

/**
 * Where to put and how to scale a unit cube so it draws the box [min, max] grown by `grow` on every side. An edge
 * shorter than `minEdge` is drawn at `minEdge`, centred on the box, so a box around one entity still shows.
 */
export function boxPlacement(min, max, grow, minEdge, into = {}) {
    into.cx = (min.x + max.x) / 2;
    into.cy = (min.y + max.y) / 2;
    into.cz = (min.z + max.z) / 2;
    into.sx = Math.max(max.x - min.x + 2 * grow, minEdge);
    into.sy = Math.max(max.y - min.y + 2 * grow, minEdge);
    into.sz = Math.max(max.z - min.z + 2 * grow, minEdge);
    return into;
}

/**
 * A frame's boxes by leaf id, the leaves with an empty box left out: what the page queues with the frame it came in and
 * hands back to `draw()`. Anything but an array of entries gives an empty map.
 */
export function boxesById(entityBoxes) {
    const boxes = new Map();
    for (const entry of readEntityBoxes(entityBoxes)) {
        if (!entry.empty) {
            boxes.set(entry.id, entry);
        }
    }
    return boxes;
}

// The rows that stand beside the prey and predator counts, in this order.
const PREDATION_ROWS = ['Born', 'Caught', 'Starved'];

/**
 * Where the rows of statusRows() go: `beside` the prey and predator counts, what was born, caught and starved over the
 * run; `below`, the rest in the order given. A status that does not carry the counters leaves `beside` empty.
 */
export function statusPanels(rows) {
    return {
        beside: PREDATION_ROWS.flatMap((label) => rows.filter((row) => row[0] === label)),
        below: rows.filter((row) => !PREDATION_ROWS.includes(row[0]))
    };
}

/**
 * The rows of the status panel, [label, text] pairs, from the JSON of /api/status: the sums over the leaves of the
 * ghosts held and sent, the leaves with an empty box, and the run's counters. A field the status lacks shows as a dash.
 * Returns no rows for anything else.
 */
export function statusRows(status) {
    if (!status || !Array.isArray(status.bubbles)) {
        return [];
    }
    const sum = (field) => status.bubbles.reduce((total, leaf) => total + (leaf[field] || 0), 0);
    const refused = status.splitsRefusedByClearance || {};
    const show = (value) => isNumber(value) ? String(value) : DASH;
    const refusedText = isNumber(refused.total)
        ? `${refused.total} (${isNumber(refused.thisTick) ? '+' + refused.thisTick : DASH})`
        : DASH;
    const rows = [
        ['Tick', show(status.tick)],
        ['Ghosts held', String(sum('ghostsHeld'))],
        ['Ghosts sent', String(sum('ghostsSent'))],
        ['Empty boxes', String(status.bubbles.filter(leaf => leaf.entityBoxEmpty).length)],
        ['Splits refused (clearance)', refusedText],
        ['Moves refused (non-finite)', show(status.movesRefusedNonFinite)],
        ['Slack beyond clearance', show(status.slackBeyondClearance)],
        ['Adverts, non-candidate', show(status.advertsFromNonCandidates)]
    ];
    // The predation counters, when the status carries them: the prey and hunters themselves are counted from the stream.
    if (isNumber(status.catches)) {
        rows.splice(1, 0, ['Caught', String(status.catches)], ['Born', show(status.births)],
                    ['Starved', show(status.starved)]);
    }
    const speed = playbackText(status.playback);
    if (speed !== null) {
        rows.splice(1, 0, ['Speed', speed]);
    }
    return rows;
}

/**
 * The Speed row of a status's `playback` ({speed, reachedSpeed, behind}): the speed asked for, as `3x`, or, when the
 * demo is behind, the speed reached and the one asked for, as `2.1x of 3x`. Null when there is no playback or no speed
 * in it (a demo that is driven by a test has none), so no row is shown.
 */
export function playbackText(playback) {
    if (!playback || !isNumber(playback.speed)) {
        return null;
    }
    const x = (value) => `${Number(value.toFixed(1))}x`;
    if (playback.behind === true && isNumber(playback.reachedSpeed)) {
        return `${x(playback.reachedSpeed)} of ${x(playback.speed)}`;
    }
    return x(playback.speed);
}

/** Colour and opacity of the entity boxes. */
export const ENTITY_BOX_COLOR = 0xffffff;
export const ENTITY_BOX_OPACITY = 0.95;

/** Colour of the reach, the box grown by R: saturated orange, clearly not the white of the entity boxes. */
export const REACH_COLOR = 0xff7a00;
export const REACH_OPACITY = 0.9;

/** A box around one entity or a flat group is drawn at least this fraction of the world on an edge. */
export const MIN_BOX_EDGE_FRACTION = 0.004;

/**
 * Puts an outline (a Three.js object, or anything with `position.set(x, y, z)` and `scale.set(x, y, z)`) where a
 * placement from boxPlacement() says: its centre, and its edges as the scale of the unit cube.
 */
export function placeBox(object, placement) {
    object.position.set(placement.cx, placement.cy, placement.cz);
    object.scale.set(placement.sx, placement.sy, placement.sz);
}

/**
 * The entity boxes on screen. Every entity frame carries each leaf's entity box and R; the box is drawn clearly and the
 * reach (the box grown by R) only when it is switched on, so it is an explanation of where ghosts come from and not the
 * ghost set.
 *
 * Collaborators, all passed in:
 *  - toggle: the reach checkbox, {checked, addEventListener(type, listener)}. Its state when this is created is the
 *    initial one (unchecked in the HTML, so off), and a `change` event, whose `target.checked` is the new state, applies to
 *    the reach of every box drawn and of every box drawn later.
 *  - showToggle: the "Show boxes" checkbox, of the same shape, or nothing, which is checked for good. Unchecked, no box
 *    and no reach shows, of those drawn and of those drawn later; checked again, the reach is as its own checkbox says.
 *  - worldSize(): the size of the world, 0 or less while unknown.
 *  - createLines(material): a new box outline, an object with `visible`, `position` and `scale`. `material` is
 *    {color, opacity, transparent, depthWrite}: this function decides what each kind of outline looks like, the page only
 *    makes the Three.js object from it.
 *  - show(lines) and hide(lines): put an outline in the scene and take it out of it.
 *
 * `draw(from, to, a)` draws the boxes at the fraction `a` of the way from one frame's boxes to the next's, both as
 * {@link boxesById} gives them. A side that moves outward is interpolated; a side that moves inward stays where it was
 * until the second frame is reached (`a` of 1). So a box always holds the interpolation of any two points its two ends
 * hold, and an entity that leaves a leaf, taking the leaf's far side with it, is not dropped by that box while it is
 * drawn on its way: interpolating that side too would pull the box away from under it. R is interpolated. A leaf in only
 * one of the two (a split or a collapse) is drawn as it was there, until the other end is reached. A leaf in neither
 * loses its outline; null for both clears all.
 * <p>
 * `cover(matrices, count)` is for after a draw: an entity on its way from one leaf to the next is between their boxes,
 * which do not meet, so each entity no outline holds stretches the nearest one, box and reach, until the next draw.
 * `matrices` is what the motion module's write() filled (column-major 4x4 each) and `count` is its alive(type): the rows
 * that are not shrinking away, which come first. An entity not visible yet is passed over. Which entities are held, and
 * which outline is nearest, is decided on the outlines as drawn, before any was stretched, so the result does not depend
 * on the order of the entities, and no side moves further than its entity was from the outline it stretches. With the
 * boxes switched off it does nothing.
 * <p>
 * `update(entityBoxes)` draws one frame's boxes as they are, and `clear()` removes them; the page calls it when the
 * entity socket closes, so the boxes do not stay on screen frozen.
 */
export function createEntityBoxes({ toggle, showToggle, worldSize, createLines, show, hide }) {
    const drawn = new Map();   // leaf id -> { box, reach, seen, lo, hi, low, high, grow }
    const outlines = [];       // the values of `drawn`, for cover()
    let reachVisible = toggle.checked === true;
    let boxesVisible = !showToggle || showToggle.checked === true;

    const setVisibility = (objects) => {
        objects.box.visible = boxesVisible;
        objects.reach.visible = boxesVisible && reachVisible;
    };

    const outline = (color, opacity) => createLines({ color, opacity, transparent: true, depthWrite: false });

    toggle.addEventListener('change', (event) => {
        reachVisible = event.target.checked === true;
        drawn.forEach(setVisibility);
    });
    showToggle?.addEventListener('change', (event) => {
        boxesVisible = event.target.checked === true;
        drawn.forEach(setVisibility);
    });

    // Scratch for the box between two, so drawing allocates nothing.
    const min = { x: 0, y: 0, z: 0 }, max = { x: 0, y: 0, z: 0 }, placement = {};
    let drawing = 0;           // one per draw: an outline not seen in it is removed
    let size = 0, minEdge = 1, fraction = 0;
    let lower = null, upper = null;

    // One coordinate of a side between `lo` and `hi`: `out` is -1 for a low side and 1 for a high one.
    function side(lo, hi, out) {
        const moved = (hi - lo) * out;
        return moved >= 0 || fraction >= 1 ? lo + (hi - lo) * fraction : lo;
    }

    function between(into, lo, hi, out) {
        into.x = side(lo.x, hi.x, out);
        into.y = side(lo.y, hi.y, out);
        into.z = side(lo.z, hi.z, out);
    }

    function place(id, lo, hi) {
        let objects = drawn.get(id);
        if (!objects) {
            objects = { box: outline(ENTITY_BOX_COLOR, ENTITY_BOX_OPACITY), reach: outline(REACH_COLOR, REACH_OPACITY),
                        seen: 0, lo: [0, 0, 0], hi: [0, 0, 0], low: [0, 0, 0], high: [0, 0, 0], grow: 0 };
            show(objects.box);
            show(objects.reach);
            drawn.set(id, objects);
        }
        objects.seen = drawing;
        between(min, lo.min, hi.min, -1);
        between(max, lo.max, hi.max, 1);
        const low = reachGrowth(lo, size);
        const grow = low + (reachGrowth(hi, size) - low) * fraction;
        placeBox(objects.box, boxPlacement(min, max, 0, minEdge, placement));
        // The outline as drawn, padding included: cover() tests `lo` and `hi`, which stay, and stretches `low` and `high`.
        objects.lo[0] = placement.cx - placement.sx / 2; objects.hi[0] = placement.cx + placement.sx / 2;
        objects.lo[1] = placement.cy - placement.sy / 2; objects.hi[1] = placement.cy + placement.sy / 2;
        objects.lo[2] = placement.cz - placement.sz / 2; objects.hi[2] = placement.cz + placement.sz / 2;
        for (let axis = 0; axis < 3; axis++) {
            objects.low[axis] = objects.lo[axis];
            objects.high[axis] = objects.hi[axis];
        }
        objects.grow = grow;
        placeBox(objects.reach, boxPlacement(min, max, grow, minEdge, placement));
        setVisibility(objects);
    }

    function placeUpper(hi, id) {
        const lo = lower === null ? undefined : lower.get(id);
        if (lo !== undefined) {
            place(id, lo, hi);
        } else if (fraction > 0 || lower === null) {
            place(id, hi, hi);
        }
    }

    function placeLowerOnly(lo, id) {
        if (fraction < 1 && (upper === null || !upper.has(id))) {
            place(id, lo, lo);
        }
    }

    function removeUnseen(objects, id) {
        if (objects.seen !== drawing) {
            hide(objects.box);
            hide(objects.reach);
            drawn.delete(id);
        }
    }

    function draw(from, to, a) {
        drawing++;
        size = worldSize();
        minEdge = size > 0 ? MIN_BOX_EDGE_FRACTION * size : 1;
        lower = from;
        upper = to;
        fraction = a;
        if (to !== null) {
            to.forEach(placeUpper);
        }
        if (from !== null) {
            from.forEach(placeLowerOnly);
        }
        drawn.forEach(removeUnseen);
        outlines.length = 0;
        drawn.forEach((objects) => outlines.push(objects));
    }

    // Stretches the outline nearest to the point (x, y, z) to it, if none holds it.
    function reachTo(x, y, z) {
        let nearest = null, least = Infinity;
        for (let i = 0; i < outlines.length; i++) {
            const { lo, hi } = outlines[i];
            const dx = Math.max(lo[0] - x, x - hi[0], 0);
            const dy = Math.max(lo[1] - y, y - hi[1], 0);
            const dz = Math.max(lo[2] - z, z - hi[2], 0);
            const d = dx * dx + dy * dy + dz * dz;
            if (d === 0) {
                return;
            }
            if (d < least) {
                least = d;
                nearest = outlines[i];
            }
        }
        if (nearest === null) {
            return;
        }
        const { low, high } = nearest;
        low[0] = Math.min(low[0], x); high[0] = Math.max(high[0], x);
        low[1] = Math.min(low[1], y); high[1] = Math.max(high[1], y);
        low[2] = Math.min(low[2], z); high[2] = Math.max(high[2], z);
        min.x = low[0]; min.y = low[1]; min.z = low[2];
        max.x = high[0]; max.y = high[1]; max.z = high[2];
        placeBox(nearest.box, boxPlacement(min, max, 0, 0, placement));
        placeBox(nearest.reach, boxPlacement(min, max, nearest.grow, 0, placement));
    }

    function update(entityBoxes) {
        const boxes = boxesById(entityBoxes);
        draw(boxes, boxes, 0);
    }

    function cover(matrices, count) {
        if (!boxesVisible) {
            return;
        }
        for (let i = 0; i < count; i++) {
            const m = 16 * i;
            const size = matrices[m + 8] * matrices[m + 8] + matrices[m + 9] * matrices[m + 9]
                         + matrices[m + 10] * matrices[m + 10];
            if (size > 0) {
                reachTo(matrices[m + 12], matrices[m + 13], matrices[m + 14]);
            }
        }
    }

    return { draw, cover, update, clear: () => draw(null, null, 0), count: () => drawn.size };
}

/**
 * The poll of the demo's counters (GET /api/status). One request is in flight at a time: a poll while the previous
 * request has not ended does nothing. The request is `fetchFn(url, { signal })` with the signal of an abort controller
 * made for that poll, and a request that does not end within `timeoutMs` is aborted through it, so the flag is released
 * and polling goes on. The flag is released, and the timer cleared, whichever way the poll ends, including when making
 * the controller, setting the timer or calling `fetchFn` throws at once.
 *
 * What counts as a failure: a rejected request, a body that does not parse, a render that throws, and a throw while
 * starting the request. A failure is reported once through `warn` and again only after a poll that did not fail; it leaves
 * the rows as they were. A response that is not ok (an HTTP error, such as the 404 before the first tick) is not a
 * failure: it is silent, shows nothing, and ends a run of failures as a success does.
 *
 * Collaborators, all passed in:
 *  - fetchFn(url, options): the page's `fetch`, called as a call (a bare `fetch` handed over by value has no `window`).
 *  - url: what to fetch.
 *  - render(rows): shows the rows of statusRows().
 *  - warn(error): reports a failure.
 *  - createAbortController(): {signal, abort()}.
 *  - setTimer(callback, ms) and clearTimer(timer).
 *
 * `poll()` returns true when it started a request and false when it was skipped or could not start one.
 */
export function createStatusPoller({ fetchFn, url, render, warn, createAbortController, setTimer, clearTimer, timeoutMs }) {
    let inFlight = false;
    let failing = false;

    function fail(error) {
        if (!failing) {
            warn(error);
        }
        failing = true;
    }

    function poll() {
        if (inFlight) {
            return false;
        }
        inFlight = true;
        let timer = null;
        const release = () => {
            try {
                if (timer !== null) {
                    clearTimer(timer);
                }
            } finally {
                inFlight = false;
            }
        };
        let request;
        try {
            const controller = createAbortController();
            timer = setTimer(() => controller.abort(), timeoutMs);
            request = fetchFn(url, { signal: controller.signal });
        } catch (error) {
            release();
            fail(error);
            return false;
        }
        request
            .then(response => response.ok ? response.json() : null)
            .then(status => {
                failing = false;
                if (status) {
                    render(statusRows(status));
                }
            })
            .catch(fail)
            .finally(release);
        return true;
    }

    return { poll, inFlight: () => inFlight };
}
