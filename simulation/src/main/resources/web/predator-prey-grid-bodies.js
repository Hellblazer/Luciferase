/**
 * The fish and shark bodies of predator-prey-grid.js, and the vertex shader that makes them swim. Both are plain data
 * and text: no import and no Three.js, so the tests run this module under GraalJS.
 * <p>
 * A body points along +Z with +Y up, nose at +length/2 and tail tip at -length/2. Colours are countershaded (dark back,
 * species colour on the flank, pale belly) and given in linear RGB, which is what Three.js reads vertex colours as.
 */

/** Sides of the body's cross-section. */
const SEGMENTS = 12;

// Places along the body, as fractions of its length from the nose, where a cross-section is given.
const STATIONS = [0.04, 0.10, 0.20, 0.32, 0.45, 0.58, 0.70, 0.79, 0.85];
const NOSE = 0, TAIL_END = 0.87;

/**
 * Per species: length in model units; half height and half width of each cross-section and the outline of each fin, all
 * as fractions of the length (a fin point is [place from the nose, height]); how the swimming wave runs.
 */
export const BODIES = {
    PREY: {
        length: 6,
        colours: { back: '#1d4f8f', flank: '#4a90e2', belly: '#e4f1ff' },
        height: [0.050, 0.090, 0.135, 0.160, 0.150, 0.115, 0.068, 0.036, 0.024],
        width: [0.032, 0.056, 0.082, 0.092, 0.083, 0.062, 0.035, 0.017, 0.010],
        fins: [
            [[0.82, 0.028], [1.00, 0.170], [0.91, 0.000]],                          // tail, upper lobe
            [[0.82, 0.028], [0.91, 0.000], [0.82, -0.028]],
            [[0.82, -0.028], [0.91, 0.000], [1.00, -0.170]],                        // tail, lower lobe
            [[0.30, 0.150], [0.50, 0.250], [0.62, 0.095]],                          // dorsal
            [[0.62, -0.090], [0.74, -0.135], [0.75, -0.045]]                        // anal
        ],
        pectoral: { root: [0.25, 0.38], tip: 0.47, span: 0.13, drop: 0.055 },
        eye: { at: 0.11, radius: 0.022 },
        wave: { number: 5.5, head: 0.12, power: 2.0 }
    },
    PREDATOR: {
        length: 12.5,
        colours: { back: '#7d1f16', flank: '#e74c3c', belly: '#ffdcd3' },
        height: [0.028, 0.052, 0.085, 0.108, 0.104, 0.080, 0.048, 0.026, 0.017],
        width: [0.046, 0.080, 0.112, 0.122, 0.106, 0.076, 0.044, 0.025, 0.014],
        fins: [
            [[0.83, 0.020], [1.00, 0.200], [0.91, 0.005]],                          // tail, the long upper lobe
            [[0.83, 0.020], [0.91, 0.005], [0.83, -0.020]],
            [[0.83, -0.020], [0.91, 0.005], [0.95, -0.095]],                        // tail, lower lobe
            [[0.33, 0.100], [0.53, 0.270], [0.52, 0.090]],                          // first dorsal
            [[0.69, 0.052], [0.77, 0.095], [0.77, 0.040]],                          // second dorsal
            [[0.70, -0.045], [0.79, -0.085], [0.78, -0.034]]                        // anal
        ],
        pectoral: { root: [0.27, 0.42], tip: 0.53, span: 0.21, drop: 0.075 },
        eye: { at: 0.10, radius: 0.010 },
        wave: { number: 4.2, head: 0.04, power: 2.8 }
    },
    DEFAULT: {
        length: 5,
        colours: { back: '#14684b', flank: '#34d399', belly: '#dcfff1' },
        height: [0.05, 0.08, 0.12, 0.14, 0.13, 0.10, 0.06, 0.035, 0.022],
        width: [0.05, 0.08, 0.12, 0.14, 0.13, 0.10, 0.06, 0.035, 0.022],
        fins: [[[0.82, 0.02], [1.00, 0.12], [1.00, -0.12]]],
        pectoral: { root: [0.28, 0.40], tip: 0.46, span: 0.09, drop: 0.04 },
        eye: { at: 0.11, radius: 0.016 },
        wave: { number: 5.0, head: 0.1, power: 2.0 }
    }
};

