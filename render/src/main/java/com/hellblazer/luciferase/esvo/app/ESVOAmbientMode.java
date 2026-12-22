package com.hellblazer.luciferase.esvo.app;

import com.hellblazer.luciferase.esvo.core.*;
import com.hellblazer.luciferase.render.mesh.MeshLoader;
import javafx.scene.shape.MeshView;
import javafx.scene.shape.TriangleMesh;

import javax.vecmath.Vector3f;
import java.util.Locale;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * ESVO Ambient Mode - Compute ambient occlusion for input mesh.
 * 
 * This is the Java port of the runAmbient() function from App.hpp:
 * void runAmbient(const String& inFile, F32 aoRadius, bool flipNormals);
 * 
 * Functionality:
 * - Load mesh from input file (OBJ/STL formats)
 * - Compute ambient occlusion using octree-accelerated ray casting
 * - Generate AO texture maps or vertex attributes
 * - Support for various output formats
 * - Multi-threaded AO computation
 * - Quality settings and sampling parameters
 */
public class ESVOAmbientMode {
    
    private static final int DEFAULT_AO_SAMPLES = 64;
    private static final float DEFAULT_AO_RADIUS = 0.5f;
    private static final int DEFAULT_THREADS = Runtime.getRuntime().availableProcessors();
    
    public static void runAmbient(ESVOCommandLine.Config config) {
        System.out.println("=== ESVO Ambient Mode ===");
        System.out.println("Input file: " + config.inputFile);
        System.out.println("AO radius: " + config.aoRadius);
        System.out.println("Flip normals: " + config.flipNormals);
        System.out.println("Max threads: " + config.maxThreads);
        System.out.println();
        
        try {
            var bake = computeAmbient(config);
            
            System.out.println(skippedMessage(bake.skippedVertices()));
            System.out.println("Ambient occlusion computation completed successfully");
            
        } catch (Exception e) {
            System.err.println("Error during ambient occlusion computation: " + e.getMessage());
            e.printStackTrace();
        }
    }
    
    /** The bake of one mesh: a value per vertex, and how many vertices were not computed (see {@link #bake}). */
    record Bake(float[] values, int skippedVertices) {
    }

    /** The line the command prints: how many vertices got the unoccluded value for want of a normal. */
    static String skippedMessage(int skippedVertices) {
        return skippedVertices == 0
               ? "Skipped vertices: 0"
               : "Skipped vertices: " + skippedVertices + " (a normal of zero length: no hemisphere to sample, so the value is 1.0, unoccluded)";
    }

    /** Runs the whole bake of {@code config.inputFile} and writes the output file. */
    static Bake computeAmbient(ESVOCommandLine.Config config) throws IOException, InterruptedException {
        return new AmbientOcclusionProcessor(config).computeAmbientOcclusion();
    }

    /**
     * The normal of each vertex from the normals an OBJ or STL file states at its face corners, any number of which may
     * name the same one. A vertex whose corners name one normal gets it as written; one whose corners name several gets
     * the mean of their directions. A vertex no face uses, or whose normals cancel, has zero length: the bake skips it.
     * A file of points and normals with no face states one normal for each point, in order.
     *
     * @param faces   for each corner its point index, normal index and texture coordinate index
     * @param normals three numbers for each normal
     */
    static List<Vector3f> vertexNormals(int vertexCount, int[] faces, float[] normals) {
        var named = new ArrayList<java.util.Set<Vector3f>>(vertexCount);
        for (int i = 0; i < vertexCount; i++) {
            named.add(new java.util.LinkedHashSet<>());
        }
        for (int i = 0; i < faces.length; i += 3) {
            named.get(faces[i]).add(normalAt(normals, faces[i + 1]));
        }
        if (faces.length == 0 && normals.length == 3 * vertexCount) {
            for (int i = 0; i < vertexCount; i++) {
                named.get(i).add(normalAt(normals, i));
            }
        }
        var result = new ArrayList<Vector3f>(vertexCount);
        for (var own : named) {
            if (own.size() == 1) {
                result.add(own.iterator().next());
                continue;
            }
            var sum = new Vector3f();
            for (var normal : own) {
                var direction = new Vector3f(normal);
                if (direction.length() > 0) {
                    direction.normalize();
                }
                sum.add(direction);
            }
            if (sum.length() > 0) {
                sum.normalize();
            }
            result.add(sum);
        }
        return result;
    }

