package com.hellblazer.luciferase.portal.mesh;

import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.vecmath.Vector3d;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for Mesh.toObjFile: resource leak fix (try-with-resources) and IOException propagation.
 */
class MeshToObjFileTest {

    @TempDir
    Path tempDir;

    @Test
    void toObjFile_writesVerticesAndFaces() throws IOException {
        Mesh mesh = new Mesh();
        mesh.addVertexPosition(new Vector3d(0, 0, 0));
        mesh.addVertexPosition(new Vector3d(1, 0, 0));
        mesh.addVertexPosition(new Vector3d(0, 1, 0));
        Face f = new Face(3);
        f.setAllVertexIndices(0, 1, 2);
        mesh.addFace(f);

        File outFile = tempDir.resolve("test.obj").toFile();
        mesh.toObjFile(outFile);

        String content = Files.readString(outFile.toPath());
        assertTrue(content.contains("v "), "should contain vertex lines");
        assertTrue(content.contains("f "), "should contain face lines");
    }

    @Test
    void toObjFile_propagatesIOException() {
        Mesh mesh = new Mesh();
        // Use a path that cannot be written (directory, not file)
        File unwritable = tempDir.resolve("subdir").toFile();
        unwritable.mkdir();

        // toObjFile must throw IOException rather than swallowing it
        assertThrows(IOException.class, () -> mesh.toObjFile(unwritable));
    }

    @Test
    void toObjFile_emptyMeshWritesEmptyFile() throws IOException {
        Mesh mesh = new Mesh();
        File outFile = tempDir.resolve("empty.obj").toFile();
        mesh.toObjFile(outFile);

        assertTrue(outFile.exists());
        assertEquals(0, outFile.length(), "empty mesh should produce empty file");
    }
    /** OBJ numbers have a decimal point whatever the default locale is. */
    @Test
    void toObjFile_writesADecimalPointUnderACommaLocale() throws IOException {
        Mesh mesh = new Mesh();
        mesh.addVertexPosition(new Vector3d(0.5, -1.25, 2));
        mesh.addVertexPosition(new Vector3d(1, 0, 0));
        mesh.addVertexPosition(new Vector3d(0, 1, 0));
        mesh.addVertexNormal(new Vector3d(0, 0.5, 1));
        Face f = new Face(3);
        f.setAllVertexIndices(0, 1, 2);
        mesh.addFace(f);
        var outFile = tempDir.resolve("german.obj").toFile();

        var previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.GERMANY);
            mesh.toObjFile(outFile);
        } finally {
            Locale.setDefault(previous);
        }

        var lines = Files.readAllLines(outFile.toPath());
        assertEquals("v 0.500000 -1.250000 2.000000", lines.get(0));
        assertEquals("vn 0.000000 0.500000 1.000000", lines.get(3));
    }
}
