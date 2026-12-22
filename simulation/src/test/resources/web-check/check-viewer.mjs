// Checks the browser viewer's two readers of a tree, frame-parser.js and VoxelRenderer._traverseNode, on frames that
// the Java side built from voxels (Luciferase-r8jrw). No npm packages: the viewer's imports of three.js are replaced by
// empty stand-ins, and the two files are loaded from copies in a work directory with their imports pointed at each other.
//
//   node check-viewer.mjs <web directory> <work directory>
//
// The work directory holds <name>.frame (a complete binary frame) and <name>.json (what the Java side expects) for each
// case. The result is one JSON line per case on stdout: { name, problems: [...], ...figures }.
import fs from 'node:fs';
import path from 'node:path';
import { pathToFileURL } from 'node:url';

const [webDir, workDir] = process.argv.slice(2);
if (!webDir || !workDir) {
    console.error('usage: node check-viewer.mjs <web directory> <work directory>');
    process.exit(2);
}

const copies = path.join(workDir, 'viewer-copy');
fs.mkdirSync(copies, { recursive: true });
fs.writeFileSync(path.join(copies, 'three-stand-in.mjs'), 'export {};\nexport class OrbitControls {}\n');
const parserCopy = path.join(copies, 'frame-parser.mjs');
fs.copyFileSync(path.join(webDir, 'frame-parser.js'), parserCopy);
const cameraCopy = path.join(copies, 'viewer-camera.mjs');
fs.copyFileSync(path.join(webDir, 'viewer-camera.js'), cameraCopy);
const rendererSource = fs.readFileSync(path.join(webDir, 'voxel-renderer.js'), 'utf8')
    .replace(/from 'three';/, "from './three-stand-in.mjs';")
    .replace(/from 'three\/addons\/controls\/OrbitControls.js';/, "from './three-stand-in.mjs';")
    .replace(/from '\.\/frame-parser\.js';/, "from './frame-parser.mjs';")
    .replace(/from '\.\/viewer-camera\.js';/, "from './viewer-camera.mjs';");
if (/from '(three|\.\/[a-z-]+\.js)/.test(rendererSource)) {
    throw new Error('voxel-renderer.js has an import this script does not know how to stand in for');
}
fs.writeFileSync(path.join(copies, 'voxel-renderer.mjs'), rendererSource);

const parser = await import(pathToFileURL(parserCopy).href);
const { VoxelRenderer } = await import(pathToFileURL(path.join(copies, 'voxel-renderer.mjs')).href);

// _collectLeafVoxels only reads _maxRenderDepth, so it runs on a stand-in for the instance (the constructor wants a DOM)
const collect = (payload, bounds, format, maxRenderDepth = 24) =>
    VoxelRenderer.prototype._collectLeafVoxels.call({
        _maxRenderDepth: maxRenderDepth,
        _traverseNode: VoxelRenderer.prototype._traverseNode,
    }, payload, bounds, format);

const key = (v) => v.join(',');

