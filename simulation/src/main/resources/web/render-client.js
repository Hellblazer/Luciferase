/**
 * RenderClient - WebSocket client for the Luciferase ESVO rendering server.
 *
 * Connects to a Javalin WebSocket server at /ws/render, handles binary ESVO
 * frames, JSON error messages, auto-reconnection with exponential backoff, and
 * viewport update throttling.
 *
 * Usage:
 *   const client = new RenderClient('ws://localhost:7090/ws/render');
 *   client.on('binaryFrame', (arrayBuffer) => { ... parse it ... });
 *   client.on('statusChange', ({ connected, reconnecting, attempt, authFailed }) => { ... });
 *   client.on('serverMessage', (jsonMsg) => { ... handle errors ... });
 *   client.connect();
 *   client.sendRegisterClient('my-client', viewport);
 *   client.sendUpdateViewport(viewport);
 *   client.disconnect();
 */

// ============================================================================
// Constants
// ============================================================================

const DEFAULT_MAX_RECONNECT_ATTEMPTS = 10;
const DEFAULT_RECONNECT_BASE_DELAY_MS = 1000;
const DEFAULT_MAX_RECONNECT_DELAY_MS = 30_000;

/** Close code the server uses for a refused credential. */
const CLOSE_UNAUTHORIZED = 4003;

// ============================================================================
// RenderClient
// ============================================================================

export class RenderClient {
    /**
     * Create a new RenderClient.
     *
     * @param {string} serverUrl - WebSocket URL, e.g. 'ws://localhost:7090/ws/render'
     * @param {object} [options]
     * @param {string|null} [options.apiKey=null] - API key; exchanged for a single-use ticket over POST /api/ws-ticket
     *        (the key itself is never sent on the WebSocket or in a URL)
     * @param {number} [options.maxReconnectAttempts=10] - Max auto-reconnect attempts
     * @param {number} [options.reconnectBaseDelayMs=1000] - Base delay for exponential backoff (ms)
     * @param {number|null} [options.maxUpdatesPerSecond=null] - Throttle for sendUpdateViewport
     */
    constructor(serverUrl, options = {}) {
        this._serverUrl = serverUrl;
        this._apiKey = options.apiKey ?? null;
        this._maxReconnectAttempts = options.maxReconnectAttempts ?? DEFAULT_MAX_RECONNECT_ATTEMPTS;
        this._reconnectBaseDelayMs = options.reconnectBaseDelayMs ?? DEFAULT_RECONNECT_BASE_DELAY_MS;
        this._maxUpdatesPerSecond = options.maxUpdatesPerSecond ?? null;

        /** @type {WebSocket|null} */
        this._ws = null;

        /** @type {number} */
        this._reconnectAttempt = 0;

        /** @type {number|null} */
        this._reconnectTimer = null;

        /** @type {boolean} */
        this._intentionalClose = false;

        /** @type {boolean} True once the server has refused the credential; no reconnect follows */
        this._authFailed = false;

        /** @type {number} Timestamp (ms) of last sendUpdateViewport call that was sent; -Infinity before the first, so the first is never throttled */
        this._lastViewportSendTime = -Infinity;

        /** @type {Map<string, Set<Function>>} */
        this._listeners = new Map();
    }

    // ============================================================================
    // Event Emitter (on / off / _emit)
    // ============================================================================

    /**
     * Register an event listener.
     *
     * Events:
     *   - 'binaryFrame'   : (arrayBuffer: ArrayBuffer) => void
     *   - 'statusChange'  : ({ connected: boolean, reconnecting: boolean, attempt: number, authFailed?: boolean }) => void
     *   - 'serverMessage' : (jsonMsg: object) => void
     *
     * @param {string} event
     * @param {Function} handler
     */
    on(event, handler) {
        if (!this._listeners.has(event)) {
            this._listeners.set(event, new Set());
        }
        this._listeners.get(event).add(handler);
    }

    /**
     * Remove an event listener.
     *
     * @param {string} event
     * @param {Function} handler
     */
    off(event, handler) {
        const handlers = this._listeners.get(event);
        if (handlers) {
            handlers.delete(handler);
        }
    }

    /**
     * Emit an event to all registered listeners.
     *
     * @param {string} event
     * @param {*} payload
     */
    _emit(event, payload) {
        const handlers = this._listeners.get(event);
        if (!handlers) return;
        for (const handler of handlers) {
            try {
                handler(payload);
            } catch (err) {
                console.error(`RenderClient: error in '${event}' handler:`, err);
            }
        }
    }

    // ============================================================================
    // Connection Management
    // ============================================================================