    private static Vector3f normalAt(float[] normals, int index) {
        return new Vector3f(normals[3 * index], normals[3 * index + 1], normals[3 * index + 2]);
    }

    /** True for a normal of zero length (no direction, finite): the one a bake skips. A NaN or infinite normal is a fault in the data and is refused. */
    static boolean hasZeroLength(Vector3f normal) {
        float length2 = normal.x * normal.x + normal.y * normal.y + normal.z * normal.z;
        return Float.isFinite(length2) && length2 < 1.0e-12f;
    }

    /**
     * The value of each vertex. A vertex whose normal has zero length has no side to sample: it is skipped, it gets 1.0
     * (unoccluded), the bake goes on, and the result counts it (owner decision of 2026-12-22; before it, the first such
     * vertex failed the bake and no value was written). A normal that is not a number or is infinite is still refused, naming
     * the vertex.
     *
     * @param level the level of the voxels of {@code tree}
     * @throws IllegalStateException when a vertex fails for another reason
     */
    static Bake bake(ESVOTraversal.Tree tree, List<Vector3f> vertices, List<Vector3f> normals, int samples, float radius, int level,
                     int numThreads) throws InterruptedException {
        var skipped = new java.util.concurrent.atomic.AtomicInteger();
        var values = computeInParallel(vertices.size(), numThreads, i -> {
            var normal = normals.get(i);
            if (hasZeroLength(normal)) {
                skipped.incrementAndGet();
                return 1.0f;
            }
            try {
                return aoValue(tree, vertices.get(i), normal, samples, radius, level);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("vertex " + i + " at " + vertices.get(i) + ": " + e.getMessage(), e);
            }
        });
        return new Bake(values, skipped.get());
    }

    /**
     * The level of the voxels the AO octree is built from.
     *
     * @throws IllegalArgumentException when {@code numLevels} is less than 1: there is no tree of no level, and the
     *                                  negative level that {@code numLevels - 1} gives is no grid
     */
    static int aoLevel(int numLevels) {
        if (numLevels <= 0) {
            throw new IllegalArgumentException("the number of levels must be at least 1, but it is " + numLevels);
        }
        return Math.min(numLevels - 1, 3);
    }

    /**
     * The AO tree of the voxels, at {@code level}, that contain {@code points} (octree space [0,1]), built by
     * {@link OctreeBuilder} and read by {@link ESVOTraversal} in the one layout; empty when there are no points.
     */
    static ESVOTraversal.Tree buildTree(List<Vector3f> points, int level) {
        int resolution = 1 << level;
        var voxels = new java.util.LinkedHashSet<com.hellblazer.luciferase.geometry.Point3i>();
        for (var point : points) {
            int x = Math.max(0, Math.min(resolution - 1, (int) (point.x * resolution)));
            int y = Math.max(0, Math.min(resolution - 1, (int) (point.y * resolution)));
            int z = Math.max(0, Math.min(resolution - 1, (int) (point.z * resolution)));
            voxels.add(new com.hellblazer.luciferase.geometry.Point3i(x, y, z));
        }
        try (var builder = new OctreeBuilder(level)) {
            return ESVOTraversal.Tree.of(builder.buildFromVoxels(new ArrayList<>(voxels), level));
        }
    }

