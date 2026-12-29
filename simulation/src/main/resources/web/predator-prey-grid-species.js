/**
 * The species as the pages draw them, one instanced draw call each: predator-prey-grid.js and predator-prey-camera.js.
 */

import * as THREE from 'three';
import { BODIES, createBody, createSwimPatch } from './predator-prey-grid-bodies.js';

// Instances each species' mesh holds to begin with. It grows with the number of entities the server sends, up to
// HARD_MAX_PER_TYPE (predator-prey-grid-view.js); above that the panel says how many are drawn.
const INITIAL_CAPACITY = 2500;

/**
 * A mesh in `scene` for every species, as {species, grow}: `species` as drawSpecies (predator-prey-grid-view.js) wants
 * them, and `grow(species, capacity)`, which gives one a mesh with more room.
 */
export function createSpeciesMeshes(scene) {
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

    return { species: Object.keys(BODIES).map(createSpecies), grow: buildMesh };
}
