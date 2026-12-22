/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.render.mesh;

import javafx.scene.shape.TriangleMesh;
import javafx.scene.shape.VertexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** The face forms of an OBJ file (Luciferase-nojc7: only {@code v/vt/vn} loaded, anything else threw). */
class MeshLoaderObjTest {

    private static final String VERTICES = """
        v 0 0 0
        v 1 0 0
        v 0 1 0
        v 1 1 0
        vt 0.25 0.5
        vn 0 0 1
        """;

    @TempDir
    Path dir;

    private TriangleMesh load(String text) throws IOException {
        var file = dir.resolve("mesh.obj");
        Files.writeString(file, text);
        return (TriangleMesh) MeshLoader.loadObj(file.toString()).getMesh();
    }

    private static int[] faces(TriangleMesh mesh) {
        return mesh.getFaces().toArray((int[]) null);
    }

    private static float[] texCoords(TriangleMesh mesh) {
        return mesh.getTexCoords().toArray((float[]) null);
    }

    @Test
    void everyFaceCornerFormLoads() throws IOException {
        var bare = load(VERTICES + "f 1 2 3\n");
        assertEquals(VertexFormat.POINT_TEXCOORD, bare.getVertexFormat());
        assertArrayEquals(new int[] { 0, 1, 1, 1, 2, 1 }, faces(bare), "point, default texture coordinate");
        assertArrayEquals(new float[] { 0.25f, 0.5f, 0f, 0f }, texCoords(bare));

        var textured = load(VERTICES + "f 1/1 2/1 3/1\n");
        assertEquals(VertexFormat.POINT_TEXCOORD, textured.getVertexFormat());
        assertArrayEquals(new int[] { 0, 0, 1, 0, 2, 0 }, faces(textured));

        var normalled = load(VERTICES + "f 1//1 2//1 3//1\n");
        assertEquals(VertexFormat.POINT_NORMAL_TEXCOORD, normalled.getVertexFormat());
        assertArrayEquals(new int[] { 0, 0, 1, 1, 0, 1, 2, 0, 1 }, faces(normalled), "point, normal, default");

        var full = load(VERTICES + "f 1/1/1 2/1/1 3/1/1\n");
        assertEquals(VertexFormat.POINT_NORMAL_TEXCOORD, full.getVertexFormat());
        assertArrayEquals(new int[] { 0, 0, 0, 1, 0, 0, 2, 0, 0 }, faces(full));
        assertEquals(3, full.getNormals().size());

        var mixed = load(VERTICES + "f 1//1 2//1 3\n");
        assertEquals(VertexFormat.POINT_TEXCOORD, mixed.getVertexFormat(), "a corner without a normal");
        assertEquals(0, mixed.getNormals().size());
    }

    @Test
    void negativeIndicesCountBackFromTheFaceLine() throws IOException {
        // the vertex after the face is not one the face counts back from
        var mesh = load(VERTICES + "f -3/-1/-1 -2/-1/-1 -1/-1/-1\nv 5 5 5\n");
        assertArrayEquals(new int[] { 1, 0, 0, 2, 0, 0, 3, 0, 0 }, faces(mesh));
    }

    @Test
    void aPolygonIsSplitIntoAFanOfTriangles() throws IOException {
        var mesh = load(VERTICES + "f 1 2 4 3\n");
        assertArrayEquals(new int[] { 0, 1, 1, 1, 3, 1, 0, 1, 3, 1, 2, 1 }, faces(mesh));
    }

    @Test
    void aMalformedFaceNamesItsLine() {
        // line 7 is the first after the six of VERTICES
        for (var face : List.of("f 1 2", "f 1 2 x", "f 1 2 9", "f 0 1 2", "f -5 1 2", "f 1/ 2/ 3/", "f 1//2 2//1 3//1",
                                "f 1/2 2/1 3/1", "f 1/1/1/1 2 3")) {
            var e = assertThrows(IllegalArgumentException.class, () -> load(VERTICES + face + "\n"), face);
            assertTrue(e.getMessage().contains("mesh.obj line 7:"), face + ": " + e.getMessage());
        }
    }
}
