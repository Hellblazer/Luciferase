package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for MultiBubbleVisualizationServer.
 * Tests the REST API and JSON serialization without requiring a browser.
 */
class MultiBubbleVisualizationServerTest {

    private MultiBubbleVisualizationServer server;
    private int port;
    private HttpClient httpClient;

    @BeforeEach
    void setUp() {
        // Port 0: the OS picks a free port; startServer() reads it back (Luciferase-eic0v)
        server = new MultiBubbleVisualizationServer(0);
        httpClient = HttpClient.newHttpClient();
    }

    /** Start the server and take the port the OS gave it. */
    private void startServer() {
        server.start();
        port = server.port();
        assertTrue(port > 0, "the server must report the port it bound");
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void testServerStartsAndStops() {
        startServer();
        assertDoesNotThrow(() -> new java.net.Socket("localhost", port).close(), "a started server accepts");

        server.stop();

        assertThrows(java.io.IOException.class, () -> new java.net.Socket("localhost", port).close(),
                     "a stopped server accepts nothing");
    }

    @Test
    void testHealthEndpoint() throws Exception {
        startServer();

        var request = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/health"))
            .GET()
            .build();

        var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode(), "Health endpoint should return 200 OK");

        String body = response.body();
        assertTrue(body.contains("\"status\""), "Health response should contain status");
        assertTrue(body.contains("\"bubbles\""), "Health response should contain bubble count");
    }

    @Test
    void testBubblesEndpointWithoutBubbles() throws Exception {
        startServer();

        var request = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/bubbles"))
            .GET()
            .build();

        var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(404, response.statusCode(), "Should return 404 when no bubbles configured");
    }

    @Test
    void bubblesEndpointCarriesTheWorldSizeOnceSet() throws Exception {
        var grid = new TetreeBubbleGrid((byte) 2);
        grid.createBubbles(4, (byte) 2, 10);
        server.setBubbles(grid.getAllBubbles().stream().toList());
        startServer();

        var request = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/bubbles"))
            .GET()
            .build();

        var before = httpClient.send(request, HttpResponse.BodyHandlers.ofString()).body();
        assertFalse(before.contains("worldSize"), "no world size was set: " + before);

        server.setWorldSize(512f);
        var after = httpClient.send(request, HttpResponse.BodyHandlers.ofString()).body();
        assertTrue(after.contains("\"worldSize\":512.0"), "the bubble list must carry the world size: " + after);
        assertTrue(after.contains("\"bubbles\""), after);
    }

    @Test
    void worldSizeMustBeAPositiveFiniteNumber() {
        for (float refused : new float[] { 0f, -1f, Float.NaN, Float.POSITIVE_INFINITY }) {
            var e = assertThrows(IllegalArgumentException.class, () -> server.setWorldSize(refused));
            assertTrue(e.getMessage().contains(Float.toString(refused)), e.getMessage());
        }
    }

    @Test
    void testBubblesEndpointWithBubbles() throws Exception {
        // Create a small tetree grid
        var grid = new TetreeBubbleGrid((byte) 2);
        grid.createBubbles(4, (byte) 2, 10);
        var bubbles = grid.getAllBubbles().stream().toList();

        server.setBubbles(bubbles);
        startServer();

        var request = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/bubbles"))
            .GET()
            .build();

        var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode(), "Should return 200 OK with bubbles configured");

