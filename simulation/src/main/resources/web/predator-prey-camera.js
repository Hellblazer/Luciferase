/**
 * The predator/prey demo from inside: a camera among the animals. The page tells the server where its camera is and gets
 * only the animals near it (/ws/camera, predator-prey-camera-stream.js), which fade out before the edge of that reach.
 * predator-prey-grid.js is the other view, of the whole world.
 */

import * as THREE from 'three';
import { OrbitControls } from 'three/addons/controls/OrbitControls.js';
import { createCameraLink } from './predator-prey-camera-link.js';
import { cameraMessage, createCameraReader } from './predator-prey-camera-stream.js';
import { createFlight, createFollower, createReporter, pick } from './predator-prey-camera-control.js';
import { BODIES } from './predator-prey-grid-bodies.js';
import { createEntityMotion } from './predator-prey-grid-motion.js';
import { createSpeciesMeshes } from './predator-prey-grid-species.js';
import { createBodySizeControl, drawSpecies, projectedPixels, readBodySize } from './predator-prey-grid-view.js';

const BACKGROUND = 0x0a0a1e;
// A body's scale against the world's edge, before the body-size control: the same as in the view of the whole world.
const ENTITY_WORLD_FRACTION = 0.01;
const FLY_SPEED = 60, FAST = 3;         // world units a second, and what Shift makes of it
const NOTICE_MS = 5000;
const MARK_SPACING = 50;                // world units between the specks that show the camera's own movement

const element = (id) => document.getElementById(id);

// ============================================================================
// Scene
// ============================================================================

const renderer = new THREE.WebGLRenderer({ antialias: true });
renderer.setSize(window.innerWidth, window.innerHeight);
renderer.setPixelRatio(Math.min(window.devicePixelRatio, 2));
renderer.setClearColor(BACKGROUND);
element('canvas-container').appendChild(renderer.domElement);

const scene = new THREE.Scene();
scene.fog = new THREE.Fog(BACKGROUND, 100, 190);
const camera = new THREE.PerspectiveCamera(60, window.innerWidth / window.innerHeight, 1, 1000);
const controls = new OrbitControls(camera, renderer.domElement);
controls.enableDamping = true;
controls.dampingFactor = 0.08;

scene.add(new THREE.AmbientLight(0xffffff, 0.35));
scene.add(new THREE.HemisphereLight(0xe4f2ff, 0x1c1e26, 1.3));
const sun = new THREE.DirectionalLight(0xfff1dc, 2.0);
sun.position.set(200, 400, 200);
scene.add(sun);

let worldSize = 0;
let reach = 0;

const markMaterial = new THREE.PointsMaterial({ color: 0x5b6b8c, size: 1.2 });
const marks = new THREE.Points(new THREE.BufferGeometry(), markMaterial);
marks.frustumCulled = false;
scene.add(marks);
let marksAround = '';

// Specks at fixed places in the world, those around the camera: with nothing else near, they show that it moves.
function updateMarks() {
    const cell = [camera.position.x, camera.position.y, camera.position.z].map((v) => Math.round(v / MARK_SPACING));
    if (cell.join() === marksAround) {
        return;
    }
    marksAround = cell.join();
    const most = Math.ceil(reach / MARK_SPACING);
    const positions = [];
    const inside = (v) => v >= 0 && v <= worldSize;
    for (let i = -most; i <= most; i++) {
        for (let j = -most; j <= most; j++) {
            for (let k = -most; k <= most; k++) {
                const x = (cell[0] + i) * MARK_SPACING, y = (cell[1] + j) * MARK_SPACING, z = (cell[2] + k) * MARK_SPACING;
                if (inside(x) && inside(y) && inside(z)) {
                    positions.push(x, y, z);
                }
            }
        }
    }
    marks.geometry.dispose();
    marks.geometry = new THREE.BufferGeometry();
    marks.geometry.setAttribute('position', new THREE.Float32BufferAttribute(positions, 3));
}

function lookAt(x, y, z) {
    controls.target.set(x, y, z);
    camera.position.set(x, y + 0.1 * reach, z + 0.4 * reach);
    controls.update();
}

const lookAtMiddle = () => lookAt(worldSize / 2, worldSize / 2, worldSize / 2);

// Where the address says (?at=x,y,z), or in the middle of the world.
function placeCamera() {
    const at = (new URLSearchParams(window.location.search).get('at') ?? '').split(',').map(Number);
    if (at.length === 3 && at.every((v) => v >= 0 && v <= worldSize)) {
        lookAt(...at);
    } else {
        lookAtMiddle();
    }
}

