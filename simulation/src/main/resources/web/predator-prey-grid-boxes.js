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
export function boxPlacement(min, max, grow, minEdge) {
    const edge = (lo, hi) => Math.max(hi - lo + 2 * grow, minEdge);
    return {
        cx: (min.x + max.x) / 2, cy: (min.y + max.y) / 2, cz: (min.z + max.z) / 2,
        sx: edge(min.x, max.x), sy: edge(min.y, max.y), sz: edge(min.z, max.z)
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
 *  - worldSize(): the size of the world, 0 or less while unknown.
 *  - createLines(material): a new box outline, an object with `visible`, `position` and `scale`. `material` is
 *    {color, opacity, transparent, depthWrite}: this function decides what each kind of outline looks like, the page only
 *    makes the Three.js object from it.
 *  - show(lines) and hide(lines): put an outline in the scene and take it out of it.
 *
 * `update(entityBoxes)` draws the boxes of one frame: a leaf whose box is empty has none drawn, and a leaf that is not in
 * the frame loses the one it had. A frame without entityBoxes (another server) clears them all, and so does `clear()`,
 * which the page calls when the entity socket closes, so the boxes do not stay on screen frozen.
 */
export function createEntityBoxes({ toggle, worldSize, createLines, show, hide }) {
    const drawn = new Map();   // leaf id -> { box, reach }
    let reachVisible = toggle.checked === true;

    const outline = (color, opacity) => createLines({ color, opacity, transparent: true, depthWrite: false });

    toggle.addEventListener('change', (event) => {
        reachVisible = event.target.checked === true;
        for (const objects of drawn.values()) {
            objects.reach.visible = reachVisible;
        }
    });

    function update(entityBoxes) {
        const entries = readEntityBoxes(entityBoxes);
        const size = worldSize();
        const minEdge = size > 0 ? MIN_BOX_EDGE_FRACTION * size : 1;
        const live = new Set();
        for (const entry of entries) {
            if (entry.empty) {
                continue;
            }
            live.add(entry.id);
            let objects = drawn.get(entry.id);
            if (!objects) {
                objects = { box: outline(ENTITY_BOX_COLOR, ENTITY_BOX_OPACITY), reach: outline(REACH_COLOR, REACH_OPACITY) };
                show(objects.box);
                show(objects.reach);
                drawn.set(entry.id, objects);
            }
            placeBox(objects.box, boxPlacement(entry.min, entry.max, 0, minEdge));
            placeBox(objects.reach, boxPlacement(entry.min, entry.max, reachGrowth(entry, size), minEdge));
            objects.reach.visible = reachVisible;
        }
        for (const [id, objects] of drawn) {
            if (!live.has(id)) {
                hide(objects.box);
                hide(objects.reach);
                drawn.delete(id);
            }
        }
    }

    return { update, clear: () => update(undefined), count: () => drawn.size };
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
