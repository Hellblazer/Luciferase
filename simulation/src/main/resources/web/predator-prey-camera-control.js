/**
 * How the camera of predator-prey-camera.js gets about: the keys that fly it, the animal it follows, the one a click means,
 * and when the server is told where it is. Points and vectors are anything with x, y and z. No import, no DOM and no
 * Three.js, so the tests run this module under GraalJS.
 */

// What each key adds: ahead, to the right, up.
const KEYS = {
    w: [1, 0, 0], arrowup: [1, 0, 0], s: [-1, 0, 0], arrowdown: [-1, 0, 0],
    d: [0, 1, 0], arrowright: [0, 1, 0], a: [0, -1, 0], arrowleft: [0, -1, 0],
    e: [0, 0, 1], q: [0, 0, -1]
};

/**
 * The keys held down. `press(key)` is true when the key is one that flies the camera. `velocity(forward, right, speed)`
 * is where they take it, {x, y, z} a second, or null when none is held; up is the world's.
 */
export function createFlight() {
    const held = new Set();
    return {
        press: (key) => {
            const name = String(key).toLowerCase();
            if (!(name in KEYS)) {
                return false;
            }
            held.add(name);
            return true;
        },
        release: (key) => held.delete(String(key).toLowerCase()),
        releaseAll: () => held.clear(),
        velocity: (forward, right, speed) => {
            let ahead = 0, side = 0, up = 0;
            for (const name of held) {
                ahead += KEYS[name][0];
                side += KEYS[name][1];
                up += KEYS[name][2];
            }
            const x = ahead * forward.x + side * right.x;
            const y = ahead * forward.y + side * right.y + up;
            const z = ahead * forward.z + side * right.z;
            const length = Math.hypot(x, y, z);
            return length < 1e-6 ? null : { x: x / length * speed, y: y / length * speed, z: z / length * speed };
        }
    };
}

/**
 * Follows one animal: the point the camera looks at glides to it and then stays on it. `positionOf(id)` gives where it is
 * drawn, or null when it is not there. `step(target, elapsedMs)` returns how far to move the camera and what it looks at,
 * or null when there is nothing to follow. When the animal is gone the camera stays where it is and `onLost()` is called.
 */
export function createFollower({ positionOf, onLost = () => {}, glideMs = 250 }) {
    let id = null;
    let offset = null;
    return {
        id: () => id,
        follow: (next) => {
            id = next;
            offset = null;
        },
        stop: () => {
            id = null;
        },
        step: (target, elapsedMs) => {
            if (id === null) {
                return null;
            }
            const at = positionOf(id);
            if (at === null) {
                id = null;
                onLost();
                return null;
            }
            if (offset === null) {
                offset = { x: target.x - at.x, y: target.y - at.y, z: target.z - at.z };
            }
            const left = Math.exp(-elapsedMs / glideMs);
            offset.x *= left;
            offset.y *= left;
            offset.z *= left;
            return { x: at.x + offset.x - target.x, y: at.y + offset.y - target.y, z: at.z + offset.z - target.z };
        }
    };
}

/**
 * The id of the first animal that the ray from `origin` along the unit vector `direction` meets, or null. `each(visit)`
 * calls visit(id, x, y, z) for every animal; one is met when the ray passes within `radius` of it, or within a fiftieth of
 * how far off it is, so that a distant one can be hit too.
 */
export function pick(origin, direction, each, radius) {
    let best = null, nearest = Infinity;
    each((id, x, y, z) => {
        const dx = x - origin.x, dy = y - origin.y, dz = z - origin.z;
        const along = dx * direction.x + dy * direction.y + dz * direction.z;
        if (along <= 0 || along >= nearest) {
            return;
        }
        const beside = Math.hypot(dx - along * direction.x, dy - along * direction.y, dz - along * direction.z);
        if (beside <= Math.max(radius, along / 50)) {
            best = id;
            nearest = along;
        }
    });
    return best;
}

/**
 * A place with company: where, of `candidates` animals taken evenly from all, the one with the most others within `radius`
 * is, {x, y, z}; null when there are no animals. `each` is as for pick().
 */
export function busiest(each, radius, candidates = 100) {
    const all = [];
    each((id, x, y, z) => all.push({ x, y, z }));
    let best = null, most = -1;
    for (let i = 0; i < all.length; i += Math.ceil(all.length / candidates)) {
        const at = all[i];
        const near = all.filter((p) => Math.hypot(p.x - at.x, p.y - at.y, p.z - at.z) <= radius).length;
        if (near > most) {
            most = near;
            best = at;
        }
    }
    return best;
}

/**
 * When to tell the server where the camera is: `due(position, now)` is true, and counts it as told, when it has moved by
 * more than `distance` since the last time and that is at least `everyMs` ago. `reset()` makes the next one due.
 */
export function createReporter({ everyMs = 50, distance = 0.25 } = {}) {
    let told = null, toldAt = 0;
    return {
        reset: () => {
            told = null;
        },
        due: (position, now) => {
            if (told !== null && (now - toldAt < everyMs
                || Math.hypot(position.x - told.x, position.y - told.y, position.z - told.z) <= distance)) {
                return false;
            }
            told = { x: position.x, y: position.y, z: position.z };
            toldAt = now;
            return true;
        }
    };
}
