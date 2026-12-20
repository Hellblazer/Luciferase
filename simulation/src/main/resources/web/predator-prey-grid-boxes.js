/**
 * The pure parts of the entity-box drawing and the status rows of predator-prey-grid.js. No import, no DOM and no
 * Three.js, so the functions run under any JavaScript engine.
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
    return [
        ['Tick', show(status.tick)],
        ['Ghosts held', String(sum('ghostsHeld'))],
        ['Ghosts sent', String(sum('ghostsSent'))],
        ['Empty boxes', String(status.bubbles.filter(leaf => leaf.entityBoxEmpty).length)],
        ['Splits refused (clearance)', refusedText],
        ['Moves refused (non-finite)', show(status.movesRefusedNonFinite)],
        ['Slack beyond clearance', show(status.slackBeyondClearance)],
        ['Adverts, non-candidate', show(status.advertsFromNonCandidates)]
    ];
}
