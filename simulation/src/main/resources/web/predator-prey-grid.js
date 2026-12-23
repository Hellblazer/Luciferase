/**
 * Grand Vision Demo - Pack Hunting Predator-Prey Grid Visualization
 *
 * Connects to MultiBubbleVisualizationServer and renders 2000 entities
 * across 24 tetrahedral bubbles in a 4×4×4 grid using Three.js.
 * Features fish-like prey and shark-like predators with velocity-based orientation.
 */

import * as THREE from 'three';
import { OrbitControls } from 'three/addons/controls/OrbitControls.js';
import { boxesById, createEntityBoxes, createStatusPoller, statusPanels } from './predator-prey-grid-boxes.js';
import { createEntityMotion } from './predator-prey-grid-motion.js';
import { BODIES, createBody, createSwimPatch } from './predator-prey-grid-bodies.js';
import { BODY_SIZE, RESET_VIEW, clampBodySize, drawSpecies, outlinesDue, projectedPixels, readBodySize,
         shortfallText } from './predator-prey-grid-view.js';

// ============================================================================
// Constants
// ============================================================================

// Instances each species' mesh holds to begin with. It grows with the number of entities the server sends, up to
// HARD_MAX_PER_TYPE (predator-prey-grid-view.js); above that the panel says how many are drawn.
const INITIAL_CAPACITY = 2500;
const ENTITY_SIZE = 2.0;
// Entities are drawn at a fixed size against the world edge, so they look the same size at every world
// size. The bodies are built in model units (predator-prey-grid-bodies.js) and each instance is scaled by entityScale.
const ENTITY_WORLD_FRACTION = 0.02;
let entityScale = 1;
// The simulation world is [0,worldSize]^3 in raw Tetree coordinates. The server sends worldSize in every
// bubble message (PredatorPreyGridSimulation.Config.worldSize); it is 0 here until the first one arrives,
// and the world box, grid, camera and fog are sized by applyWorldSize() then.
let worldSize = 0;


// The leaves (the partition's cells) are drawn faintly so the entity boxes, which are what the ghost rule reads,
// stand out against them. The outline breathes by LEAF_PULSE around these.
const LEAF_LINE_OPACITY = 0.22;
const LEAF_GLOW_OPACITY = 0.08;
const LEAF_PULSE = 0.05;

// ============================================================================
// Scene Setup
// ============================================================================

const container = document.getElementById('canvas-container');

const renderer = new THREE.WebGLRenderer({ antialias: true });
renderer.setSize(window.innerWidth, window.innerHeight);
renderer.setPixelRatio(Math.min(window.devicePixelRatio, 2));
renderer.setClearColor(0x0a0a1e);
container.appendChild(renderer.domElement);

const scene = new THREE.Scene();
scene.fog = new THREE.FogExp2(0x0a0a1e, 0.0015);

const camera = new THREE.PerspectiveCamera(
    60,
    window.innerWidth / window.innerHeight,
    1,
    2000
);
// The camera is placed by resetCamera() once the world size is known: the world's centre is at
// (worldSize/2, worldSize/2, worldSize/2).

const controls = new OrbitControls(camera, renderer.domElement);
controls.enableDamping = true;
controls.dampingFactor = 0.05;
controls.update();

function resetCamera() {
    if (worldSize <= 0) {
        return;
    }
    camera.position.fromArray(RESET_VIEW.position).multiplyScalar(worldSize);
    controls.target.fromArray(RESET_VIEW.target).multiplyScalar(worldSize);
    controls.update();
}

// ============================================================================
// Lighting
// ============================================================================

// Light from above and a darker floor shade the bodies by which way they face; the key light from above and in front
// gives them form and a neutral fill from behind and below picks out their edges. Only the entities are lit materials.
const ambientLight = new THREE.AmbientLight(0xffffff, 0.35);
scene.add(ambientLight);

const hemisphereLight = new THREE.HemisphereLight(0xe4f2ff, 0x1c1e26, 1.3);
scene.add(hemisphereLight);

const directionalLight = new THREE.DirectionalLight(0xfff1dc, 2.0);
directionalLight.position.set(200, 400, 200);
scene.add(directionalLight);

const directionalLight2 = new THREE.DirectionalLight(0xe6e8ea, 0.8);
directionalLight2.position.set(-300, -120, -200);
scene.add(directionalLight2);

// ============================================================================
// Visual Aids
// ============================================================================

let gridHelper = null;
let worldLine = null;

// Builds the floor grid and the world box for a world of edge `size`, and scales the fog, the clip planes
// and the orbit limits to it. The camera is moved only when the size changes.
function applyWorldSize(size) {
    if (!(size > 0) || size === worldSize) {
        return;
    }
    worldSize = size;

    for (const old of [gridHelper, worldLine]) {
        if (old) {
            scene.remove(old);
            old.geometry.dispose();
            old.material.dispose();
        }
    }

    gridHelper = new THREE.GridHelper(worldSize, 20, 0x444444, 0x222222);
    gridHelper.position.set(worldSize / 2, 0, worldSize / 2);
    scene.add(gridHelper);

    // World bounds
    const worldGeometry = new THREE.BoxGeometry(worldSize, worldSize, worldSize);
    worldLine = new THREE.LineSegments(
        new THREE.EdgesGeometry(worldGeometry),
        new THREE.LineBasicMaterial({ color: 0x4a90d9, opacity: 0.3, transparent: true })
    );
    worldGeometry.dispose();
    worldLine.position.set(worldSize / 2, worldSize / 2, worldSize / 2);
    scene.add(worldLine);

    entityScale = ENTITY_WORLD_FRACTION * worldSize / ENTITY_SIZE;

    // All in proportion to the world, so the view is the same at every world size.
    scene.fog.density = 0.15 / worldSize;
    camera.near = worldSize / 100;
    camera.far = 20 * worldSize;
    camera.updateProjectionMatrix();
    controls.minDistance = 0.3 * worldSize;
    controls.maxDistance = 4 * worldSize;
    resetCamera();
}

// ============================================================================
// Entity Rendering (one instanced draw call per species)
// ============================================================================

// Where each entity is, which way it faces and how its body moves (predator-prey-grid-motion.js). An entity of a type
// with no body is drawn as DEFAULT.
const entityMotion = createEntityMotion({
    typeOf: (entity) => (entity.type in BODIES) ? entity.type : 'DEFAULT'
});

// A species' instanced mesh. Its two bodies and the swimming vertex shader come from predator-prey-grid-bodies.js; the
// motion module writes the instance matrices and the per-instance (phase, amplitude, bend) straight into the buffers.
const patchSwim = createSwimPatch((error) => console.warn('The bodies are drawn without swimming:', error));