        String body = response.body();
        assertTrue(body.contains("\"bubbles\""), "Response should contain bubbles array");
        assertTrue(body.contains("\"id\""), "Bubble data should contain id");
        assertTrue(body.contains("\"entityCount\""), "Bubble data should contain entityCount");
    }

    @Test
    void testBubbleVerticesInJson() throws Exception {
        // Create a small tetree grid
        var grid = new TetreeBubbleGrid((byte) 2);
        grid.createBubbles(4, (byte) 2, 10);
        var bubbles = grid.getAllBubbles().stream().toList();

        // Extract vertices
        var vertices = extractBubbleVertices(grid, bubbles);

        server.setBubbles(bubbles);
        server.setBubbleVertices(vertices);
        startServer();

        // Give server time to start
        Thread.sleep(100);

        var request = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/bubbles"))
            .GET()
            .build();

        var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        String body = response.body();

        assertEquals(200, response.statusCode(), "Should return 200 OK");

        // Verify vertices are included in JSON
        assertTrue(body.contains("\"vertices\""), "Bubble data should contain vertices array");
        assertTrue(body.contains("\"x\""), "Vertices should contain x coordinate");
        assertTrue(body.contains("\"y\""), "Vertices should contain y coordinate");
        assertTrue(body.contains("\"z\""), "Vertices should contain z coordinate");

        // Count how many bubbles have vertices
        int vertexCount = countOccurrences(body, "\"vertices\"");
        assertEquals(bubbles.size(), vertexCount,
            "All bubbles should have vertices in JSON (expected " + bubbles.size() + ", got " + vertexCount + ")");

        System.out.println("✓ Test passed: All " + bubbles.size() + " bubbles have tetrahedral vertices in JSON");
        System.out.println("Sample JSON (first 500 chars): " + body.substring(0, Math.min(500, body.length())));
    }

    /**
     * Luciferase-0frcy.118: getBubbleBounds() must compute the AABB from the bubble's
     * registered tetrahedral vertices, not return the hardcoded +/-100 stub. With known
     * vertices set, the /api/bubbles JSON must report the vertex-derived min/max.
     */
    @Test
    void bubbleBoundsComputedFromVerticesNotHardcodedStub() throws Exception {
        var grid = new TetreeBubbleGrid((byte) 2);
        grid.createBubbles(1, (byte) 2, 10);
        var bubbles = grid.getAllBubbles().stream().toList();
        assertFalse(bubbles.isEmpty(), "grid should yield at least one bubble");
        var bubble = bubbles.get(0);

        // Deterministic vertices whose AABB is clearly distinct from the +/-100 stub.
        var verts = new Point3f[]{
            new Point3f(1f, 2f, 3f),
            new Point3f(5f, 2f, 3f),
            new Point3f(1f, 9f, 3f),
            new Point3f(1f, 2f, 12f)
        };
        var vertices = new HashMap<UUID, Point3f[]>();
        vertices.put(bubble.id(), verts);

        server.setBubbles(bubbles);
        server.setBubbleVertices(vertices);
        startServer();
        Thread.sleep(100);

        var request = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/bubbles"))
            .GET()
            .build();
        var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        String body = response.body();

        // AABB of the verts: min(1,2,3) max(5,9,12). Must NOT be the +/-100 stub.
        assertFalse(body.contains("\"maxX\":100.0") || body.contains("\"maxX\":100"),
                    "bounds must not be the hardcoded +/-100 stub when vertices are set: " + body);
        assertTrue(body.contains("\"minX\":1.0"), "minX should be 1.0 from vertices: " + body);
        assertTrue(body.contains("\"maxX\":5.0"), "maxX should be 5.0 from vertices: " + body);
        assertTrue(body.contains("\"maxY\":9.0"), "maxY should be 9.0 from vertices: " + body);
        assertTrue(body.contains("\"maxZ\":12.0"), "maxZ should be 12.0 from vertices: " + body);
    }

    private static Map<UUID, Point3f[]> extractBubbleVertices(TetreeBubbleGrid grid, List<EnhancedBubble> bubbles) {
        var vertices = new HashMap<UUID, Point3f[]>();
        var bubblesWithKeys = grid.getBubblesWithKeys();

        // Transform from Morton space [0, 2^21] to a normalized range for testing
        // In tests we don't have WorldBounds, so we'll scale to a reasonable range
        final float MORTON_MAX = 1 << 21; // 2^21 = 2097152
        final float TARGET_SIZE = 200f; // Match production world size
        final float scale = TARGET_SIZE / MORTON_MAX;

        for (var bubble : bubbles) {
            for (var entry : bubblesWithKeys.entrySet()) {
                if (entry.getValue().id().equals(bubble.id())) {
                    var tetreeKey = entry.getKey();
                    var tet = tetreeKey.toTet();
                    var coords = tet.coordinates();

                    var bubbleVertices = new Point3f[4];
                    for (int i = 0; i < 4; i++) {
                        // Scale from Morton space to world space
                        bubbleVertices[i] = new Point3f(
                            coords[i].x * scale,
                            coords[i].y * scale,
                            coords[i].z * scale
                        );
                    }

                    vertices.put(bubble.id(), bubbleVertices);
                    break;
                }
            }
        }

        return vertices;
    }

    @Test
    void testWebSocketBubbleBoundariesWithVertices() throws Exception {
        // Create a small tetree grid
        var grid = new TetreeBubbleGrid((byte) 2);
        grid.createBubbles(4, (byte) 2, 10);
        var bubbles = grid.getAllBubbles().stream().toList();

        // Extract vertices
        var vertices = extractBubbleVertices(grid, bubbles);

        server.setBubbles(bubbles);
        server.setBubbleVertices(vertices);
        startServer();

        // Give server time to start
        Thread.sleep(100);

        // Connect to WebSocket and capture initial bubble boundaries message
        var messageReceived = new CompletableFuture<String>();
        var messageBuilder = new StringBuilder();
        var webSocket = HttpClient.newHttpClient()
            .newWebSocketBuilder()
            .buildAsync(URI.create("ws://localhost:" + port + "/ws/bubbles"), new WebSocket.Listener() {
                @Override
                public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                    messageBuilder.append(data);
                    if (last) {
                        messageReceived.complete(messageBuilder.toString());
                    }
                    webSocket.request(1); // Request next chunk
                    return CompletableFuture.completedFuture(null);
                }

                @Override
                public void onError(WebSocket webSocket, Throwable error) {
                    messageReceived.completeExceptionally(error);
                }
            })
            .get(5, TimeUnit.SECONDS);

        // Wait for initial bubble boundaries message
        String bubbleJson = messageReceived.get(5, TimeUnit.SECONDS);

        // Verify vertices are in WebSocket JSON
        assertTrue(bubbleJson.contains("\"bubbles\""), "WebSocket message should contain bubbles array");
        assertTrue(bubbleJson.contains("\"vertices\""), "Bubble data should contain vertices array");
        assertTrue(bubbleJson.contains("\"x\""), "Vertices should contain x coordinate");
        assertTrue(bubbleJson.contains("\"y\""), "Vertices should contain y coordinate");
        assertTrue(bubbleJson.contains("\"z\""), "Vertices should contain z coordinate");

        // Count how many bubbles have vertices
        int vertexCount = countOccurrences(bubbleJson, "\"vertices\"");
        assertEquals(bubbles.size(), vertexCount,
            "All bubbles should have vertices in WebSocket JSON (expected " + bubbles.size() + ", got " + vertexCount + ")");

        System.out.println("✓ WebSocket test passed: All " + bubbles.size() + " bubbles have tetrahedral vertices");
        System.out.println("Sample WebSocket JSON (first 500 chars): " + bubbleJson.substring(0, Math.min(500, bubbleJson.length())));

        // Close WebSocket
        webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "test complete").get(5, TimeUnit.SECONDS);
    }

    @Test
    void testWebSocketBubbleBoundariesWithSpheres() throws Exception {
        // Create a spatial grid (4x4x4 = 64 bubbles)
        var grid = new TetreeBubbleGrid((byte) 2);
        var bubbles = createSpatialGrid(grid, 4, 50f, 10);

        // Extract vertices, types, and spheres
        var vertices = extractBubbleVertices(grid, bubbles);
        var types = extractBubbleTypes(grid, bubbles);
        var spheres = extractBubbleSpheres(grid, bubbles);

        server.setBubbles(bubbles);
        server.setBubbleVertices(vertices);
        server.setBubbleTypes(types);
        server.setBubbleSpheres(spheres);
        startServer();

        // Give server time to start
        Thread.sleep(100);

        // Connect to WebSocket and capture initial bubble boundaries message
        var messageReceived = new CompletableFuture<String>();
        var messageBuilder = new StringBuilder();
        var webSocket = HttpClient.newHttpClient()
            .newWebSocketBuilder()
            .buildAsync(URI.create("ws://localhost:" + port + "/ws/bubbles"), new WebSocket.Listener() {
                @Override
                public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                    messageBuilder.append(data);
                    if (last) {
                        messageReceived.complete(messageBuilder.toString());
                    }
                    webSocket.request(1); // Request next chunk
                    return CompletableFuture.completedFuture(null);
                }

                @Override
                public void onError(WebSocket webSocket, Throwable error) {
                    messageReceived.completeExceptionally(error);
                }
            })
            .get(5, TimeUnit.SECONDS);

        // Wait for initial bubble boundaries message
        String bubbleJson = messageReceived.get(5, TimeUnit.SECONDS);

        System.out.println("WebSocket JSON sample (first 1000 chars): " + bubbleJson.substring(0, Math.min(1000, bubbleJson.length())));

        // Verify sphere data is in WebSocket JSON
        assertTrue(bubbleJson.contains("\"bubbles\""), "WebSocket message should contain bubbles array");
        assertTrue(bubbleJson.contains("\"sphere\""), "Bubble data should contain sphere object");
        assertTrue(bubbleJson.contains("\"center\""), "Sphere should contain center");
        assertTrue(bubbleJson.contains("\"radius\""), "Sphere should contain radius");
        assertTrue(bubbleJson.contains("\"tetType\""), "Bubble data should contain tetType");

        // Count how many bubbles have sphere data
        int sphereCount = countOccurrences(bubbleJson, "\"sphere\"");
        assertEquals(bubbles.size(), sphereCount,
            "All " + bubbles.size() + " bubbles should have sphere data in WebSocket JSON (got " + sphereCount + ")");

        // Count how many bubbles have tetType
        int typeCount = countOccurrences(bubbleJson, "\"tetType\"");
        assertEquals(bubbles.size(), typeCount,
            "All " + bubbles.size() + " bubbles should have tetType in WebSocket JSON (got " + typeCount + ")");

        System.out.println("✓ WebSocket sphere test passed: All " + bubbles.size() + " bubbles have sphere data (center, radius) and tetType");

        // Close WebSocket
        webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "test complete").get(5, TimeUnit.SECONDS);
    }

    private static List<EnhancedBubble> createSpatialGrid(TetreeBubbleGrid grid, int gridSize, float cellSize, long targetFrameMs) {
        var bubbles = new ArrayList<EnhancedBubble>();

        // Create bubbles at regular grid positions
        for (int x = 0; x < gridSize; x++) {
            for (int y = 0; y < gridSize; y++) {
                for (int z = 0; z < gridSize; z++) {
                    // Calculate Morton space coordinates
                    final float MORTON_MAX = 1 << 21;
                    final float WORLD_SIZE = 200f;
                    final float scale = MORTON_MAX / WORLD_SIZE;

                    float worldX = x * cellSize;
                    float worldY = y * cellSize;
                    float worldZ = z * cellSize;

                    int mortonX = (int) (worldX * scale);
                    int mortonY = (int) (worldY * scale);
                    int mortonZ = (int) (worldZ * scale);

                    byte level = (byte) Math.max(0, Math.min(20, (int) (Math.log(MORTON_MAX / (cellSize * scale)) / Math.log(2))));
                    byte type = (byte) ((x + y + z) % 6);

                    var tet = new com.hellblazer.luciferase.lucien.tetree.Tet(mortonX, mortonY, mortonZ, level, type);
                    var bubble = new EnhancedBubble(UUID.randomUUID(), level, targetFrameMs);
                    var tetreeKey = tet.tmIndex();

                    grid.addBubble(bubble, tetreeKey);
                    bubbles.add(bubble);
                }
            }
        }

        return bubbles;
    }

    private static Map<UUID, Byte> extractBubbleTypes(TetreeBubbleGrid grid, List<EnhancedBubble> bubbles) {
        var types = new HashMap<UUID, Byte>();
        var bubblesWithKeys = grid.getBubblesWithKeys();

        for (var bubble : bubbles) {
            for (var entry : bubblesWithKeys.entrySet()) {
                if (entry.getValue().id().equals(bubble.id())) {
                    var tetreeKey = entry.getKey();
                    var tet = tetreeKey.toTet();
                    types.put(bubble.id(), tet.type());
                    break;
                }
            }
        }

        return types;
    }

    private static Map<UUID, Map<String, Object>> extractBubbleSpheres(TetreeBubbleGrid grid, List<EnhancedBubble> bubbles) {
        var spheres = new HashMap<UUID, Map<String, Object>>();
        var bubblesWithKeys = grid.getBubblesWithKeys();

        final float MORTON_MAX = 1 << 21;
        final float WORLD_SIZE = 200f;
        final float scale = WORLD_SIZE / MORTON_MAX;

        for (var bubble : bubbles) {
            for (var entry : bubblesWithKeys.entrySet()) {
                if (entry.getValue().id().equals(bubble.id())) {
                    var tetreeKey = entry.getKey();
                    var tet = tetreeKey.toTet();
                    var coords = tet.coordinates();

                    // Calculate centroid
                    float cx = 0, cy = 0, cz = 0;
                    for (int i = 0; i < 4; i++) {
                        cx += coords[i].x;
                        cy += coords[i].y;
                        cz += coords[i].z;
                    }
                    cx = (cx / 4.0f) * scale;
                    cy = (cy / 4.0f) * scale;
                    cz = (cz / 4.0f) * scale;

                    // Calculate inscribed sphere radius
                    float edgeSum = 0;
                    int edgeCount = 0;
                    for (int i = 0; i < 4; i++) {
                        for (int j = i + 1; j < 4; j++) {
                            float dx = (coords[i].x - coords[j].x) * scale;
                            float dy = (coords[i].y - coords[j].y) * scale;
                            float dz = (coords[i].z - coords[j].z) * scale;
                            edgeSum += (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
                            edgeCount++;
                        }
                    }
                    float radius = edgeSum / (edgeCount * 4.0f);

                    var sphereData = new HashMap<String, Object>();
                    sphereData.put("center", new Point3f(cx, cy, cz));
                    sphereData.put("radius", radius);
                    spheres.put(bubble.id(), sphereData);
                    break;
                }
            }
        }

        return spheres;
    }

    private int countOccurrences(String text, String substring) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(substring, index)) != -1) {
            count++;
            index += substring.length();
        }
        return count;
    }
}
