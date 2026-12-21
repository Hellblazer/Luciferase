package com.hellblazer.luciferase.esvo.app;

import com.hellblazer.luciferase.esvo.core.*;
import com.hellblazer.luciferase.render.mesh.MeshLoader;
import javafx.scene.shape.MeshView;
import javafx.scene.shape.TriangleMesh;

import javax.vecmath.Vector3f;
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
    // More than one voxel diagonal of the AO tree (0.2165 at level 3): a shorter radius sees no voxel (see aoValue)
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
            var processor = new AmbientOcclusionProcessor(config);
            processor.computeAmbientOcclusion();
            
            System.out.println("Ambient occlusion computation completed successfully");
            
        } catch (Exception e) {
            System.err.println("Error during ambient occlusion computation: " + e.getMessage());
            e.printStackTrace();
        }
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
     * <p>The tree holds the voxel the vertex itself is in, so a ray that started at the vertex would hit that voxel at
     * t = 0 and every value would be 0 (the mode computed 0 everywhere before Luciferase-r8jrw). Each ray starts one
     * voxel diagonal from the vertex along its direction, which is outside the vertex's voxel (no two points of a voxel
     * are further apart), and ends at {@code radius}: it covers the distances from one diagonal to {@code radius}. A
     * radius of no more than one diagonal leaves no ray, so the value is 1.
     *
     * <p>The surface the vertex is on is voxels too, and a ray that leaves at a low angle starts inside the layer of
     * them around the vertex, or meets a neighbour in it, whatever lies above. A hit that is less than one voxel
     * diagonal above the plane through the vertex, perpendicular to {@code normal}, belongs to that layer (a voxel
     * reaches no further than a diagonal from a point of it): it is not counted, and the ray goes on past it. So a
     * vertex on a flat surface with nothing above it reads 1, and a wall counts from one diagonal above the plane up.
     * What the value measures is the voxels of the tree further than a diagonal from the vertex along its normal.
     *
     * @param level the level of the voxels of {@code tree}, which sets the size of a voxel
     */
    static float aoValue(ESVOTraversal.Tree tree, Vector3f vertex, Vector3f normal, int samples, float radius, int level) {
        float voxel = 1.0f / (1 << level);
        float diagonal = (float) (Math.sqrt(3.0) / (1 << level));
        float length = radius - diagonal;
        if (length <= 0.0f) {
            return 1.0f;
        }
        int hits = 0;
        for (int i = 0; i < samples; i++) {
            var dir = hemisphereRay(normal, i, samples);
            float ox = vertex.x + dir.x * diagonal, oy = vertex.y + dir.y * diagonal, oz = vertex.z + dir.z * diagonal;
            float remaining = length;
            // a ray rises at least 0.35 of its length (the first of 4 samples, cos of phi), so it is out of the layer
            // after a few voxels; the bound is a guard, not a limit that is reached
            for (int step = 0; step < 256 && remaining > 0.0f; step++) {
                var result = ESVOTraversal.castRay(new ESVORay(ox, oy, oz, dir.x * remaining, dir.y * remaining, dir.z * remaining), tree);
                if (!result.hit) {
                    break;
                }
                float height = (result.x - vertex.x) * normal.x + (result.y - vertex.y) * normal.y + (result.z - vertex.z) * normal.z;
                if (height >= diagonal) {
                    hits++;
                    break;
                }
                // a voxel of the layer of the vertex: go on from half a voxel past where the ray met it
                float advance = result.t * remaining + 0.5f * voxel;
                ox += dir.x * advance;
                oy += dir.y * advance;
                oz += dir.z * advance;
                remaining -= advance;
            }
        }
        return 1.0f - ((float) hits / samples);
    }

    /** The direction of sample {@code sampleIndex} of {@code samples}: cosine-weighted around {@code normal}. */
    static Vector3f hemisphereRay(Vector3f normal, int sampleIndex, int samples) {
        double theta = 2.0 * Math.PI * (sampleIndex / (double) samples);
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
        
        public void computeAmbientOcclusion() throws IOException, InterruptedException {
            System.out.println("Phase 1: Loading mesh data...");
            loadMesh();
            
            System.out.println("Phase 2: Building acceleration structure...");
            buildOctree();
            
            float diagonal = (float) (Math.sqrt(3.0) / (1 << aoLevel(config.numLevels)));
            if (aoRadius <= diagonal) {
                System.out.printf("Warning: the AO radius %.4f is not more than one voxel diagonal (%.4f) of the AO tree, so no ray "
                                  + "can meet a voxel and every value is 1%n", aoRadius, diagonal);
            }
            System.out.println("Phase 3: Computing ambient occlusion...");
            var aoValues = computeAOValues();
            
            System.out.println("Phase 4: Writing output...");
            writeOutput(aoValues);
            
            System.out.println("AO computation complete. Processed " + meshData.vertices.size() + " vertices with " + aoSamples + " samples each.");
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
            
            // Extract normals (or compute if missing)
            var normals = triangleMesh.getNormals();
            if (normals.size() == 0) {
                computeVertexNormals(meshData, triangleMesh);
            } else {
                for (int i = 0; i < normals.size(); i += 3) {
                    var normal = new Vector3f(normals.get(i), normals.get(i+1), normals.get(i+2));
                    if (flipNormals) {
                        normal.negate();
                    }
                    meshData.normals.add(normal);
                }
            }
            
            // Extract triangles
            var faces = triangleMesh.getFaces();
            for (int i = 0; i < faces.size(); i += 9) { // 3 vertices * 3 indices each
                var triangle = new Triangle(
                    faces.get(i),     // vertex index
                    faces.get(i+3),   // vertex index  
                    faces.get(i+6)    // vertex index
                );
                meshData.triangles.add(triangle);
            }
            
            return meshData;
        }
        
        private void computeVertexNormals(MeshData meshData, TriangleMesh triangleMesh) {
            // Initialize normals to zero
            for (int i = 0; i < meshData.vertices.size(); i++) {
                meshData.normals.add(new Vector3f());
            }
            
            // Accumulate face normals
            var faces = triangleMesh.getFaces();
            for (int i = 0; i < faces.size(); i += 9) {
                int v0 = faces.get(i);
                int v1 = faces.get(i+3);
                int v2 = faces.get(i+6);
                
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
                normal.normalize();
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
        
        private float[] computeAOValues() throws InterruptedException {
            return computeInParallel(meshData.vertices.size(), numThreads, this::computeAOForVertex);
        }

        private float computeAOForVertex(int vertexIndex) {
            return aoValue(octreeNodes, meshData.vertices.get(vertexIndex), meshData.normals.get(vertexIndex), aoSamples,
                           aoRadius, aoLevel(config.numLevels));
        }
        
        private void writeOutput(float[] aoValues) throws IOException {
            // Write AO values to output file
            var outputPath = config.outputFile != null ? Paths.get(config.outputFile) : 
                             Paths.get(config.inputFile.replace(".", "_ao."));
            
            try (var writer = java.nio.file.Files.newBufferedWriter(outputPath)) {
                writer.write("# Ambient Occlusion Values\n");
                writer.write("# Generated by ESVO Ambient Mode\n");
                writer.write("# Vertex Count: " + meshData.vertices.size() + "\n");
                writer.write("# AO Samples: " + aoSamples + "\n");
                writer.write("# AO Radius: " + aoRadius + "\n");
                writer.write("\n");
                
                for (int i = 0; i < aoValues.length; i++) {
                    var vertex = meshData.vertices.get(i);
                    writer.write(String.format("v %.6f %.6f %.6f %.6f\n", 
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