    /**
     * The ambient occlusion at {@code vertex}: 1 minus the share of {@code samples} cosine-weighted rays in the
     * hemisphere of {@code normal} that meet a voxel of {@code tree} within {@code radius} of the vertex (1 is fully lit,
     * 0 fully occluded).
     *
     * <p>The tree holds the voxel the vertex itself is in, so a ray that starts at the vertex hits that voxel at t = 0 (the
     * mode computed 0 everywhere before Luciferase-r8jrw, when every such hit counted). The rule below ignores that voxel,
     * and each ray covers the distances from 0 to {@code radius}.
     *
     * <p>The surface the vertex is on is voxels too, and a ray that leaves at a low angle starts inside the layer of
     * them around the vertex, or meets a neighbour in it, whatever lies above. What a hit is judged by is the voxel that was
     * hit, not its distance from the vertex: a hit is ignored, and the ray goes on from where it leaves that voxel, when the
     * plane through the vertex, perpendicular to {@code normal}, passes through the voxel (the distance from the voxel's
     * centre to the plane is at most the voxel's half-extent along {@code normal}, {@code voxel / 2 * (|nx| + |ny| + |nz|)},
     * plus 1% of a voxel for the rounding of a flat surface that lies on a voxel boundary). The vertex's own voxel always
     * qualifies, since the vertex is in it, and so does every voxel of a flat or tilted surface that the vertex is on, however
     * far along the surface it lies: a ray that skims the surface cannot shadow it. A voxel the plane does not pass through
     * is counted, however near the vertex it is: the second voxel of a pillar that stands on the surface, the lowest voxel of
     * a wall that rises above the surface's layer, and a step one voxel high lie wholly on one side of the plane, so a hit on
     * them is an occluder.
     *
     * <p>The limit of the rule is that it skips any voxel the plane passes through, whatever that voxel is. That includes the
     * base layer of anything that stands on the floor (a pillar or a wall whose only voxel in reach is the one in the floor's
     * own layer reads as open), and, for a tilted or interpolated normal, a one-voxel band of another surface that the plane
     * crosses. Two cases read wrongly in measurements (pinned in {@code ESVOModesTreeTest}): the average of two surfaces'
     * normals at a concave crease reads lighter than the floor's normal (0.75 against 0.66 at the corner), and the inside of a
     * curved shell reads low (0.05 to 0.31 on a sphere of radius 0.35 with voxels of 1/8), because the shell's own voxels
     * curve out of the plane's reach and count.
     *
     * <p>The sample directions are a Hammersley pair (see {@link #hemisphereRay}), the same at every vertex. A normal of no
     * direction (zero, not a number, infinite) is refused, and one of another length than 1 is the direction it points in.
     *
     * @throws IllegalArgumentException when the normal has no direction
     * @param level the level of the voxels of {@code tree}, which sets the size of a voxel
     */
    static float aoValue(ESVOTraversal.Tree tree, Vector3f vertex, Vector3f rawNormal, int samples, float radius, int level) {
        float length2 = rawNormal.x * rawNormal.x + rawNormal.y * rawNormal.y + rawNormal.z * rawNormal.z;
        if (!Float.isFinite(rawNormal.x) || !Float.isFinite(rawNormal.y) || !Float.isFinite(rawNormal.z)) {
            throw new IllegalArgumentException("the normal " + rawNormal + " has no direction (not a number or infinite)");
        }
        if (!Float.isFinite(length2)) {
            throw new IllegalArgumentException("the normal " + rawNormal + " is too large: its squared length overflows a float, so its direction is not computed");
        }
        if (length2 < 1.0e-12f) {
            // no hemisphere: whatever a value were, it would read as open or as occluded for a vertex that has no side
            throw new IllegalArgumentException("the normal " + rawNormal + " has no direction (zero length: under 1e-6)");
        }
        var normal = new Vector3f(rawNormal);
        normal.normalize();
        int resolution = 1 << level;
        float voxel = 1.0f / resolution;
        float length = radius;
        float reach = 0.5f * voxel * (Math.abs(normal.x) + Math.abs(normal.y) + Math.abs(normal.z)) + 0.01f * voxel;
        int hits = 0;
        for (int i = 0; i < samples; i++) {
            var dir = hemisphereRay(normal, i, samples);
            float ox = vertex.x, oy = vertex.y, oz = vertex.z;
            float remaining = length;
            // each ignored voxel is left behind, so the walk ends: the bound is a guard, not a limit that is reached
            for (int step = 0; step < 256 && remaining > 0.0f; step++) {
                var result = ESVOTraversal.castRay(new ESVORay(ox, oy, oz, dir.x * remaining, dir.y * remaining, dir.z * remaining), tree);
                if (!result.hit) {
                    break;
                }
                // the voxel that was hit: the traversal clamps the hit point into the voxel it hit, so the point names it (a step
                // along the ray from the face could cross an edge into the neighbour: it did, for a ray that grazed one)
                float inside = 1.0e-3f * voxel;
                int ix = voxelIndex(result.x, resolution);
                int iy = voxelIndex(result.y, resolution);
                int iz = voxelIndex(result.z, resolution);
                float height = ((ix + 0.5f) * voxel - vertex.x) * normal.x + ((iy + 0.5f) * voxel - vertex.y) * normal.y
                               + ((iz + 0.5f) * voxel - vertex.z) * normal.z;
                if (Math.abs(height) > reach) {
                    hits++;
                    break;
                }
                // a voxel of the surface of the vertex: go on from where the ray leaves it
                float exit = Math.min(exitDistance(result.x, dir.x, ix, voxel),
                                      Math.min(exitDistance(result.y, dir.y, iy, voxel), exitDistance(result.z, dir.z, iz, voxel)));
                float advance = result.t * remaining + exit + inside;
                ox += dir.x * advance;
                oy += dir.y * advance;
                oz += dir.z * advance;
                remaining -= advance;
            }
        }
        return 1.0f - ((float) hits / samples);
    }