for (const file of fs.readdirSync(workDir).filter((f) => f.endsWith('.json')).sort()) {
    const name = file.slice(0, -'.json'.length);
    const expected = JSON.parse(fs.readFileSync(path.join(workDir, file), 'utf8'));
    const frame = fs.readFileSync(path.join(workDir, name + '.frame'));
    const buffer = frame.buffer.slice(frame.byteOffset, frame.byteOffset + frame.byteLength);
    const problems = [];
    const result = { name, format: expected.format, problems };

    const decoded = await parser.decodeFrame(buffer);
    if (decoded === null) {
        problems.push('decodeFrame returned null');
        console.log(JSON.stringify(result));
        continue;
    }
    const { header, payload } = decoded;
    const wanted = expected.format === 'esvo' ? parser.FORMAT_ESVO : parser.FORMAT_ESVT;
    if (header.format !== wanted) problems.push(`frame format ${header.format}, expected ${wanted}`);
    if (payload.nodeCount !== expected.nodes.length || payload.nodes.length !== expected.nodes.length) {
        problems.push(`node count ${payload.nodeCount} (${payload.nodes.length} parsed), expected ${expected.nodes.length}`);
    }
    if (payload.maxDepth !== expected.depth) problems.push(`maxDepth ${payload.maxDepth}, expected ${expected.depth}`);
    if (payload.farPointers.length !== expected.farPointers.length
        || expected.farPointers.some((v, i) => payload.farPointers[i] !== v)) {
        problems.push(`far pointers differ: ${payload.farPointers.length} against ${expected.farPointers.length}`);
    }

    // every node field against the two words the Java node holds
    const esvt = expected.format === 'esvt';
    let wrongNodes = 0;
    for (let i = 0; i < Math.min(payload.nodes.length, expected.nodes.length); i++) {
        const [child, contour] = expected.nodes[i].map((w) => w >>> 0);
        const got = payload.nodes[i];
        const childMask = (child >>> 8) & 0xFF;
        const leafMask = child & 0xFF;
        const ok = got.childDescriptor.childMask === childMask
            && got.childDescriptor.leafMask === leafMask
            && got.childDescriptor.far === ((child >>> 16) & 1)
            && got.childDescriptor.childPtr === ((child >>> 17) & (esvt ? 0x7FFF : 0x3FFF))
            && got.childDescriptor.valid === (esvt ? ((childMask | leafMask) !== 0 ? 1 : 0) : (child >>> 31) & 1)
            && got.contourDescriptor.contourMask === (contour & 0xFF)
            && got.contourDescriptor.contourPtr === ((contour >>> 8) & 0xFFFFFF);
        if (!ok) wrongNodes++;
    }
    result.nodes = payload.nodes.length;
    result.wrongNodes = wrongNodes;
    if (wrongNodes > 0) problems.push(`${wrongNodes} of ${payload.nodes.length} nodes parsed to other fields than the Java node holds`);

    // the viewer's traversal over the cube of the tree, one unit per cell at the deepest level
    const size = 2 ** expected.depth;
    const bounds = { min: [0, 0, 0], max: [size, size, size] };
    const format = esvt ? parser.FORMAT_ESVT : parser.FORMAT_ESVO;
    const boxes = collect(payload, bounds, format);
    result.boxes = boxes.length;
    if (!esvt) {
        // ESVO: the boxes are the voxels, exactly, up to the viewer's cap of voxels per region (65536): a region with more
        // draws that many of them and no cell that is not a voxel
        const cap = 65536;
        const wantedCells = new Set(expected.voxels.map(key));
        const gotCells = new Set();
        let notUnit = 0;
        for (const b of boxes) {
            if (b.max.some((m, a) => m - b.min[a] !== 1)) notUnit++;
            gotCells.add(key(b.min));
        }
        const missing = [...wantedCells].filter((k) => !gotCells.has(k)).length;
        const extra = [...gotCells].filter((k) => !wantedCells.has(k)).length;
        Object.assign(result, { voxels: wantedCells.size, missing, extra, duplicates: boxes.length - gotCells.size, notUnit });
        result.capped = wantedCells.size > cap;
        const expectedBoxes = Math.min(wantedCells.size, cap);
        if (boxes.length !== expectedBoxes) problems.push(`viewer draws ${boxes.length} boxes, expected ${expectedBoxes}`);
        if ((wantedCells.size <= cap && missing > 0) || extra > 0 || notUnit > 0 || boxes.length !== gotCells.size) {
            problems.push(`viewer draws ${gotCells.size} cells of ${boxes.length} boxes for ${wantedCells.size} voxels: `
                          + `${missing} voxels missing, ${extra} cells that are no voxel, ${notUnit} boxes of another size`);
        }
    } else {
        // ESVT: the viewer reads a tetrahedral tree as octants (it draws boxes), so the boxes are checked against the
        // leaves of the tree, which the Java side counted, and against the cube
        result.leaves = expected.leaves;
        const outside = boxes.filter((b) => b.min.some((m) => m < 0) || b.max.some((m) => m > size)).length;
        result.outside = outside;
        if (boxes.length !== expected.leaves) problems.push(`viewer draws ${boxes.length} boxes for ${expected.leaves} leaves`);
        if (outside > 0) problems.push(`${outside} boxes lie outside the cube`);
    }
    console.log(JSON.stringify(result));
}