const EYE_COLOUR = '#05070c';

/** '#rrggbb' in sRGB to linear [r, g, b]. */
export function linearRgb(hex) {
    return [1, 3, 5].map((at) => {
        const c = parseInt(hex.substring(at, at + 2), 16) / 255;
        return c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    });
}

const mix = (a, b, t) => [a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t, a[2] + (b[2] - a[2]) * t];

function smoothstep(from, to, value) {
    const t = Math.min(1, Math.max(0, (value - from) / (to - from)));
    return t * t * (3 - 2 * t);
}

/**
 * The mesh of a species (a key of {@link BODIES}): {positions, normals, colors, indices} as typed arrays, plus `length`,
 * `nose` (the z of the nose) and `bodyVertices` (how many of the first vertices are the closed body, before the fins).
 */
export function createBody(type) {
    const body = BODIES[type] ?? BODIES.DEFAULT;
    const L = body.length;
    const positions = [], colors = [], indices = [];
    const back = linearRgb(body.colours.back), flank = linearRgb(body.colours.flank), belly = linearRgb(body.colours.belly);
    const fin = mix(flank, back, 0.45);
    const z = (place) => L * (0.5 - place);

    function vertex(x, y, pz, colour) {
        positions.push(x, y, pz);
        colors.push(colour[0], colour[1], colour[2]);
        return positions.length / 3 - 1;
    }

    // The colour at `up`, from 1 along the back to -1 under the belly.
    const shade = (up) => mix(mix(flank, back, smoothstep(0.1, 0.8, up)), belly, smoothstep(0.0, -0.65, up));

    const nose = vertex(0, 0, z(NOSE), flank);
    const rings = STATIONS.map((place, i) => {
        const ring = [];
        for (let j = 0; j < SEGMENTS; j++) {
            const angle = 2 * Math.PI * j / SEGMENTS;
            ring.push(vertex(L * body.width[i] * Math.sin(angle), L * body.height[i] * Math.cos(angle), z(place),
                             shade(Math.cos(angle))));
        }
        return ring;
    });
    const tail = vertex(0, 0, z(TAIL_END), fin);
    for (let j = 0; j < SEGMENTS; j++) {
        const k = (j + 1) % SEGMENTS;
        indices.push(nose, rings[0][k], rings[0][j]);
        for (let i = 0; i + 1 < rings.length; i++) {
            indices.push(rings[i][j], rings[i][k], rings[i + 1][j], rings[i + 1][j], rings[i][k], rings[i + 1][k]);
        }
        indices.push(tail, rings[rings.length - 1][j], rings[rings.length - 1][k]);
    }
    const bodyVertices = positions.length / 3;

    // Fins are single sheets (the material draws both sides).
    for (const points of body.fins) {
        indices.push(...points.map(([place, height]) => vertex(0, L * height, z(place), fin)));
    }

    // The cross-section at `place`, between the stations either side of it.
    function section(place, values) {
        let i = 1;
        while (i < STATIONS.length - 1 && STATIONS[i] < place) {
            i++;
        }
        const a = (place - STATIONS[i - 1]) / (STATIONS[i] - STATIONS[i - 1]);
        return L * (values[i - 1] + (values[i] - values[i - 1]) * a);
    }

    const { root, tip, span, drop } = body.pectoral;
    for (const side of [1, -1]) {
        const corner = (place) => vertex(side * 0.85 * section(place, body.width), -0.45 * section(place, body.height),
                                         z(place), fin);
        const front = corner(root[0]);
        const end = vertex(side * (section(root[1], body.width) + L * span), -(section(root[1], body.height) * 0.6 + L * drop),
                           z(tip), fin);
        indices.push(front, end, corner(root[1]));
    }

    // Eyes: a low pyramid on each side of the head.
    const dark = linearRgb(EYE_COLOUR);
    const { at, radius } = body.eye;
    const r = L * radius;
    for (const side of [1, -1]) {
        const x = side * section(at, body.width) * 0.96, y = section(at, body.height) * 0.25, pz = z(at);
        const peak = vertex(x + side * r * 0.8, y, pz, dark);
        const rim = [vertex(x, y + r, pz, dark), vertex(x, y, pz - r, dark), vertex(x, y - r, pz, dark), vertex(x, y, pz + r, dark)];
        for (let i = 0; i < 4; i++) {
            const a = rim[i], b = rim[(i + 1) % 4];
            indices.push(peak, side > 0 ? b : a, side > 0 ? a : b);
        }
    }

    return {
        positions: new Float32Array(positions),
        normals: vertexNormals(positions, indices),
        colors: new Float32Array(colors),
        indices: new Uint16Array(indices),
        length: L,
        nose: z(NOSE),
        bodyVertices
    };
}