    private static int voxelIndex(float coordinate, int resolution) {
        return Math.max(0, Math.min(resolution - 1, (int) Math.floor(coordinate * resolution)));
    }

    /** The distance along a unit direction with component {@code d}, from {@code p}, to the far face of voxel {@code index}. */
    private static float exitDistance(float p, float d, int index, float voxel) {
        if (d > 1.0e-9f) {
            return Math.max(0.0f, ((index + 1) * voxel - p) / d);
        }
        if (d < -1.0e-9f) {
            return Math.max(0.0f, (index * voxel - p) / d);
        }
        return Float.POSITIVE_INFINITY;
    }

    /**
     * The direction of sample {@code sampleIndex} of {@code samples}, cosine-weighted around {@code normal}: a Hammersley
     * pair, whose two coordinates are the elevation, from {@code (i + 0.5) / samples}, and the azimuth, from the radical
     * inverse of {@code i} in base 2. The two do not follow from each other, so the samples fill the hemisphere and do not
     * lie on one curve (the azimuth was {@code 2 pi i / samples} beside an elevation that rose with {@code i}, which put the
     * rays on one spiral and left whole sides of the hemisphere unsampled). The set is the same at every vertex.
     */
    static Vector3f hemisphereRay(Vector3f normal, int sampleIndex, int samples) {
        double theta = 2.0 * Math.PI * radicalInverse(sampleIndex);
        double phi = Math.acos(Math.sqrt((sampleIndex + 0.5) / samples));

        float x = (float) (Math.sin(phi) * Math.cos(theta));
        float y = (float) (Math.sin(phi) * Math.sin(theta));
        float z = (float) Math.cos(phi);

        // A coordinate system from the normal
        var up = Math.abs(normal.y) < 0.9f ? new Vector3f(0, 1, 0) : new Vector3f(1, 0, 0);
        var tangent = new Vector3f();
        var bitangent = new Vector3f();
        tangent.cross(normal, up);
        tangent.normalize();
        bitangent.cross(normal, tangent);

        var rayDir = new Vector3f(x * tangent.x + y * bitangent.x + z * normal.x,
                                  x * tangent.y + y * bitangent.y + z * normal.y,
                                  x * tangent.z + y * bitangent.z + z * normal.z);
        rayDir.normalize();
        return rayDir;
    }

    /** The radical inverse of {@code index} in base 2: its bits mirrored about the binary point, in [0, 1). */
    private static double radicalInverse(int index) {
        double inverse = 0.0, place = 0.5;
        for (int bits = index; bits > 0; bits >>>= 1, place *= 0.5) {
            if ((bits & 1) != 0) {
                inverse += place;
            }
        }
        return inverse;
    }

    /** The value of one vertex. */
    @FunctionalInterface
    interface VertexValue {
        float of(int vertex);
    }

