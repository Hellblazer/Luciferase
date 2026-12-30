/**
 * Reads the binary messages of /ws/camera (CameraStream.java and CameraView.java, which describe the bytes): the welcome,
 * after every published tick what changed among the entities within the camera's reach, and in a world on several machines
 * which server the camera belongs to. An update holds only what the one before it did not say, so every message must be
 * read, in order, by the reader of its connection.
 * <p>
 * No import, no DOM and no Three.js here, so the tests run this module under GraalJS.
 */

export const VERSION = 2;

const WELCOME = 0, FULL = 1, CHANGES = 2, PLACE = 3, ADDRESSES = 4;
const CROWDED = 1;
const STEPS = 64;               // to a world unit
const ESCAPE = -128;
const HEADER_BYTES = 28;
const TYPES = ['PREY', 'PREDATOR'];

/** The message that says where the camera is. */
export function cameraMessage(x, y, z) {
    const view = new DataView(new ArrayBuffer(12));
    view.setFloat32(0, x, true);
    view.setFloat32(4, y, true);
    view.setFloat32(8, z, true);
    return view.buffer;
}

/**
 * The reader of one connection. `read(buffer)` takes a message, an ArrayBuffer, and returns either
 * {kind: 'welcome', worldSize, reach}, or {kind: 'place', address, now} (the server the camera belongs to, null for this one,
 * and whether to go over to it at once), or {kind: 'addresses', addresses} (all other servers), or {kind: 'update', full, tick, connection, crowded, entities}, where `entities` is
 * all that is in reach now, as {id, x, y, z, type}. The list is new each time, but an entity's object is written again by
 * the next update. `crowded` says that there are more in reach than were sent. It throws when a message is not one it
 * can follow; the connection is then of no more use.
 */
export function createCameraReader() {
    let known = [];
    let tick = 0;
    let ticks = 1;              // between the last two updates

    function read(buffer) {
        const view = new DataView(buffer);
        const kind = view.getUint8(0);
        if (kind === WELCOME) {
            const version = view.getUint8(1);
            if (version !== VERSION) {
                throw new Error(`The server speaks version ${version} of the camera stream, this page ${VERSION}`);
            }
            return { kind: 'welcome', worldSize: view.getFloat32(4, true), reach: view.getFloat32(8, true) };
        }
        if (kind === PLACE) {
            const what = view.getUint8(1);
            return { kind: 'place', address: what === 0 ? null : text(buffer, view, 2), now: what === 2 };
        }
        if (kind === ADDRESSES) {
            const addresses = [];
            for (let n = view.getUint8(1), at = 2; n > 0; n--) {
                addresses.push(text(buffer, view, at));
                at += 2 + view.getUint16(at, true);
            }
            return { kind: 'addresses', addresses };
        }
        if (kind !== FULL && kind !== CHANGES) {
            throw new Error(`Unknown camera message ${kind}`);
        }
        return update(view, kind === FULL);
    }

    // Addresses are ASCII; GraalJS, which runs this in the tests, has no TextDecoder.
    function text(buffer, view, at) {
        return String.fromCharCode(...new Uint8Array(buffer, at + 2, view.getUint16(at, true)));
    }

    // Where the last movement, `move` over `ticks`, puts an entity `elapsed` ticks on; as CameraView.expected.
    function expected(move, elapsed) {
        return move === 0 ? 0 : Math.floor((2 * move * elapsed + ticks) / (2 * ticks));
    }

    function update(view, full) {
        const before = view.getUint16(2, true), added = view.getUint16(4, true);
        if (before !== (full ? 0 : known.length)) {
            throw new Error(`An update for ${before} entities, but ${known.length} are known`);
        }
        const now = view.getUint32(12, true);
        const cornerX = view.getInt32(16, true), cornerY = view.getInt32(20, true), cornerZ = view.getInt32(24, true);
        const elapsed = (now - tick) >>> 0;
        const next = [];
        let at = HEADER_BYTES + Math.ceil(before / 8);
        for (let k = 0; k < before; k++) {
            if ((view.getUint8(HEADER_BYTES + (k >> 3)) >> (k & 7) & 1) === 0) {
                continue;
            }
            const track = known[k];
            const dx = view.getInt8(at);
            let x, y, z;
            if (dx === ESCAPE) {
                x = cornerX + view.getUint16(at + 1, true);
                y = cornerY + view.getUint16(at + 3, true);
                z = cornerZ + view.getUint16(at + 5, true);
                at += 7;
            } else {
                x = track.x + expected(track.mx, elapsed) + dx;
                y = track.y + expected(track.my, elapsed) + view.getInt8(at + 1);
                z = track.z + expected(track.mz, elapsed) + view.getInt8(at + 2);
                at += 3;
            }
            track.mx = x - track.x;
            track.my = y - track.y;
            track.mz = z - track.z;
            place(track, x, y, z);
            next.push(track);
        }
        for (let k = 0; k < added; k++) {
            const id = view.getUint32(at, true);
            const track = { x: 0, y: 0, z: 0, mx: 0, my: 0, mz: 0,
                            entity: { id, x: 0, y: 0, z: 0, type: TYPES[view.getUint8(at + 10)] ?? 'DEFAULT' } };
            place(track, cornerX + view.getUint16(at + 4, true), cornerY + view.getUint16(at + 6, true),
                  cornerZ + view.getUint16(at + 8, true));
            at += 11;
            next.push(track);
        }
        if (at !== view.byteLength) {
            throw new Error(`A camera update of ${view.byteLength} bytes was read to ${at}`);
        }
        known = next;
        tick = now;
        ticks = elapsed;
        return { kind: 'update', full, tick: now, connection: view.getUint32(8, true),
                 crowded: (view.getUint8(1) & CROWDED) !== 0, entities: known.map((track) => track.entity) };
    }

    function place(track, x, y, z) {
        track.x = x;
        track.y = y;
        track.z = z;
        track.entity.x = x / STEPS;
        track.entity.y = y / STEPS;
        track.entity.z = z / STEPS;
    }

    return { read };
}