// The world the server has, and how far it lets a camera see. The camera is placed only when there is a new world.
function applyWelcome(welcome) {
    reach = welcome.reach;
    // All has faded before the edge of the reach, so nothing is seen to appear or vanish there.
    scene.fog.near = 0.6 * reach;
    scene.fog.far = 0.95 * reach;
    camera.far = 1.1 * reach;
    camera.updateProjectionMatrix();
    controls.minDistance = 5;
    controls.maxDistance = 0.5 * reach;
    if (welcome.worldSize === worldSize) {
        return;
    }
    worldSize = welcome.worldSize;
    const edges = new THREE.LineSegments(new THREE.EdgesGeometry(new THREE.BoxGeometry(worldSize, worldSize, worldSize)),
                                         new THREE.LineBasicMaterial({ color: 0x4a90d9 }));
    edges.position.setScalar(worldSize / 2);
    const floor = new THREE.GridHelper(worldSize, 20, 0x444466, 0x333355);
    floor.position.set(worldSize / 2, 0, worldSize / 2);
    scene.remove(...scene.children.filter((child) => child.userData.world));
    for (const object of [edges, floor]) {
        object.userData.world = true;
        scene.add(object);
    }
    placeCamera();
}

// ============================================================================
// Animals
// ============================================================================

const motion = createEntityMotion({ typeOf: (entity) => (entity.type in BODIES) ? entity.type : 'DEFAULT' });
const { species: allSpecies, grow } = createSpeciesMeshes(scene);

const BODY_SIZE_KEY = 'ppgrid.bodySize';        // shared with the view of the whole world
let storedBodySize = null;
try {
    storedBodySize = window.localStorage.getItem(BODY_SIZE_KEY);
} catch (error) {
    console.warn('The body size is not remembered here:', error);
}
const bodySize = createBodySizeControl({
    slider: element('body-size'),
    label: element('body-size-value'),
    initial: readBodySize(new URLSearchParams(window.location.search).get('bodySize'), storedBodySize),
    remember: (size) => {
        try {
            window.localStorage.setItem(BODY_SIZE_KEY, String(size));
        } catch (error) {
            // Kept for this visit only.
        }
    }
});
const bodyScale = () => ENTITY_WORLD_FRACTION * worldSize * bodySize.size();

const view = { pixels: 0 };

function drawAnimals(now) {
    const scale = bodyScale();
    const distance = camera.position.distanceTo(controls.target);
    for (const species of allSpecies) {
        view.pixels = projectedPixels(species.length * scale, distance, camera.fov, window.innerHeight);
        drawSpecies(species, motion, now, scale, grow, view);
    }
}

// ============================================================================
// Connection
// ============================================================================

let received = 0;               // bytes since the panel was last brought up to date
const reporter = createReporter();

// The ticket stands behind the # of the address, so that no web server gets to see it with the page's address.
const ticket = new URLSearchParams(window.location.hash.slice(1)).get('ticket');
// A new link in the same tab changes nothing but that part, and does not load the page by itself.
window.addEventListener('hashchange', () => window.location.reload());

const LOST = {
    full: 'Full, trying again',
    address: 'Too many cameras from your address, trying again',
    ticket: 'This link is not valid, or no longer'
};

const link = createCameraLink({
    home: `${window.location.protocol === 'https:' ? 'wss:' : 'ws:'}//${window.location.host}`,
    createReader: createCameraReader,
    open: (address, { onMessage, onClose }) => {
        const socket = ticket === null ? new WebSocket(`${address}/ws/camera`)
                                       : new WebSocket(`${address}/ws/camera`, ['luciferase.ticket', ticket]);
        socket.binaryType = 'arraybuffer';
        socket.onmessage = ({ data }) => {
            received += data.byteLength;
            onMessage(data);
        };
        socket.onclose = ({ reason }) => onClose(reason);
        return socket;
    },
    onWelcome: (welcome) => {
        applyWelcome(welcome);
        reporter.reset();
        element('status-text').textContent = 'Connected';
    },
    onUpdate: (message, now) => {
        motion.frame(message.entities, now, message.tick);
        element('stat-prey').textContent = motion.count('PREY');
        element('stat-predators').textContent = motion.count('PREDATOR');
        element('stat-crowded').hidden = !message.crowded;
    },
    onLost: (reason) => {
        element('status-text').textContent = LOST[reason] ?? 'Disconnected';
    }
});

// ============================================================================
// Getting about
// ============================================================================

let noticeTimer = null;