function createGeometry(body) {
    const geometry = new THREE.BufferGeometry();
    geometry.setAttribute('position', new THREE.BufferAttribute(body.positions, 3));
    geometry.setAttribute('normal', new THREE.BufferAttribute(body.normals, 3));
    geometry.setAttribute('color', new THREE.BufferAttribute(body.colors, 3));
    geometry.setIndex(new THREE.BufferAttribute(body.indices, 1));
    return geometry;
}

// Gives a species an instanced mesh with room for `capacity` entities, in place of the one it has, if any.
function buildMesh(species, capacity) {
    if (species.mesh) {
        scene.remove(species.mesh);
        species.mesh.dispose();                    // frees the instance matrices
        species.geometries.high.dispose();         // and the old per-instance swim buffer
        species.geometries.low.dispose();
    }
    const swim = new THREE.InstancedBufferAttribute(new Float32Array(3 * capacity), 3);
    swim.setUsage(THREE.DynamicDrawUsage);
    species.geometries.high.setAttribute('aSwim', swim);
    species.geometries.low.setAttribute('aSwim', swim);

    const mesh = new THREE.InstancedMesh(species.geometries.high, species.material, capacity);
    mesh.instanceMatrix.setUsage(THREE.DynamicDrawUsage);
    mesh.count = 0;
    mesh.frustumCulled = false;    // the bounding sphere Three keeps would be that of the first matrices it saw
    scene.add(mesh);

    species.mesh = mesh;
    species.swim = swim;
    species.capacity = capacity;
}

function createSpecies(type) {
    const body = createBody(type);
    const material = new THREE.MeshStandardMaterial({
        vertexColors: true,
        metalness: 0.15,
        roughness: 0.42,
        side: THREE.DoubleSide     // so that a fin is lit from either side
    });
    const wave = BODIES[type].wave;
    material.onBeforeCompile = (shader) => {
        patchSwim(shader, {
            uBody: { value: new THREE.Vector2(body.nose, body.length) },
            uWave: { value: new THREE.Vector3(wave.number, wave.head, wave.power) }
        });
    };
    const species = {
        type, material, length: body.length, mesh: null, swim: null, capacity: 0, low: false, total: 0,
        geometries: { high: createGeometry(body), low: createGeometry(createBody(type, 'low')) }
    };
    buildMesh(species, INITIAL_CAPACITY);
    return species;
}

const entitySpecies = Object.keys(BODIES).map(createSpecies);

// ============================================================================
// Bubble Boundaries
// ============================================================================

const bubbleBoundaries = [];
const bubbleSpheres = [];
const bubbleSphereLabels = [];
let bubbleBoundariesVisible = true;
let bubbleSpheresVisible = false; // Start hidden, user can toggle with 'S' key

function createBubbleBoundary(bubble) {
    // If we have RDGCS bounding box (8 vertices), render the actual simulation volume
    if (bubble.vertices && bubble.vertices.length === 8) {
        return createBoxBoundary(bubble.vertices, bubble.tetType || 0);
    }

    // If we have tetrahedral vertices (4), render the spatial index tetrahedron
    if (bubble.vertices && bubble.vertices.length === 4) {
        return createTetrahedronBoundary(bubble.vertices, bubble.tetType || 0);
    }

    // Fallback to generic AABB if no vertices provided
    const min = bubble.min;
    const max = bubble.max;

    const width = max.x - min.x;
    const height = max.y - min.y;
    const depth = max.z - min.z;

    const geometry = new THREE.BoxGeometry(width, height, depth);
    const edges = new THREE.EdgesGeometry(geometry);

    // Create bright, highly visible lines
    const line = new THREE.LineSegments(
        edges,
        new THREE.LineBasicMaterial({
            color: 0x00ffff,  // Bright cyan
            opacity: LEAF_LINE_OPACITY,
            transparent: true,
            linewidth: 4       // Thicker lines
        })
    );

    // Add strong glow layer
    const glowLine = new THREE.LineSegments(
        edges.clone(),
        new THREE.LineBasicMaterial({
            color: 0x00ff00,   // Bright green glow
            opacity: LEAF_GLOW_OPACITY,
            transparent: true,
            linewidth: 8,      // Thick glow
            depthWrite: false
        })
    );

    // Group both layers together
    const group = new THREE.Group();
    group.add(line);
    group.add(glowLine);

    group.position.set(
        min.x + width / 2,
        min.y + height / 2,
        min.z + depth / 2
    );

    // Store animation data (higher base opacity)
    group.userData = {
        phase: Math.random() * Math.PI * 2,
        baseOpacity: LEAF_LINE_OPACITY,
        glowBaseOpacity: LEAF_GLOW_OPACITY
    };

    scene.add(group);
    return group;
}

/**
 * Create bounding box wireframe from 8 RDGCS box corners.
 * This represents the actual simulation volume where entities live.
 *
 * Vertex ordering:
 * 0: (minX, minY, minZ)  4: (minX, minY, maxZ)
 * 1: (maxX, minY, minZ)  5: (maxX, minY, maxZ)
 * 2: (maxX, maxY, minZ)  6: (maxX, maxY, maxZ)
 * 3: (minX, maxY, minZ)  7: (minX, maxY, maxZ)
 */
