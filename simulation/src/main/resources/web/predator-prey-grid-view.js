/**
 * What predator-prey-grid.js decides about drawing the entities: how big they are, how many instances each species' mesh
 * holds, which of its two meshes it uses, and what of the instance buffers to send to the GPU. No import, no DOM and no
 * Three.js: the meshes are passed in, so the tests run this module under GraalJS.
 */

/** The most entities of one type that are drawn. Above it the page says how many of them it draws. */
export const HARD_MAX_PER_TYPE = 20000;

/** The body-size control: a factor on the size the bodies have had so far. */
export const BODY_SIZE = { min: 0.25, max: 1.5, step: 0.05, initial: 0.35 };

/**
 * Where Reset Camera puts the camera and what it looks at, in world edges from the world's corner. Close enough that a
 * prey at the initial body size reads as a fish; the target is under the world's middle so that the cube still fits.
 */
export const RESET_VIEW = { position: [1.478, 0.952, 1.478], target: [0.5, 0.3, 0.5] };

// A species is drawn with its plain mesh when it has many entities or they are a few pixels long. The second pair of
// figures is where it goes back, so a camera or a count near the edge does not switch to and fro. The pixel figures are
// under what the reset view shows (a prey is about 12 pixels long in a window 1000 high, half that in one 500 high), so
// the default view has the detailed fish, also after a first frame drawn before the world size arrived; the count is
// what limits the load.
const LOW_ABOVE_COUNT = 4000, HIGH_BELOW_COUNT = 3500;
const LOW_BELOW_PIXELS = 4.5, HIGH_ABOVE_PIXELS = 5.5;

export function clampBodySize(value) {
    const size = Number(value);
    return Number.isFinite(size) && size > 0 ? Math.min(BODY_SIZE.max, Math.max(BODY_SIZE.min, size)) : BODY_SIZE.initial;
}

/**
 * The body-size slider and its label. The slider takes its range from BODY_SIZE and starts at `initial`; moving it changes
 * `size()`, the label and what `remember(size)` is told. The page scales every body it draws by `size()` on every frame,
 * so a change reaches the animals on screen and those born later.
 */
export function createBodySizeControl({ slider, label, initial, remember }) {
    let size = initial;
    const show = () => {
        label.textContent = `${size.toFixed(2)}x`;
    };
    slider.min = BODY_SIZE.min;
    slider.max = BODY_SIZE.max;
    slider.step = BODY_SIZE.step;
    slider.value = size;
    show();
    slider.addEventListener('input', () => {
        size = clampBodySize(slider.value);
        show();
        remember(size);
    });
    return { size: () => size };
}

/**
 * The leaf outlines to have up: the list that came with the frame now drawn, so that the outlines change when the fish and
 * the boxes do; the newest one received when no frame that carries one is drawn, or when the stream is silent. `carried`
 * is what the motion module's attached() gives.
 */
export function outlinesDue(carried, newest, silent) {
    return (!silent && carried?.from?.bubbles) || newest;
}

// A size from the address or from storage; null when it is not a number in the control's range.
function givenSize(value) {
    const size = Number(value);
    return size >= BODY_SIZE.min && size <= BODY_SIZE.max ? size : null;
}

/**
 * The body size to start with: the address's `?bodySize=` when it is a size the control allows, else what was stored last
 * time when that is one, else BODY_SIZE.initial. Either argument is the text as read, or null when there was none.
 */
export function readBodySize(fromAddress, stored) {
    return givenSize(fromAddress) ?? givenSize(stored) ?? BODY_SIZE.initial;
}

/**
 * How many instances a species' mesh should hold for `needed` entities, having room for `current`: as it is when they
 * fit, else at least double and a quarter more than needed, and never more than `hardMax`.
 */
export function instanceCapacity(current, needed, hardMax = HARD_MAX_PER_TYPE) {
    if (needed <= current || current >= hardMax) {
        return current;
    }
    return Math.min(hardMax, Math.max(2 * current, Math.ceil(1.25 * needed)));
}

/** A body's length on screen in pixels: `length` world units, `distance` from a camera with this vertical field of view. */
export function projectedPixels(length, distance, fovDegrees, viewportHeight) {
    return length / Math.max(distance, 1) * viewportHeight / (2 * Math.tan(fovDegrees * Math.PI / 360));
}

/** Whether to draw with the plain mesh, given how it was drawn last. */
export function lowDetail(count, pixels, wasLow) {
    if (wasLow) {
        return count > HIGH_BELOW_COUNT || pixels < HIGH_ABOVE_PIXELS;
    }
    return count > LOW_ABOVE_COUNT || pixels < LOW_BELOW_PIXELS;
}

// Send the first `length` numbers of an instance attribute to the GPU, not the whole buffer.
function upload(attribute, length) {
    attribute.clearUpdateRanges();
    attribute.addUpdateRange(0, length);
    attribute.needsUpdate = true;
}

/**
 * Draws one species as it is at `now`. `species` is {type, mesh, swim, capacity, geometries: {high, low}, low, total}:
 * `mesh` an instanced mesh with room for `capacity` entities and `swim` its per-instance (phase, amplitude, bend)
 * attribute. The mesh is grown first, through `grow(species, capacity)` (which replaces `mesh` and `swim` and sets
 * `capacity`), when there is more of the type to draw than it holds: what the newest frame has, and what has left it and
 * is still drawn. `view.pixels` is a body's length on screen. Nothing is sent to the GPU for a species with no entities.
 * Returns how many were drawn; `species.total` is how many the newest frame has.
 */
export function drawSpecies(species, motion, now, scale, grow, view, hardMax = HARD_MAX_PER_TYPE) {
    species.total = motion.count(species.type);
    const capacity = instanceCapacity(species.capacity, motion.drawable(species.type), hardMax);
    if (capacity > species.capacity) {
        grow(species, capacity);
    }
    const drawn = motion.write(species.type, now, species.mesh.instanceMatrix.array, species.swim.array, scale,
                               species.capacity);
    species.mesh.count = drawn;
    species.low = lowDetail(drawn, view.pixels, species.low);
    species.mesh.geometry = species.low ? species.geometries.low : species.geometries.high;
    if (drawn > 0) {
        upload(species.mesh.instanceMatrix, 16 * drawn);
        upload(species.swim, 3 * drawn);
    }
    return drawn;
}

/** 'Drawn 20000 of 25000 prey' for each type with more than are drawn, '' when all are. `species` as drawSpecies keeps them. */
export function shortfallText(species) {
    let text = '';
    for (const { type, mesh, total } of species) {
        if (total > mesh.count) {
            const name = type === 'PREY' ? 'prey' : type === 'PREDATOR' ? 'predators' : 'others';
            text += `${text ? '; ' : ''}drawn ${mesh.count} of ${total} ${name}`;
        }
    }
    return text ? text[0].toUpperCase() + text.substring(1) : '';
}