function showNotice(text) {
    element('notice').textContent = text;
    element('notice').hidden = false;
    clearTimeout(noticeTimer);
    noticeTimer = setTimeout(() => { element('notice').hidden = true; }, NOTICE_MS);
}

const flight = createFlight();
let fast = false;
const follower = createFollower({
    positionOf: (id) => motion.position(id),
    onLost: () => showNotice('The animal you followed is gone.')
});

const forward = new THREE.Vector3(), right = new THREE.Vector3();

function moveBy({ x, y, z }) {
    camera.position.set(camera.position.x + x, camera.position.y + y, camera.position.z + z);
    controls.target.set(controls.target.x + x, controls.target.y + y, controls.target.z + z);
}

// Flies or follows, and keeps what the camera looks at inside the world.
function moveCamera(elapsedMs) {
    camera.getWorldDirection(forward);
    right.crossVectors(forward, camera.up).normalize();
    const velocity = flight.velocity(forward, right, FLY_SPEED * (fast ? FAST : 1));
    if (velocity !== null) {
        follower.stop();
        const seconds = elapsedMs / 1000;
        moveBy({ x: velocity.x * seconds, y: velocity.y * seconds, z: velocity.z * seconds });
    }
    const step = follower.step(controls.target, elapsedMs);
    if (step !== null) {
        moveBy(step);
    }
    const target = controls.target;
    const back = (v) => Math.min(worldSize, Math.max(0, v)) - v;
    moveBy({ x: back(target.x), y: back(target.y), z: back(target.z) });
}

document.addEventListener('keydown', (event) => {
    fast = event.shiftKey;
    if (event.ctrlKey || event.metaKey || event.altKey || event.target === element('body-size')) {
        return;
    }
    if (flight.press(event.key)) {
        event.preventDefault();
    }
});
document.addEventListener('keyup', (event) => {
    fast = event.shiftKey;
    flight.release(event.key);
});
window.addEventListener('blur', () => flight.releaseAll());

const ahead = element('btn-ahead');
ahead.addEventListener('pointerdown', () => flight.press('w'));
for (const end of ['pointerup', 'pointerleave', 'pointercancel']) {
    ahead.addEventListener(end, () => flight.release('w'));
}
ahead.addEventListener('contextmenu', (event) => event.preventDefault());

element('btn-reset').addEventListener('click', () => {
    follower.stop();
    lookAtMiddle();
});
element('btn-world').addEventListener('click', () => {
    window.location.href = 'predator-prey-grid.html';
});

// A click is a press that did not become a drag.
const raycaster = new THREE.Raycaster();
let pressed = null;
renderer.domElement.addEventListener('pointerdown', (event) => {
    pressed = event.isPrimary && event.button === 0 ? { x: event.clientX, y: event.clientY } : null;
});
renderer.domElement.addEventListener('pointerup', (event) => {
    if (pressed === null || Math.hypot(event.clientX - pressed.x, event.clientY - pressed.y) > 5) {
        return;
    }
    raycaster.setFromCamera(new THREE.Vector2(2 * event.clientX / window.innerWidth - 1,
                                              1 - 2 * event.clientY / window.innerHeight), camera);
    const id = pick(raycaster.ray.origin, raycaster.ray.direction, motion.shown, bodyScale());
    if (id !== null) {
        follower.follow(id);
        showNotice('Following. Fly on with the keys to stop.');
    }
});

window.addEventListener('resize', () => {
    camera.aspect = window.innerWidth / window.innerHeight;
    camera.updateProjectionMatrix();
    renderer.setSize(window.innerWidth, window.innerHeight);
});

// ============================================================================
// Frames
// ============================================================================

const PANEL_MS = 1000;
let lastTime = performance.now();
let panelAt = lastTime;
let frames = 0;

function animate() {
    requestAnimationFrame(animate);
    const now = performance.now();
    link.check(now);
    const elapsed = Math.min(now - lastTime, 100);
    lastTime = now;
    if (worldSize > 0) {
        drawAnimals(now);
        moveCamera(elapsed);
        controls.update();
        updateMarks();
        if (reporter.due(camera.position, now)) {
            link.tell(cameraMessage(camera.position.x, camera.position.y, camera.position.z));
        }
    }
    renderer.render(scene, camera);

    frames++;
    if (now - panelAt >= PANEL_MS) {
        element('stat-fps').textContent = Math.round(frames * 1000 / (now - panelAt));
        element('stat-rate').textContent = `${Math.round(received * 8 / (now - panelAt))} kbit/s`;
        frames = 0;
        received = 0;
        panelAt = now;
    }
}

link.start(performance.now());
animate();