function createBoxBoundary(vertices, tetType) {
    // Create box geometry from 8 vertices
    const v0 = new THREE.Vector3(vertices[0].x, vertices[0].y, vertices[0].z);
    const v1 = new THREE.Vector3(vertices[1].x, vertices[1].y, vertices[1].z);
    const v2 = new THREE.Vector3(vertices[2].x, vertices[2].y, vertices[2].z);
    const v3 = new THREE.Vector3(vertices[3].x, vertices[3].y, vertices[3].z);
    const v4 = new THREE.Vector3(vertices[4].x, vertices[4].y, vertices[4].z);
    const v5 = new THREE.Vector3(vertices[5].x, vertices[5].y, vertices[5].z);
    const v6 = new THREE.Vector3(vertices[6].x, vertices[6].y, vertices[6].z);
    const v7 = new THREE.Vector3(vertices[7].x, vertices[7].y, vertices[7].z);

    // Color palette for tetrahedral types (S0-S5)
    const typeColors = [
        0xFF0000,  // S0: Red
        0x00FF00,  // S1: Green
        0x0000FF,  // S2: Blue
        0xFFFF00,  // S3: Yellow
        0xFF00FF,  // S4: Magenta
        0x00FFFF   // S5: Cyan
    ];
    const color = typeColors[tetType % 6] || 0xFFFFFF;

    console.log(`Creating RDGCS box type ${tetType}: min=(${v0.x.toFixed(1)},${v0.y.toFixed(1)},${v0.z.toFixed(1)}) max=(${v6.x.toFixed(1)},${v6.y.toFixed(1)},${v6.z.toFixed(1)}) color=0x${color.toString(16)}`);

    // Create 12 edges for box wireframe
    // Bottom face (4 edges)
    // Top face (4 edges)
    // Vertical edges (4 edges)
    const edgePoints = [
        // Bottom face (minZ)
        v0, v1,  // 0-1
        v1, v2,  // 1-2
        v2, v3,  // 2-3
        v3, v0,  // 3-0
        // Top face (maxZ)
        v4, v5,  // 4-5
        v5, v6,  // 5-6
        v6, v7,  // 6-7
        v7, v4,  // 7-4
        // Vertical edges
        v0, v4,  // 0-4
        v1, v5,  // 1-5
        v2, v6,  // 2-6
        v3, v7   // 3-7
    ];

    const edgeGeometry = new THREE.BufferGeometry().setFromPoints(edgePoints);

    // Create bright, highly visible lines with type-based color
    const line = new THREE.LineSegments(
        edgeGeometry,
        new THREE.LineBasicMaterial({
            color: color,      // Type-specific color
            opacity: LEAF_LINE_OPACITY,
            transparent: true,
            linewidth: 4       // Thicker lines
        })
    );

    // Add strong glow layer
    const glowLine = new THREE.LineSegments(
        edgeGeometry.clone(),
        new THREE.LineBasicMaterial({
            color: color,      // Same color as main line
            opacity: LEAF_GLOW_OPACITY,
            transparent: true,
            linewidth: 8,      // Thick glow
            depthWrite: false
        })
    );

    // Group both layers
    const group = new THREE.Group();
    group.add(line);
    group.add(glowLine);

    // Store animation data
    group.userData = {
        phase: Math.random() * Math.PI * 2,
        baseOpacity: LEAF_LINE_OPACITY,
        glowBaseOpacity: LEAF_GLOW_OPACITY
    };

    scene.add(group);
    return group;
}

function createTetrahedronBoundary(vertices, tetType) {
    // Create tetrahedron geometry from 4 vertices
    const v0 = new THREE.Vector3(vertices[0].x, vertices[0].y, vertices[0].z);
    const v1 = new THREE.Vector3(vertices[1].x, vertices[1].y, vertices[1].z);
    const v2 = new THREE.Vector3(vertices[2].x, vertices[2].y, vertices[2].z);
    const v3 = new THREE.Vector3(vertices[3].x, vertices[3].y, vertices[3].z);

    // Color palette for tetrahedral types (S0-S5)
    const typeColors = [
        0xFF0000,  // S0: Red
        0x00FF00,  // S1: Green
        0x0000FF,  // S2: Blue
        0xFFFF00,  // S3: Yellow
        0xFF00FF,  // S4: Magenta
        0x00FFFF   // S5: Cyan
    ];
    const color = typeColors[tetType % 6] || 0xFFFFFF;


    // Create edges: v0-v1, v0-v2, v0-v3, v1-v2, v1-v3, v2-v3
    const edgePoints = [
        v0, v1,  // Edge 0-1
        v0, v2,  // Edge 0-2
        v0, v3,  // Edge 0-3
        v1, v2,  // Edge 1-2
        v1, v3,  // Edge 1-3
        v2, v3   // Edge 2-3
    ];

    const edgeGeometry = new THREE.BufferGeometry().setFromPoints(edgePoints);

    // Create bright, highly visible lines with type-based color
    const line = new THREE.LineSegments(
        edgeGeometry,
        new THREE.LineBasicMaterial({
            color: color,      // Type-specific color
            opacity: LEAF_LINE_OPACITY,
            transparent: true,
            linewidth: 4       // Thicker lines
        })
    );

    // Add strong glow layer (slightly lighter version of main color)
    const glowLine = new THREE.LineSegments(
        edgeGeometry.clone(),
        new THREE.LineBasicMaterial({
            color: color,      // Same color as main line
            opacity: LEAF_GLOW_OPACITY,
            transparent: true,
            linewidth: 8,      // Thick glow
            depthWrite: false
        })
    );

    // Group both layers
    const group = new THREE.Group();
    group.add(line);
    group.add(glowLine);

    // Store animation data (higher base opacity)
    group.userData = {
        phase: Math.random() * Math.PI * 2,
        baseOpacity: LEAF_LINE_OPACITY,
        glowBaseOpacity: LEAF_GLOW_OPACITY
    };

    scene.add(group);
    return group;
}

/**
 * Create a translucent sphere inscribed in the tetrahedral simulation volume.
 */
function createTextSprite(message, color = 'rgba(255, 255, 255, 1.0)') {
    const canvas = document.createElement('canvas');
    const context = canvas.getContext('2d');
    canvas.width = 256;
    canvas.height = 128;

    context.font = 'Bold 80px Arial';
    context.fillStyle = color;
    context.textAlign = 'center';
    context.textBaseline = 'middle';
    context.fillText(message, canvas.width / 2, canvas.height / 2);

    const texture = new THREE.CanvasTexture(canvas);
    const material = new THREE.SpriteMaterial({ map: texture });
    const sprite = new THREE.Sprite(material);
    sprite.scale.set(10, 5, 1);
    return sprite;
}

function createBubbleSphere(bubble, index) {
    if (!bubble.sphere) {
        return null;
    }

    const center = bubble.sphere.center;
    const radius = bubble.sphere.radius;
    const tetType = bubble.tetType || 0;

    // Color based on tetType (matching tetrahedron colors)
    const typeColors = [
        0xFF0000,  // S0: Red
        0x00FF00,  // S1: Green
        0x0000FF,  // S2: Blue
        0xFFFF00,  // S3: Yellow
        0xFF00FF,  // S4: Magenta
        0x00FFFF   // S5: Cyan
    ];
    const color = typeColors[tetType % 6] || 0xFFFFFF;

    const geometry = new THREE.SphereGeometry(radius, 16, 16);
    const material = new THREE.MeshBasicMaterial({
        color: color,
        transparent: true,
        opacity: 0.15,
        side: THREE.DoubleSide,
        depthWrite: false
    });

    const sphere = new THREE.Mesh(geometry, material);
    sphere.position.set(center.x, center.y, center.z);
    sphere.visible = bubbleSpheresVisible;

    scene.add(sphere);

    // Add text label
    const label = createTextSprite(index.toString());
    label.position.set(center.x, center.y, center.z);
    label.visible = bubbleSpheresVisible;
    scene.add(label);
    bubbleSphereLabels.push(label);

    return sphere;
}

