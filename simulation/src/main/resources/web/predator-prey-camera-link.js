/**
 * The camera page's connection to the camera servers. In a world on several machines each has a server of its own, and the
 * page goes from one to the next as its camera does. While the camera is near the border it has two connections and tells
 * both where it is; it draws what the first sends until that one says to go over, so there is no gap.
 * <p>
 * When the server is gone, or silent for SILENT_MS while there are others, the page tries the next one it knows. A server
 * may also be full, and then the page asks again later. Without a valid ticket none lets it in, so it stops asking.
 * <p>
 * Every server counts ticks of its own. The page goes on counting from the last update that it drew: it places the first
 * one of another server by the time that has passed since.
 * <p>
 * No import and no DOM here, so the tests run this module under GraalJS.
 */

const SETTLED = 5;              // updates of a new server before it is drawn: the first lack what it has yet to ask others for
const RETRY_MS = 2000, SILENT_MS = 2000;
const MS_PER_TICK = 50;         // until measured
const SETTLE = 0.05;            // how much one update counts in the pace and in the distance between two servers' ticks

/**
 * Options:
 *   home       the address of the server the page came from, as in 'ws://host:port'
 *   createReader  makes the reader of one connection (createCameraReader of predator-prey-camera-stream.js)
 *   open       (address, {onMessage(buffer), onClose(reason)}) -> a connection with send(buffer) and close()
 *   onWelcome  called with the welcome of the first server, and of each that is connected after a loss
 *   onUpdate   (update, now): each update to draw, with its tick on the page's own count
 *   onLost     (reason): there is no connection. The reason is what the server gave: 'full' and 'address' when it has no
 *              room, in all or for this address, 'ticket', others, or none
 *   clock      milliseconds; the time of performance.now() unless given
 *
 * `start(now)` connects. `tell(message)` sends where the camera is. `check(now)`, called with every drawn frame, looks after
 * retries and silence. `address()` is where the drawn updates come from.
 */
export function createCameraLink({ home, createReader, open, onWelcome, onUpdate, onLost, clock = () => performance.now() }) {
    let first = null;           // what is drawn
    let second = null;          // where the camera goes next, if it does
    let secondAt = 0;           // no attempt at it before this
    let camera = null;          // the last message that said where it is
    let retryAt = Infinity, retryAddress = home;
    const known = new Set([home]);     // every server there is
    let tried = 0;              // servers in a row that sent nothing
    let drawn = null;           // {tick, at}: the last update, on the page's own count
    let msPerTick = MS_PER_TICK;

    const send = (to) => {
        if (camera !== null && to.welcomed) {
            to.connection.send(camera);
        }
    };

    function connect(address, now) {
        const link = { address, reader: createReader(), connection: null, welcomed: false, heardAt: now,
                       shift: null, updates: 0, closed: false, place: { address: null, now: false } };
        link.connection = open(address, {
            onMessage: (buffer) => {
                if (!link.closed) {
                    receive(link, buffer, clock());
                }
            },
            onClose: (reason) => lost(link, clock(), reason)
        });
        return link;
    }

    function end(link) {
        if (link !== null && !link.closed) {
            link.closed = true;
            link.connection.close();
        }
    }

    function receive(link, buffer, now) {
        let message;
        try {
            message = link.reader.read(buffer);
        } catch (error) {
            // Without this message the later ones make no sense. A new connection starts with everything in reach.
            console.error('The camera stream cannot be read:', error);
            lost(link, now);
            link.connection.close();
            return;
        }
        link.heardAt = now;
        if (message.kind === 'welcome') {
            link.welcomed = true;
            if (link === first) {
                onWelcome(message);
            }
            send(link);
        } else if (message.kind === 'addresses') {
            message.addresses.forEach((address) => known.add(address));
        } else if (message.kind === 'place') {
            link.place = message;
            follow(now);
        } else {
            update(link, message, now);
        }
    }

    // Connects to where the first says the camera is going, and to nowhere else.
    function follow(now) {
        if (first === null) {
            return;
        }
        const { address } = first.place;
        if (second !== null && second.address !== address) {
            end(second);
            second = null;
            secondAt = 0;
        }
        if (address !== null && second === null && now >= secondAt) {
            second = connect(address, now);
        }
    }

    function promote(now) {
        first = second;
        second = null;
        secondAt = 0;
        follow(now);
    }

    function update(link, message, now) {
        tried = 0;
        // Where the page's own count is now, by the clock
        const count = drawn === null ? message.tick : drawn.tick + (now - drawn.at) / msPerTick;
        const shift = count - message.tick;
        if (link.shift === null) {
            link.shift = drawn === null ? 0 : shift;
        } else if (link === second) {
            link.shift += SETTLE * (shift - link.shift);
        }
        if (link === second) {
            link.updates++;
            if (!first.place.now || link.updates < SETTLED) {
                return;
            }
            end(first);
            promote(now);
        }
        const tick = Math.max(message.tick + link.shift, drawn === null ? -Infinity : drawn.tick + 0.01);
        if (drawn !== null && now > drawn.at && now - drawn.at < 1000 && tick - drawn.tick > 0.25) {
            msPerTick += SETTLE * ((now - drawn.at) / (tick - drawn.tick) - msPerTick);
        }
        drawn = { tick, at: now };
        onUpdate({ ...message, tick }, now);
    }

    function lost(link, now, reason) {
        if (link.closed) {
            return;
        }
        link.closed = true;
        if (link === second) {
            // The first goes on, wherever the camera is, until the other is back.
            second = null;
            secondAt = now + RETRY_MS;
            return;
        }
        if (second !== null) {
            promote(now);
            return;
        }
        onLost(reason);
        if (reason === 'ticket') {
            first = null;
            return;
        }
        next(link, now);
    }

    // The next server after a loss: at once if there is one that has not been tried, else after a while.
    function next({ address: from }, now) {
        const all = [...known];
        const address = all[(all.indexOf(from) + 1) % all.length];
        first = null;
        if (++tried < all.length) {
            first = connect(address, now);
        } else {
            tried = 0;
            retryAt = now + RETRY_MS;
            retryAddress = address;
        }
    }

    return {
        start: (now) => {
            first = connect(home, now);
        },
        tell: (message) => {
            camera = message;
            for (const link of [first, second]) {
                if (link !== null) {
                    send(link);
                }
            }
        },
        check: (now) => {
            if (first === null) {
                if (now >= retryAt) {
                    retryAt = Infinity;
                    first = connect(retryAddress, now);
                }
            } else if (known.size > 1 && now - first.heardAt > SILENT_MS) {
                const silent = first;
                lost(silent, now);
                silent.connection.close();
            } else {
                follow(now);
            }
        },
        address: () => first === null ? null : first.address
    };
}