// Each vertex's normal: the sum of its faces' area-weighted normals, at unit length.
function vertexNormals(p, indices) {
    const normals = new Float32Array(p.length);
    for (let f = 0; f < indices.length; f += 3) {
        const a = 3 * indices[f], b = 3 * indices[f + 1], c = 3 * indices[f + 2];
        const ux = p[b] - p[a], uy = p[b + 1] - p[a + 1], uz = p[b + 2] - p[a + 2];
        const vx = p[c] - p[a], vy = p[c + 1] - p[a + 1], vz = p[c + 2] - p[a + 2];
        const nx = uy * vz - uz * vy, ny = uz * vx - ux * vz, nz = ux * vy - uy * vx;
        for (const at of [a, b, c]) {
            normals[at] += nx;
            normals[at + 1] += ny;
            normals[at + 2] += nz;
        }
    }
    for (let at = 0; at < normals.length; at += 3) {
        const l = Math.hypot(normals[at], normals[at + 1], normals[at + 2]) || 1;
        normals[at] /= l;
        normals[at + 1] /= l;
        normals[at + 2] /= l;
    }
    return normals;
}

// The body bends sideways: a wave that runs from head to tail and grows toward the tail, plus a curve into the turn.
// aSwim is (phase, amplitude, bend), the last two as fractions of the body length; uBody is (nose z, length) and uWave
// is (wave number over the body, share of the amplitude at the head, how fast it grows toward the tail).
const SWIM_DECLARATIONS = `
attribute vec3 aSwim;
uniform vec2 uBody;
uniform vec3 uWave;

// Sideways offset at z, and its slope dx/dz.
vec2 swimAt(float z) {
    float s = clamp((uBody.x - z) / uBody.y, 0.0, 1.2);
    float envelope = uWave.y + (1.0 - uWave.y) * pow(s, uWave.z);
    float envelopeSlope = (1.0 - uWave.y) * uWave.z * pow(max(s, 0.001), uWave.z - 1.0);
    float angle = uWave.x * s - aSwim.x;
    float offset = uBody.y * (aSwim.y * envelope * sin(angle) + aSwim.z * (s - 0.35) * (s - 0.35));
    float slope = aSwim.y * (envelopeSlope * sin(angle) + envelope * uWave.x * cos(angle))
        + 2.0 * aSwim.z * (s - 0.35);
    return vec2(offset, -slope);
}
`;

/**
 * Adds the swimming to a Three.js vertex shader: takes the source that `onBeforeCompile` hands over and returns it with
 * the wave added to the position and the normal turned to match. Throws if a chunk it hooks into is not there, so a
 * Three.js that renames one fails loudly instead of drawing stiff fish.
 */
export function swimShader(source) {
    function after(chunk, code) {
        const hook = `#include <${chunk}>`;
        if (!source.includes(hook)) {
            throw new Error(`the vertex shader has no ${hook}`);
        }
        source = source.replace(hook, `${hook}\n${code}`);
    }
    after('common', SWIM_DECLARATIONS);
    after('beginnormal_vertex', 'objectNormal.z -= swimAt(position.z).y * objectNormal.x;');
    after('begin_vertex', 'transformed.x += swimAt(position.z).x;');
    return source;
}