/**
 * Remove an object from the scene and free its GPU resources: geometry, material and the material's
 * texture (the label sprites carry a canvas texture). This runs on every split and collapse; without
 * it each topology change leaks the geometry, materials and textures of every outline on the page.
 */
function disposeAndRemove(object) {
    scene.remove(object);
    object.traverse(node => {
        if (node.geometry) {
            node.geometry.dispose();
        }
        const materials = Array.isArray(node.material) ? node.material : (node.material ? [node.material] : []);
        materials.forEach(material => {
            if (material.map) {
                material.map.dispose();
            }
            material.dispose();
        });
    });
}

function updateBubbleBoundaries(bubbles) {
    // Remove old boundaries, spheres, and labels
    bubbleBoundaries.forEach(disposeAndRemove);
    bubbleBoundaries.length = 0;
    bubbleSpheres.forEach(disposeAndRemove);
    bubbleSpheres.length = 0;
    bubbleSphereLabels.forEach(disposeAndRemove);
    bubbleSphereLabels.length = 0;
    bubbleBoundaryMap.clear();

    // Create new boundaries and spheres with labels
    bubbles.forEach((bubble, index) => {
        const boundary = createBubbleBoundary(bubble);
        bubbleBoundaries.push(boundary);
        bubbleBoundaryMap.set(bubble.id, boundary); // Store mapping for state updates

        const sphere = createBubbleSphere(bubble, index);
        if (sphere) {
            bubbleSpheres.push(sphere);
        }
    });

    console.log(`Updated ${bubbles.length} bubble boundaries and ${bubbleSpheres.length} inscribed spheres with labels`);
}

// ============================================================================
// WebSocket Connection
// ============================================================================

const wsProtocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
const wsHost = window.location.host;

let entityWs = null;
let bubbleWs = null;
let topologyWs = null;
let reconnectAttempts = 0;
const MAX_RECONNECT_ATTEMPTS = 5;

// Density metrics tracking
let densityMetrics = new Map();
let bubbleBoundaryMap = new Map(); // Maps bubble ID to boundary object

// Detach the handlers of the old sockets before closing them, so closing does not start another
// reconnect and the old sockets cannot deliver events (and double the split/collapse counters).
function closeSockets() {
    [entityWs, bubbleWs, topologyWs].forEach(ws => {
        if (ws) {
            ws.onopen = ws.onmessage = ws.onclose = ws.onerror = null;
            ws.close();
        }
    });
    entityWs = bubbleWs = topologyWs = null;
}

function connectWebSockets() {
    closeSockets();

    // Entity stream
    entityWs = new WebSocket(`${wsProtocol}//${wsHost}/ws/entities`);

    entityWs.onopen = () => {
        console.log('Entity WebSocket connected');
        updateStatus(true);
        reconnectAttempts = 0;
    };

    entityWs.onmessage = (event) => {
        const data = JSON.parse(event.data);
        if (data.entities) {
            updateEntities(data.entities, data.tick, data.entityBoxes);
        }
    };

    entityWs.onclose = () => {
        console.log('Entity WebSocket disconnected');
        entityMotion.dropAttached();  // or the next rendered frame would draw the queued boxes again
        entityBoxes.clear();          // the boxes would otherwise stay on screen, frozen
        updateStatus(false);
        attemptReconnect();
    };

    entityWs.onerror = (error) => {
        console.error('Entity WebSocket error:', error);
    };

    // Bubble boundaries stream
    bubbleWs = new WebSocket(`${wsProtocol}//${wsHost}/ws/bubbles`);

    bubbleWs.onopen = () => {
        console.log('Bubble WebSocket connected');
    };

    bubbleWs.onmessage = (event) => {
        const data = JSON.parse(event.data);
        applyWorldSize(data.worldSize);
        if (data.bubbles) {
            newestBubbles = data.bubbles;  // put up by drawEntities, when the display gets there
        }
    };

    bubbleWs.onerror = (error) => {
        console.error('Bubble WebSocket error:', error);
    };

    // Topology events stream
    topologyWs = new WebSocket(`${wsProtocol}//${wsHost}/ws/topology`);

    topologyWs.onopen = () => {
        console.log('Topology WebSocket connected');
        fetchDensityMetrics(); // Fetch initial density data
    };

    topologyWs.onmessage = (event) => {
        const data = JSON.parse(event.data);
        handleTopologyEvent(data);
    };

    topologyWs.onerror = (error) => {
        console.error('Topology WebSocket error:', error);
    };
}

function attemptReconnect() {
    if (reconnectAttempts < MAX_RECONNECT_ATTEMPTS) {
        reconnectAttempts++;
        const delay = Math.min(1000 * Math.pow(2, reconnectAttempts), 10000);
        console.log(`Reconnecting in ${delay}ms (attempt ${reconnectAttempts}/${MAX_RECONNECT_ATTEMPTS})`);
        setTimeout(connectWebSockets, delay);
    } else {
        console.error('Max reconnection attempts reached');
        updateStatus(false);
    }
}

// ============================================================================
// Topology Events & Density Metrics
// ============================================================================

function fetchDensityOnce() {
    fetch(`${window.location.protocol}//${window.location.host}/api/density`)
        .then(response => response.json())
        .then(data => {
            if (data.density) {
                updateDensityPanel(data.density);
            }
        })
        .catch(error => {
            console.error('Failed to fetch density metrics:', error);
        });
}

// One poll timer for the page, however often this is called (it used to add a timer per call).
let densityPollTimer = null;
let densityRefreshTimer = null;

function fetchDensityMetrics() {
    fetchDensityOnce();
    if (densityPollTimer === null) {
        densityPollTimer = setInterval(fetchDensityOnce, 5000);
    }
}

// Density-state events arrive in bursts after a split; coalesce them into one fetch.
function scheduleDensityRefresh() {
    if (densityRefreshTimer !== null) {
        return;
    }
    densityRefreshTimer = setTimeout(() => {
        densityRefreshTimer = null;
        fetchDensityOnce();
    }, 300);
}

let splitCount = 0;
let collapseCount = 0;
let topologyAnimations = 0;      // split/collapse animations in flight
let pendingBubbleUpdate = null;  // outlines that came due while animating
let newestBubbles = null;        // the last /ws/bubbles list received
let shownBubbles = null;         // the one the outlines show