    /**
     * The value of each of {@code count} vertices, computed on {@code numThreads} threads.
     *
     * @throws IllegalStateException when a vertex fails: its value would stay 0, which reads as fully occluded, in a
     *                               file that says the computation is done
     */
    static float[] computeInParallel(int count, int numThreads, VertexValue value) throws InterruptedException {
        var values = new float[count];
        var executor = Executors.newFixedThreadPool(Math.max(1, numThreads));
        var tasks = new ArrayList<Future<?>>();
        try {
            int perTask = Math.max(1, count / Math.max(1, numThreads));
            for (int start = 0; start < count; start += perTask) {
                final int from = start, to = Math.min(start + perTask, count);
                tasks.add(executor.submit(() -> {
                    for (int i = from; i < to; i++) {
                        values[i] = value.of(i);
                    }
                }));
            }
            for (var task : tasks) {
                try {
                    task.get();
                } catch (ExecutionException e) {
                    throw new IllegalStateException("AO computation failed: " + e.getCause(), e.getCause());
                }
            }
        } finally {
            executor.shutdownNow();
        }
        if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
            throw new IllegalStateException("AO computation did not stop within 30 seconds");
        }
        return values;
    }

    /**
     * Complete ambient occlusion computation pipeline
     */
    private static class AmbientOcclusionProcessor {
        
        private final ESVOCommandLine.Config config;
        private final int aoSamples;
        private final float aoRadius;
        private final boolean flipNormals;
        private final int numThreads;
        
        // Mesh data
        private MeshData meshData;
        private ESVOTraversal.Tree octreeNodes;
        
        public AmbientOcclusionProcessor(ESVOCommandLine.Config config) {
            this.config = config;
            this.aoSamples = config.aoSamples > 0 ? config.aoSamples : DEFAULT_AO_SAMPLES;
            this.aoRadius = config.aoRadius > 0 ? config.aoRadius : DEFAULT_AO_RADIUS;
            this.flipNormals = config.flipNormals;
            this.numThreads = config.maxThreads > 0 ? config.maxThreads : DEFAULT_THREADS;
        }
        
        public Bake computeAmbientOcclusion() throws IOException, InterruptedException {
            System.out.println("Phase 1: Loading mesh data...");
            loadMesh();
            
            System.out.println("Phase 2: Building acceleration structure...");
            buildOctree();
            
            System.out.println("Phase 3: Computing ambient occlusion...");
            var bake = computeAOValues();
            
            System.out.println("Phase 4: Writing output...");
            writeOutput(bake);
            
            System.out.println("AO computation complete. Processed " + meshData.vertices.size() + " vertices with " + aoSamples + " samples each.");
            return bake;
        }
        
        private void loadMesh() throws IOException {
            var inputFile = Paths.get(config.inputFile);
            if (!inputFile.toFile().exists()) {
                throw new IOException("Input file not found: " + config.inputFile);
            }
            
            // Load using Portal MeshLoader
            MeshView meshView;
            var fileName = inputFile.getFileName().toString().toLowerCase();
            if (fileName.endsWith(".obj")) {
                meshView = MeshLoader.loadObj(config.inputFile);
            } else if (fileName.endsWith(".stl")) {
                meshView = MeshLoader.loadStl(config.inputFile);
            } else {
                throw new IOException("Unsupported file format. Use .obj or .stl files.");
            }
            
            // Convert to our internal format
            meshData = convertJavaFXMeshToMeshData(meshView);
            
            System.out.println("Loaded mesh: " + meshData.vertices.size() + " vertices, " + meshData.triangles.size() + " triangles");
        }
        
        private MeshData convertJavaFXMeshToMeshData(MeshView meshView) {
            var triangleMesh = (TriangleMesh) meshView.getMesh();
            var meshData = new MeshData();
            
            // Extract vertices
            var points = triangleMesh.getPoints();
            for (int i = 0; i < points.size(); i += 3) {
                meshData.vertices.add(new Vector3f(points.get(i), points.get(i+1), points.get(i+2)));
            }
            
            // Triangles: three corners each, a corner being its point index, its normal index if the mesh has normals,
            // and its texture coordinate index
            var faces = triangleMesh.getFaces().toArray((int[]) null);
            int corner = triangleMesh.getFaceElementSize() / 3;
            for (int i = 0; i < faces.length; i += 3 * corner) {
                meshData.triangles.add(new Triangle(faces[i], faces[i + corner], faces[i + 2 * corner]));
            }

            // Extract normals (or compute if missing)
            var normals = triangleMesh.getNormals();
            if (normals.size() == 0) {
                computeVertexNormals(meshData, triangleMesh);
            } else {
                var stated = normals.toArray((float[]) null);
                meshData.normals.addAll(vertexNormals(meshData.vertices.size(), faces, stated));
                if (flipNormals) {
                    meshData.normals.forEach(Vector3f::negate);
                }
            }

            return meshData;
        }

        private void computeVertexNormals(MeshData meshData, TriangleMesh triangleMesh) {
            // Initialize normals to zero
            for (int i = 0; i < meshData.vertices.size(); i++) {
                meshData.normals.add(new Vector3f());
            }
            
            // Accumulate face normals
            for (var triangle : meshData.triangles) {
                int v0 = triangle.v0;
                int v1 = triangle.v1;
                int v2 = triangle.v2;
                
                var p0 = meshData.vertices.get(v0);
                var p1 = meshData.vertices.get(v1);
                var p2 = meshData.vertices.get(v2);
                
                // Compute face normal
                var edge1 = new Vector3f();
                var edge2 = new Vector3f();
                edge1.sub(p1, p0);
                edge2.sub(p2, p0);
                
                var faceNormal = new Vector3f();
                faceNormal.cross(edge1, edge2);
                if (faceNormal.lengthSquared() == 0.0f) {
                    continue;   // a degenerate triangle has no normal; normalizing it gave NaN, which then failed the bake
                }
                faceNormal.normalize();
                
                if (flipNormals) {
                    faceNormal.negate();
                }
                
                // Add to vertex normals
                meshData.normals.get(v0).add(faceNormal);
                meshData.normals.get(v1).add(faceNormal);
                meshData.normals.get(v2).add(faceNormal);
            }
            
            // Normalize vertex normals
            for (var normal : meshData.normals) {
                if (normal.lengthSquared() > 0.0f) {
                    normal.normalize();   // a vertex no triangle uses, or whose face normals cancel, keeps zero length: the bake skips it
                }
            }
        }
        
        private void buildOctree() {
            // For AO computation, we need an octree of the mesh geometry: the voxels the triangles' vertices fall in
            var points = new ArrayList<Vector3f>();
            for (var triangle : meshData.triangles) {
                points.add(meshData.vertices.get(triangle.v0));
                points.add(meshData.vertices.get(triangle.v1));
                points.add(meshData.vertices.get(triangle.v2));
            }
            octreeNodes = buildTree(points, aoLevel(config.numLevels));
            
            System.out.printf("Built octree acceleration structure: %d nodes%n", octreeNodes.nodes().length);
        }
        
        private Bake computeAOValues() throws InterruptedException {
            return bake(octreeNodes, meshData.vertices, meshData.normals, aoSamples, aoRadius, aoLevel(config.numLevels), numThreads);
        }
        
        private void writeOutput(Bake bake) throws IOException {
            var aoValues = bake.values();
            // Write AO values to output file
            var outputPath = config.outputFile != null ? Paths.get(config.outputFile) : 
                             Paths.get(config.inputFile.replace(".", "_ao."));
            
            try (var writer = java.nio.file.Files.newBufferedWriter(outputPath)) {
                writer.write("# Ambient Occlusion Values\n");
                writer.write("# Generated by ESVO Ambient Mode\n");
                writer.write("# Vertex Count: " + meshData.vertices.size() + "\n");
                writer.write("# AO Samples: " + aoSamples + "\n");
                writer.write("# AO Radius: " + aoRadius + "\n");
                writer.write("# " + skippedMessage(bake.skippedVertices()) + "\n");
                writer.write("\n");
                
                for (int i = 0; i < aoValues.length; i++) {
                    var vertex = meshData.vertices.get(i);
                    writer.write(String.format(Locale.ROOT, "v %.6f %.6f %.6f %.6f\n",
                        vertex.x, vertex.y, vertex.z, aoValues[i]));
                }
            }
            
            System.out.println("AO values written to: " + outputPath);
        }
    }
    
    /**
     * Internal mesh data structure
     */
    private static class MeshData {
        final List<Vector3f> vertices = new ArrayList<>();
        final List<Vector3f> normals = new ArrayList<>();
        final List<Triangle> triangles = new ArrayList<>();
    }
    
    /**
     * Triangle representation
     */
    private static class Triangle {
        final int v0, v1, v2;
        
        Triangle(int v0, int v1, int v2) {
            this.v0 = v0;
            this.v1 = v1;
            this.v2 = v2;
        }
    }
}