    /**
     * URL of the ticket endpoint, derived from the WebSocket URL: ws://host:port/... becomes
     * http://host:port/api/ws-ticket, wss:// becomes https://.
     *
     * @returns {string}
     */
    _ticketUrl() {
        const m = /^ws(s?):\/\/([^/?#]+)/i.exec(this._serverUrl);
        if (!m) {
            throw new Error(`RenderClient: not a ws:// or wss:// URL: ${this._serverUrl}`);
        }
        return `http${m[1]}://${m[2]}/api/ws-ticket`;
    }

    /**
     * Sub-protocols to offer on the upgrade. With an API key the client first exchanges it for a short-lived
     * single-use ticket (POST /api/ws-ticket, key in an Authorization header on an ordinary request), and
     * offers ['luciferase.ticket', ticket]. A browser WebSocket cannot set an Authorization header, and a key
     * in the URL or in Sec-WebSocket-Protocol would sit in logs and proxies for as long as the key lives; a
     * ticket is spent by the upgrade and expires in seconds. Without a key no sub-protocol is offered.
     *
     * The ticket request is a cross-origin fetch when the page and the rendering server differ in origin; the
     * server answers it only for origins listed in {@code RenderingServerConfig.allowedOrigins}. A 404 means the
     * server has no key and no ticket endpoint: the client then offers nothing.
     *
     * Rejects with an Error whose {@code authFailed} is true when the server refuses the key (401) or the
     * address is locked out (429): no WebSocket is opened, so nothing reports "connected" first.
     *
     * @returns {Promise<string[]>}
     */
    async _fetchProtocols() {
        if (!this._apiKey) {
            return [];
        }
        const response = await fetch(this._ticketUrl(), {
            method: 'POST',
            headers: { 'Authorization': `Bearer ${this._apiKey}` },
            cache: 'no-store'
        });
        if (response.status === 404) {
            // A server with no API key has no ticket endpoint and needs no credential: connect without one.
            // If it does need one after all (a proxy in front hides the endpoint), the upgrade is refused with
            // 4003, which ends the retries; there is no loop.
            console.warn('RenderClient: no ticket endpoint (404); the server is not expected to need a key');
            return [];
        }
        if (!response.ok) {
            const err = new Error(`RenderClient: ticket request refused (HTTP ${response.status})`);
            err.authFailed = response.status === 401 || response.status === 429;
            throw err;
        }
        const body = await response.json();
        return ['luciferase.ticket', body.ticket];
    }

    /**
     * Open the WebSocket connection.
     *
     * @returns {Promise<void>} Resolves when the connection is open, rejects if it cannot be opened.
     */
    connect() {
        this._intentionalClose = false;
        this._authFailed = false;
        return this._open(true);
    }

    /**
     * Open a socket: fetch the sub-protocols (a fresh ticket every time), then connect.
     *
     * @param {boolean} initial - true for the first attempt from connect(), false for a reconnect
     * @returns {Promise<void>}
     */
    _open(initial) {
        return new Promise((resolve, reject) => {
            console.log(`RenderClient: ${initial ? 'connecting' : 'reconnecting'} to ${this._serverUrl}`);

            this._fetchProtocols().then((protocols) => {
                if (this._intentionalClose) {
                    reject(new Error('RenderClient: disconnected while connecting'));
                    return;
                }
                this._attach(new WebSocket(this._serverUrl, protocols), initial, resolve, reject);
            }).catch((err) => {
                console.error('RenderClient: cannot open the connection:', err);
                if (err && err.authFailed) {
                    this._authFailed = true;
                    this._emit('statusChange', {
                        connected: false, reconnecting: false, attempt: this._reconnectAttempt, authFailed: true
                    });
                } else if (!this._intentionalClose) {
                    this._scheduleReconnect();
                }
                reject(err);
            });
        });
    }

    /**
     * Wire the handlers of a new socket.
     *
     * @param {WebSocket} ws
     * @param {boolean} initial
     * @param {Function} resolve - settles the promise connect() returned
     * @param {Function} reject
     */
    _attach(ws, initial, resolve, reject) {
        this._ws = ws;
        ws.binaryType = 'arraybuffer';
        let opened = false;

        ws.onopen = () => {
            opened = true;
            console.log(`RenderClient: ${initial ? 'connected' : 'reconnected'}`);
            this._reconnectAttempt = 0;
            this._emit('statusChange', { connected: true, reconnecting: false, attempt: 0 });
            resolve();
        };

        ws.onclose = (event) => {
            console.log(`RenderClient: connection closed (code=${event.code}, wasClean=${event.wasClean})`);
            // 4003: the server refused the credential. Reconnecting with the same key only feeds the lockout.
            const authFailed = event.code === CLOSE_UNAUTHORIZED;
            if (authFailed) {
                this._authFailed = true;
            }
            this._emit('statusChange', {
                connected: false, reconnecting: false, attempt: this._reconnectAttempt, authFailed
            });
            if (!opened) {
                reject(new Error(`RenderClient: connection closed before it opened (code=${event.code})`));
            }
            if (!this._intentionalClose && !authFailed) {
                this._scheduleReconnect();
            }
        };

        ws.onerror = (error) => {
            console.error('RenderClient: WebSocket error:', error);
            // onclose follows onerror and settles the promise and the reconnect.
        };

        ws.onmessage = (event) => {
            this._handleMessage(event);
        };
    }

    /**
     * Schedule a reconnection attempt using exponential backoff.
     * Emits 'statusChange' with reconnecting=true while waiting.
     */
    _scheduleReconnect() {
        if (this._intentionalClose || this._authFailed) return;

        if (this._reconnectAttempt >= this._maxReconnectAttempts) {
            console.error(`RenderClient: max reconnect attempts (${this._maxReconnectAttempts}) reached`);
            this._emit('statusChange', { connected: false, reconnecting: false, attempt: this._reconnectAttempt });
            return;
        }

        this._reconnectAttempt++;
        const delay = Math.min(
            this._reconnectBaseDelayMs * Math.pow(2, this._reconnectAttempt - 1),
            DEFAULT_MAX_RECONNECT_DELAY_MS
        );

        console.log(`RenderClient: reconnecting in ${delay}ms (attempt ${this._reconnectAttempt}/${this._maxReconnectAttempts})`);
        this._emit('statusChange', { connected: false, reconnecting: true, attempt: this._reconnectAttempt });

        this._reconnectTimer = setTimeout(() => {
            this._reconnectTimer = null;
            if (!this._intentionalClose) {
                // _open schedules the next attempt itself when it fails; the rejection is not needed here.
                this._open(false).catch(() => {});
            }
        }, delay);
    }

    /**
     * Close the WebSocket and cancel any pending reconnect timer.
     * No further reconnection will be attempted after calling this.
     */
    disconnect() {
        this._intentionalClose = true;

        if (this._reconnectTimer !== null) {
            clearTimeout(this._reconnectTimer);
            this._reconnectTimer = null;
        }

        if (this._ws) {
            this._ws.close();
            this._ws = null;
        }

        console.log('RenderClient: disconnected');
    }

    // ============================================================================
    // Message Handling
    // ============================================================================

    /**
     * Handle an incoming WebSocket message event.
     * Binary frames are emitted as 'binaryFrame'; text frames are parsed as JSON
     * and emitted as 'serverMessage'.
     *
     * @param {MessageEvent} event
     */
    _handleMessage(event) {
        if (event.data instanceof ArrayBuffer) {
            this._emit('binaryFrame', event.data);
            return;
        }

        if (event.data instanceof Blob) {
            event.data.arrayBuffer().then((buffer) => {
                this._emit('binaryFrame', buffer);
            }).catch((err) => {
                console.error('RenderClient: failed to convert Blob to ArrayBuffer:', err);
            });
            return;
        }

        // Text message — parse as JSON
        try {
            const msg = JSON.parse(event.data);
            this._emit('serverMessage', msg);
        } catch (err) {
            console.error('RenderClient: failed to parse server message:', event.data, err);
        }
    }

    // ============================================================================
    // Sending Messages
    // ============================================================================

    /**
     * Send a JSON message over the WebSocket.
     * Logs a warning and returns false if the socket is not open.
     *
     * @param {object} payload
     * @returns {boolean} true if the message was sent
     */
    _sendJson(payload) {
        if (!this._ws || this._ws.readyState !== WebSocket.OPEN) {
            console.warn('RenderClient: cannot send — WebSocket is not open');
            return false;
        }
        this._ws.send(JSON.stringify(payload));
        return true;
    }

    /**
     * Send a REGISTER_CLIENT message to the server.
     *
     * @param {string} clientId - Unique identifier for this client session
     * @param {object} viewport - Viewport parameters
     * @param {object} viewport.eye         - { x, y, z }
     * @param {object} viewport.lookAt      - { x, y, z }
     * @param {object} viewport.up          - { x, y, z }
     * @param {number} viewport.fovY        - Vertical field of view in radians
     * @param {number} viewport.aspectRatio - Aspect ratio (width / height)
     * @param {number} viewport.nearPlane   - Near clipping plane distance
     * @param {number} viewport.farPlane    - Far clipping plane distance
     * @returns {boolean} true if the message was sent
     */
    sendRegisterClient(clientId, viewport) {
        return this._sendJson({
            type: 'REGISTER_CLIENT',
            clientId,
            viewport
        });
    }

    /**
     * Send an UPDATE_VIEWPORT message to the server.
     * If maxUpdatesPerSecond is configured, calls that arrive too quickly are
     * silently dropped.
     *
     * @param {object} viewport - Same shape as in sendRegisterClient
     * @returns {boolean} true if the message was sent (false if throttled or not open)
     */
    sendUpdateViewport(viewport) {
        if (this._maxUpdatesPerSecond !== null) {
            const minIntervalMs = 1000 / this._maxUpdatesPerSecond;
            const now = performance.now();
            if (now - this._lastViewportSendTime < minIntervalMs) {
                return false;
            }
            this._lastViewportSendTime = now;
        }

        return this._sendJson({
            type: 'UPDATE_VIEWPORT',
            viewport
        });
    }
}