function applyBubbleUpdate(bubbles) {
    updateBubbleBoundaries(bubbles);
    document.getElementById('stat-bubbles').textContent = bubbles.length;
    scheduleDensityRefresh();
}

function showBubbles(bubbles) {
    if (topologyAnimations > 0) {
        // Keep the old outlines on screen until the split/collapse animation has played.
        pendingBubbleUpdate = bubbles;
    } else {
        applyBubbleUpdate(bubbles);
    }
}

function handleTopologyEvent(event) {
    switch (event.eventType) {
        case 'split':
            console.log(`Split: Bubble ${event.sourceBubbleId} -> [${(event.childBubbleIds || []).join(', ')}] (${event.entitiesMoved} entities, success=${event.success})`);
            if (event.success) {
                splitCount++;
                document.getElementById('stat-splits').textContent = splitCount;
            }
            animateSplit(event.sourceBubbleId, event.childBubbleIds, event.entitiesMoved);
            break;
        case 'collapse':
            console.log(`Collapse: [${(event.childBubbleIds || []).join(', ')}] -> Bubble ${event.parentBubbleId} (${event.entitiesMoved} entities, success=${event.success})`);
            if (event.success) {
                collapseCount++;
                document.getElementById('stat-collapses').textContent = collapseCount;
            }
            animateCollapse(event.parentBubbleId, event.childBubbleIds, event.entitiesMoved);
            break;
        case 'merge':
            console.log(`Merge: Bubble ${event.sourceBubbleId} -> ${event.targetBubbleId} (${event.entitiesMoved} entities)`);
            animateMerge(event.sourceBubbleId, event.targetBubbleId, event.entitiesMoved);
            break;
        case 'move':
            console.log(`Move: Bubble ${event.bubbleId} relocated`);
            animateMove(event.bubbleId, event.oldPosition, event.newPosition);
            break;
        case 'density_state_change':
            // Update density metrics (coalesced: a split reports one change per child)
            scheduleDensityRefresh();
            break;
        case 'consensus_vote':
            console.log(`Consensus vote: ${event.vote} on proposal ${event.proposalId} (${event.quorum}/${event.needed})`);
            break;
    }
}

/**
 * Flash the outline groups of the given bubbles in one colour and fade the flash out, then call onDone.
 * A bubble outline is a THREE.Group of line objects, so the colour is set on each child material.
 * The end of the animation is a timer, not a frame callback: frame callbacks stop in a hidden tab, and
 * a stalled animation would hold back the next outline update.
 */
function flashBoundaries(ids, colorHex, durationMs, onDone) {
    const boundaries = (ids || []).map(id => bubbleBoundaryMap.get(id)).filter(b => b);
    const saved = [];
    boundaries.forEach(boundary => boundary.traverse(child => {
        if (child.material && child.material.color) {
            saved.push({ material: child.material, color: child.material.color.getHex(), opacity: child.material.opacity });
        }
    }));

    topologyAnimations++;
    const startTime = performance.now();
    let finished = false;

    function frame() {
        if (finished) {
            return;
        }
        const progress = Math.min((performance.now() - startTime) / durationMs, 1.0);
        saved.forEach(entry => {
            entry.material.color.setHex(colorHex);
            entry.material.opacity = 1.0 - progress * 0.5;
        });
        if (progress < 1.0) {
            requestAnimationFrame(frame);
        }
    }

    setTimeout(() => {
        finished = true;
        saved.forEach(entry => {
            entry.material.color.setHex(entry.color);
            entry.material.opacity = entry.opacity;
        });
        topologyAnimations--;
        if (onDone) {
            onDone();
        }
        if (topologyAnimations === 0 && pendingBubbleUpdate) {
            const bubbles = pendingBubbleUpdate;
            pendingBubbleUpdate = null;
            applyBubbleUpdate(bubbles);
        }
    }, durationMs);
    frame();
    return boundaries.length;
}

/** Split: the source outline flashes white; the 8 child outlines replace it when the flash ends. */
function animateSplit(sourceBubbleId, childBubbleIds, entitiesMoved) {
    if (flashBoundaries([sourceBubbleId], 0xffffff, 600) === 0) {
        console.warn(`Source bubble ${sourceBubbleId} not found for split animation`);
    }
}

/** Collapse: the 8 child outlines flash orange; the parent outline replaces them when the flash ends. */
function animateCollapse(parentBubbleId, childBubbleIds, entitiesMoved) {
    if (flashBoundaries(childBubbleIds, 0xff9f1c, 600) === 0) {
        console.warn(`Child bubbles of collapse into ${parentBubbleId} not found for collapse animation`);
    }
}

/** Merge (two-bubble): both outlines flash. The demo does not send these; kept for other servers. */
function animateMerge(sourceBubbleId, targetBubbleId, entitiesMoved) {
    if (flashBoundaries([sourceBubbleId, targetBubbleId], 0x8b5cf6, 500) === 0) {
        console.warn(`Bubbles ${sourceBubbleId} or ${targetBubbleId} not found for merge animation`);
    }
}

/** Move: the outline flashes briefly. */
function animateMove(bubbleId, oldPosition, newPosition) {
    if (flashBoundaries([bubbleId], 0x60a5fa, 300) === 0) {
        console.warn(`Bubble ${bubbleId} not found for move animation`);
    }
}

function updateDensityPanel(metrics) {
    const container = document.getElementById('density-bubbles');
    container.innerHTML = '';

    metrics.forEach(bubble => {
        const stateClass = bubble.state.toLowerCase().replace('_', '-');
        const densityPercent = Math.min(bubble.densityRatio * 100, 100);

        const bubbleDiv = document.createElement('div');
        bubbleDiv.className = `bubble-density ${stateClass}`;
        bubbleDiv.innerHTML = `
            <div class="bubble-id">Bubble ${bubble.bubbleId.substring(0, 8)}</div>
            <div class="density-stats">
                <span class="density-state ${stateClass}">${bubble.state.replace(/_/g, ' ')}</span>
                <span class="density-count">${bubble.entityCount} entities</span>
            </div>
            <div class="density-bar-container">
                <div class="density-bar" style="width: ${densityPercent}%"></div>
            </div>
        `;

        container.appendChild(bubbleDiv);

        // Store metrics for bubble visual updates
        densityMetrics.set(bubble.bubbleId, bubble);

        // Update bubble boundary color based on density state
        updateBubbleBoundaryColor(bubble.bubbleId, bubble.state);
    });
}

