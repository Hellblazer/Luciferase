/**
 * Camera set-up for voxel-viewer.html, kept free of imports so it runs, and is tested, without a browser or Three.js
 * (see RenderClientPageTest and ViewerCameraPageTest under GraalJS).
 *
 * The server builds a frustum from eye, lookAt and up, so a viewport with eye == lookAt has no direction and selects
 * no region (the server refuses it with an ERROR). The SceneManager starts at the origin for both, so the page sets a
 * real camera before it registers, and keeps the SceneManager in step when the user orbits.
 */

/** World size used when the page's worldSize parameter is missing or not a positive finite number. */
export const DEFAULT_WORLD_SIZE = 1024;

/**
 * Parse the worldSize URL parameter.
 *
 * @param {string|null|undefined} raw
 * @returns {number} the size, or DEFAULT_WORLD_SIZE when raw is missing, zero, negative, NaN or infinite
 */
export function parseWorldSize(raw) {
    if (raw === null || raw === undefined || raw === '') {
        return DEFAULT_WORLD_SIZE;
    }
    const n = Number(raw);
    return Number.isFinite(n) && n > 0 ? n : DEFAULT_WORLD_SIZE;
}

/**
 * The camera the page starts from: centred on the world, seen from outside it along +z.
 *
 * @param {number} worldSize a positive finite number (use parseWorldSize)
 * @returns {{eye: {x:number,y:number,z:number}, lookAt: {x:number,y:number,z:number}, up: {x:number,y:number,z:number}}}
 */
export function initialCamera(worldSize) {
    const half = worldSize / 2;
    return {
        eye:    { x: half, y: half, z: worldSize * 1.8 },
        lookAt: { x: half, y: half, z: half },
        up:     { x: 0, y: 1, z: 0 }
    };
}

/**
 * Call {@code listener(eye, lookAt, up)} with plain objects whenever the controls report a change.
 *
 * @param {{addEventListener: Function, target: {x:number,y:number,z:number}}} controls OrbitControls or a stand-in
 * @param {{position: {x:number,y:number,z:number}, up: {x:number,y:number,z:number}}} camera
 * @param {Function} listener
 */
export function observeCamera(controls, camera, listener) {
    controls.addEventListener('change', () => {
        const p = camera.position;
        const t = controls.target;
        const u = camera.up;
        listener({ x: p.x, y: p.y, z: p.z }, { x: t.x, y: t.y, z: t.z }, { x: u.x, y: u.y, z: u.z });
    });
}

/**
 * Give the SceneManager and the renderer the same real starting camera, and forward the user's camera moves to the
 * SceneManager (and so to the server).
 *
 * @param {{setCamera: Function}} sceneManager
 * @param {{syncCamera: Function, onCameraChange: Function}} voxelRenderer
 * @param {number} worldSize a positive finite number (use parseWorldSize)
 */
export function wireCamera(sceneManager, voxelRenderer, worldSize) {
    const cam = initialCamera(worldSize);
    sceneManager.setCamera(cam.eye, cam.lookAt, cam.up);
    voxelRenderer.syncCamera(cam.eye, cam.lookAt, cam.up);
    voxelRenderer.onCameraChange((eye, lookAt, up) => sceneManager.setCamera(eye, lookAt, up));
}