function updateBubbleBoundaryColor(bubbleId, densityState) {
    const boundary = bubbleBoundaryMap.get(bubbleId);
    if (!boundary) return;

    // Color mapping for density states
    const stateColors = {
        'NORMAL': 0x34d399,           // Green
        'APPROACHING_SPLIT': 0xfbbf24, // Yellow
        'NEEDS_SPLIT': 0xef4444,       // Red (pulsing)
        'AT_CAP': 0xf97316,            // Orange: over the split threshold but refined as far as the demo allows
        'APPROACHING_MERGE': 0x60a5fa, // Blue
        'NEEDS_MERGE': 0x8b5cf6        // Purple (pulsing)
    };

    const color = stateColors[densityState] || 0x34d399;

    // Update all line materials in the boundary group
    boundary.traverse((child) => {
        if (child.material && child.material.color) {
            child.material.color.setHex(color);

            // Add pulsing animation for critical states
            if (densityState === 'NEEDS_SPLIT' || densityState === 'NEEDS_MERGE') {
                child.userData.pulsePhase = child.userData.pulsePhase || 0;
                child.userData.isPulsing = true;
            } else {
                child.userData.isPulsing = false;
                child.material.opacity = child.userData.baseOpacity || LEAF_LINE_OPACITY;
            }
        }
    });
}

// ============================================================================
// Entity Updates
// ============================================================================

// The body-size control: a factor on the size above. The address's ?bodySize= wins, then what was chosen last time.
const BODY_SIZE_KEY = 'ppgrid.bodySize';
let storedBodySize = null;
try {
    storedBodySize = window.localStorage.getItem(BODY_SIZE_KEY);
} catch (error) {
    console.warn('The body size is not remembered here:', error);
}
let bodySize = readBodySize(new URLSearchParams(window.location.search).get('bodySize'), storedBodySize);

function showBodySize() {
    document.getElementById('body-size-value').textContent = `${bodySize.toFixed(2)}x`;
}

const bodySizeSlider = document.getElementById('body-size');
bodySizeSlider.min = BODY_SIZE.min;
bodySizeSlider.max = BODY_SIZE.max;
bodySizeSlider.step = BODY_SIZE.step;
bodySizeSlider.value = bodySize;
showBodySize();
bodySizeSlider.addEventListener('input', () => {
    bodySize = clampBodySize(bodySizeSlider.value);
    showBodySize();
    try {
        window.localStorage.setItem(BODY_SIZE_KEY, String(bodySize));
    } catch (error) {
        // Kept for this visit only.
    }
    const address = new URL(window.location.href);
    if (address.searchParams.has('bodySize')) {
        address.searchParams.set('bodySize', String(bodySize));
        window.history.replaceState(null, '', address);
    }
});

// The same object every frame: what drawSpecies needs to know about the view.
const view = { pixels: 0 };
let streamSilent = false;
let shownShortfall = '';

// Every entity as it is at `now`, and the boxes of the same instant. This runs every rendered frame, also between server
// frames, because the bodies swim.
function drawEntities(now) {
    const scale = entityScale * bodySize;
    const distance = camera.position.distanceTo(controls.target);
    for (let i = 0; i < entitySpecies.length; i++) {
        const species = entitySpecies[i];
        view.pixels = projectedPixels(species.length * scale, distance, camera.fov, window.innerHeight);
        drawSpecies(species, entityMotion, now, scale, buildMesh, view);
    }
    const carried = entityMotion.attached();
    if (carried) {
        entityBoxes.draw(carried.from?.boxes ?? null, carried.to?.boxes ?? null, carried.a);
    }

    const silent = entityMotion.silent(now);
    const bubbles = outlinesDue(carried, newestBubbles, silent);
    if (bubbles && bubbles !== shownBubbles) {
        shownBubbles = bubbles;
        showBubbles(bubbles);
    }
    if (silent !== streamSilent) {
        streamSilent = silent;
        updateStatus(!silent && entityWs !== null && entityWs.readyState === WebSocket.OPEN);
    }
    const shortfall = shortfallText(entitySpecies);
    if (shortfall !== shownShortfall) {
        shownShortfall = shortfall;
        const row = document.getElementById('stat-shortfall');
        row.textContent = shortfall;
        row.hidden = shortfall === '';
    }
}

function updateEntities(entities, tick, leafBoxes) {
    entityMotion.frame(entities, performance.now(), tick, { boxes: boxesById(leafBoxes), bubbles: newestBubbles });

    // Update stats
    const preyCount = entityMotion.count('PREY');
    const predatorCount = entityMotion.count('PREDATOR');
    const totalCount = preyCount + predatorCount + entityMotion.count('DEFAULT');

    document.getElementById('stat-total').textContent = totalCount;
    document.getElementById('stat-prey').textContent = preyCount;
    document.getElementById('stat-predators').textContent = predatorCount;
}

// ============================================================================
// Entity boxes and reach (RDR-024)
// ============================================================================

// The logic (what is drawn, the reach toggle, what is cleared, the status poll) is in predator-prey-grid-boxes.js, which a
// test runs under GraalJS; the code here gives it Three.js, the DOM, `fetch` and the timers.
const unitBoxEdges = new THREE.EdgesGeometry(new THREE.BoxGeometry(1, 1, 1));

const entityBoxes = createEntityBoxes({
    // The checkbox is the one source of the default (unchecked in the HTML, autocomplete off), so the script cannot disagree with it.
    toggle: document.getElementById('toggle-reach'),
    worldSize: () => worldSize,
    createLines: (material) => new THREE.LineSegments(unitBoxEdges, new THREE.LineBasicMaterial(material)),
    show: (lines) => scene.add(lines),
    hide: (lines) => {
        scene.remove(lines);
        lines.material.dispose();  // the geometry is shared and stays
    }
});

// The demo's counters (GET /api/status), polled once a second: the leaves' ghosts and refused splits, and the
// run's refusals. The poller (predator-prey-grid-boxes.js) builds the rows with statusRows() and hands them to render below;
// a failed poll leaves the last rows as they were.
const STATUS_POLL_MS = 1000;
// A request that never answers is aborted after this long, so a poll is not stuck for good and polling goes on. It is
// longer than the poll interval: a slow answer is still taken, a missing one is given up on.
const STATUS_FETCH_TIMEOUT_MS = 5000;

// Replaces what a container of the panel holds with one row for each [label, text].
function showRows(container, rows) {
    container.innerHTML = '';
    rows.forEach(([label, text]) => {
        const row = document.createElement('div');
        row.className = 'stat-row';
        const name = document.createElement('span');
        name.className = 'stat-label';
        name.textContent = label;
        const value = document.createElement('span');
        value.className = 'stat-value';
        value.textContent = text;
        row.appendChild(name);
        row.appendChild(value);
        container.appendChild(row);
    });
}

const statusPoller = createStatusPoller({
    // fetch is called as a call: handed over by value it loses its window and throws "Illegal invocation".
    fetchFn: (url, options) => fetch(url, options),
    url: `${window.location.protocol}//${window.location.host}/api/status`,
    render: (rows) => {
        const { beside, below } = statusPanels(rows);
        showRows(document.getElementById('predation-rows'), beside);
        showRows(document.getElementById('status-rows'), below);
    },
    warn: (error) => console.warn('Status poll failed (logged once until it recovers):', error),
    createAbortController: () => new AbortController(),
    setTimer: (callback, ms) => setTimeout(callback, ms),
    clearTimer: (timer) => clearTimeout(timer),
    timeoutMs: STATUS_FETCH_TIMEOUT_MS
});
setInterval(statusPoller.poll, STATUS_POLL_MS);

// ============================================================================
// UI Controls
// ============================================================================

// A message on the page. alert() would stop the page's scripts while it is open, and the stream's frames would queue up.
const NOTICE_MS = 8000;
let noticeTimer = null;

function showNotice(message) {
    const notice = document.getElementById('notice');
    notice.textContent = message;
    notice.hidden = false;
    clearTimeout(noticeTimer);
    noticeTimer = setTimeout(() => { notice.hidden = true; }, NOTICE_MS);
}

function updateStatus(connected) {
    const dot = document.getElementById('status-dot');
    const text = document.getElementById('status-text');

    if (connected) {
        dot.classList.add('connected');
        text.textContent = 'Connected';
    } else {
        dot.classList.remove('connected');
        text.textContent = 'Disconnected';
    }
}

document.getElementById('btn-reset-camera').addEventListener('click', () => {
    resetCamera();
});

document.getElementById('btn-toggle-bubbles').addEventListener('click', () => {
    bubbleBoundariesVisible = !bubbleBoundariesVisible;
    bubbleBoundaries.forEach(boundary => {
        boundary.visible = bubbleBoundariesVisible;
    });
});

document.getElementById('btn-toggle-grid').addEventListener('click', () => {
    if (!gridHelper) {
        return; // no bubble message yet, so no world to draw
    }
    gridHelper.visible = !gridHelper.visible;
    worldLine.visible = !worldLine.visible;
});

// ============================================================================
// Video Recording
// ============================================================================

let mediaRecorder = null;
let recordedChunks = [];
let recordingStartTime = 0;
let recordingTimerInterval = null;

let windowMediaRecorder = null;
let windowRecordedChunks = [];
let windowRecordingStartTime = 0;
let windowRecordingTimerInterval = null;

document.getElementById('btn-record').addEventListener('click', () => {
    try {
        // Capture canvas stream at 60fps
        const stream = renderer.domElement.captureStream(60);

        // Create MediaRecorder with high quality settings
        const options = {
            mimeType: 'video/webm;codecs=vp9',
            videoBitsPerSecond: 8000000 // 8 Mbps for high quality
        };

        // Fallback to vp8 if vp9 not supported
        if (!MediaRecorder.isTypeSupported(options.mimeType)) {
            options.mimeType = 'video/webm;codecs=vp8';
        }

        mediaRecorder = new MediaRecorder(stream, options);
        recordedChunks = [];

        mediaRecorder.ondataavailable = (event) => {
            if (event.data.size > 0) {
                recordedChunks.push(event.data);
            }
        };

        mediaRecorder.onstop = () => {
            // Create blob and download
            const blob = new Blob(recordedChunks, { type: 'video/webm' });
            const url = URL.createObjectURL(blob);
            const a = document.createElement('a');
            a.href = url;
            a.download = `luciferase-s0s5-forest-${Date.now()}.webm`;
            a.click();
            URL.revokeObjectURL(url);

            console.log('Recording saved:', a.download);
        };

        // Start recording
        mediaRecorder.start(100); // Collect data every 100ms
        recordingStartTime = Date.now();

        // Update UI
        document.getElementById('btn-record').style.display = 'none';
        document.getElementById('btn-stop-record').style.display = 'inline-block';
        document.getElementById('recording-status').style.display = 'block';

        // Start timer
        recordingTimerInterval = setInterval(() => {
            const elapsed = Math.floor((Date.now() - recordingStartTime) / 1000);
            const minutes = Math.floor(elapsed / 60).toString().padStart(2, '0');
            const seconds = (elapsed % 60).toString().padStart(2, '0');
            document.getElementById('recording-time').textContent = `${minutes}:${seconds}`;
        }, 1000);

        console.log('Recording started');

    } catch (err) {
        console.error('Failed to start recording:', err);
        showNotice('Failed to start recording. Check console for details.');
    }
});

document.getElementById('btn-stop-record').addEventListener('click', () => {
    if (mediaRecorder && mediaRecorder.state !== 'inactive') {
        mediaRecorder.stop();

        // Stop all tracks
        mediaRecorder.stream.getTracks().forEach(track => track.stop());

        // Clear timer
        if (recordingTimerInterval) {
            clearInterval(recordingTimerInterval);
            recordingTimerInterval = null;
        }

        // Update UI
        document.getElementById('btn-record').style.display = 'inline-block';
        document.getElementById('btn-stop-record').style.display = 'none';
        document.getElementById('recording-status').style.display = 'none';
        document.getElementById('recording-time').textContent = '00:00';

        console.log('Recording stopped');
    }
});

// Full Window Recording (captures entire browser window with UI)
document.getElementById('btn-record-window').addEventListener('click', async () => {
    try {
        // Request screen/window capture
        const displayStream = await navigator.mediaDevices.getDisplayMedia({
            video: {
                cursor: 'always',
                displaySurface: 'window'
            },
            audio: false
        });

        // Create MediaRecorder with high quality settings
        const options = {
            mimeType: 'video/webm;codecs=vp9',
            videoBitsPerSecond: 10000000 // 10 Mbps for full window
        };

        // Fallback to vp8 if vp9 not supported
        if (!MediaRecorder.isTypeSupported(options.mimeType)) {
            options.mimeType = 'video/webm;codecs=vp8';
        }

        windowMediaRecorder = new MediaRecorder(displayStream, options);
        windowRecordedChunks = [];

        windowMediaRecorder.ondataavailable = (event) => {
            if (event.data.size > 0) {
                windowRecordedChunks.push(event.data);
            }
        };

        windowMediaRecorder.onstop = () => {
            // Create blob and download
            const blob = new Blob(windowRecordedChunks, { type: 'video/webm' });
            const url = URL.createObjectURL(blob);
            const a = document.createElement('a');
            a.href = url;
            a.download = `luciferase-s0s5-fullwindow-${Date.now()}.webm`;
            a.click();
            URL.revokeObjectURL(url);

            console.log('Window recording saved:', a.download);
        };

        // Handle user stopping the share (via browser UI)
        displayStream.getVideoTracks()[0].addEventListener('ended', () => {
            document.getElementById('btn-stop-record-window').click();
        });

        // Start recording
        windowMediaRecorder.start(100);
        windowRecordingStartTime = Date.now();

        // Update UI
        document.getElementById('btn-record-window').style.display = 'none';
        document.getElementById('btn-stop-record-window').style.display = 'inline-block';
        document.getElementById('recording-status').style.display = 'block';

        // Start timer
        windowRecordingTimerInterval = setInterval(() => {
            const elapsed = Math.floor((Date.now() - windowRecordingStartTime) / 1000);
            const minutes = Math.floor(elapsed / 60).toString().padStart(2, '0');
            const seconds = (elapsed % 60).toString().padStart(2, '0');
            document.getElementById('recording-time').textContent = `${minutes}:${seconds}`;
        }, 1000);

        console.log('Window recording started');

    } catch (err) {
        console.error('Failed to start window recording:', err);
        if (err.name === 'NotAllowedError') {
            showNotice('Screen capture permission denied. Please allow screen sharing to record the window.');
        } else {
            showNotice('Failed to start window recording. Check console for details.');
        }
    }
});

document.getElementById('btn-stop-record-window').addEventListener('click', () => {
    if (windowMediaRecorder && windowMediaRecorder.state !== 'inactive') {
        windowMediaRecorder.stop();

        // Stop all tracks
        windowMediaRecorder.stream.getTracks().forEach(track => track.stop());

        // Clear timer
        if (windowRecordingTimerInterval) {
            clearInterval(windowRecordingTimerInterval);
            windowRecordingTimerInterval = null;
        }

        // Update UI
        document.getElementById('btn-record-window').style.display = 'inline-block';
        document.getElementById('btn-stop-record-window').style.display = 'none';
        document.getElementById('recording-status').style.display = 'none';
        document.getElementById('recording-time').textContent = '00:00';

        console.log('Window recording stopped');
    }
});

// ============================================================================
// Animation Loop
// ============================================================================

let lastTime = performance.now();
let frameCount = 0;
let fpsUpdateTime = performance.now();

function animate() {
    requestAnimationFrame(animate);

    const currentTime = performance.now();
    const deltaTime = currentTime - lastTime;
    lastTime = currentTime;

    // Update FPS counter
    frameCount++;
    if (currentTime - fpsUpdateTime >= 1000) {
        const fps = Math.round(frameCount * 1000 / (currentTime - fpsUpdateTime));
        document.getElementById('stat-fps').textContent = fps;
        frameCount = 0;
        fpsUpdateTime = currentTime;
    }

    drawEntities(currentTime);

    // Animate bubble boundaries with subtle pulsing glow
    const time = currentTime * 0.001; // Convert to seconds
    bubbleBoundaries.forEach(boundary => {
        if (boundary.userData && boundary.visible) {
            const phase = boundary.userData.phase;

            // Apply density state pulsing animation
            boundary.traverse((child) => {
                if (child.userData && child.userData.isPulsing && child.material) {
                    // Faster, more prominent pulsing for critical states
                    child.userData.pulsePhase = (child.userData.pulsePhase || 0) + deltaTime * 0.003;
                    const pulse = 0.5 + Math.sin(child.userData.pulsePhase * Math.PI * 2) * 0.4;
                    child.material.opacity = (child.userData.baseOpacity || LEAF_LINE_OPACITY) * (0.6 + pulse * 0.4);
                }
            });
            const pulse = Math.sin(time * 0.5 + phase) * 0.5 + 0.5; // 0.0 to 1.0

            // Pulse the opacity for breathing effect
            const line = boundary.children[0];
            const glowLine = boundary.children[1];

            if (line && line.material) {
                line.material.opacity = boundary.userData.baseOpacity + pulse * LEAF_PULSE;
            }
            if (glowLine && glowLine.material) {
                glowLine.material.opacity = boundary.userData.glowBaseOpacity + pulse * LEAF_PULSE;
            }
        }
    });

    controls.update();
    renderer.render(scene, camera);
}

// ============================================================================
// Window Resize
// ============================================================================

window.addEventListener('resize', () => {
    camera.aspect = window.innerWidth / window.innerHeight;
    camera.updateProjectionMatrix();
    renderer.setSize(window.innerWidth, window.innerHeight);
});

// ============================================================================
// Keyboard Controls
// ============================================================================

document.addEventListener('keydown', (event) => {
    if (event.key === 's' || event.key === 'S') {
        // Toggle sphere visibility
        bubbleSpheresVisible = !bubbleSpheresVisible;
        bubbleSpheres.forEach(sphere => {
            sphere.visible = bubbleSpheresVisible;
        });
        bubbleSphereLabels.forEach(label => {
            label.visible = bubbleSpheresVisible;
        });
        console.log(`Bubble spheres ${bubbleSpheresVisible ? 'shown' : 'hidden'} (press 'S' to toggle, showing ${bubbleSpheres.length} spheres with labels)`);
    } else if (event.key === 'b' || event.key === 'B') {
        // Toggle boundary visibility
        bubbleBoundariesVisible = !bubbleBoundariesVisible;
        bubbleBoundaries.forEach(boundary => {
            boundary.visible = bubbleBoundariesVisible;
        });
        console.log(`Bubble boundaries ${bubbleBoundariesVisible ? 'shown' : 'hidden'} (press 'B' to toggle)`);
    }
});

// ============================================================================
// Initialization
// ============================================================================

console.log('Initializing Grand Vision Demo...');
connectWebSockets();
animate();

// Hide banner after 4 seconds
setTimeout(() => {
    const banner = document.getElementById('vision-banner');
    if (banner) {
        banner.style.display = 'none';
    }
}, 4000);

console.log('Grand Vision Demo initialized');
console.log('Prey: blue fish | Predators: red sharks');
console.log('Camera: Left mouse to rotate, right mouse to pan, scroll to zoom');
console.log('Keyboard: Press \'S\' to toggle inscribed spheres, \'B\' to toggle boundaries');
