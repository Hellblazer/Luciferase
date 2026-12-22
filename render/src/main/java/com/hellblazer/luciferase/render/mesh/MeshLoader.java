/**
 * Copyright (C) 2023 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.render.mesh;

import javafx.scene.shape.MeshView;
import javafx.scene.shape.TriangleMesh;
import javafx.scene.shape.VertexFormat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.Arrays;

/**
 *
 */
public class MeshLoader {

    private static final Logger log = LoggerFactory.getLogger(MeshLoader.class);

    /**
     * error()
     *
     * Display an error message for a loading issue.
     *
     * @param mthd The method the failure happened in.
     * @param msg  The message to be displayed as a result.
     **/
    private static void error(String mthd, String msg) {
        log.error("Loader->{}() {}", mthd, msg);
    }

    /** One corner of a face: indices from 0, or -1 where the file names none. */
    private record Corner(int point, int texCoord, int normal) {
    }

    /** A face and the line of the file it is on. */
    private record Face(int line, Corner[] corners) {
    }

    /**
     * Load an OBJ file as a triangle mesh.
     * <p>
     * A face corner may be written {@code v}, {@code v/vt}, {@code v//vn} or {@code v/vt/vn}, with indices counted from 1
     * or, when negative, back from the last element read before the face. A face of more than three corners is split into
     * a fan of triangles. The mesh is {@link VertexFormat#POINT_NORMAL_TEXCOORD} when every corner names a normal (or
     * the file has normals and no face), and {@link VertexFormat#POINT_TEXCOORD} otherwise, with any normals in the file
     * left out. A corner without texture coordinates gets (0, 0).
     *
     * @param path The file path to load the OBJ from.
     * @return The mesh of the selected file.
     * @throws IllegalArgumentException naming the file and line of a malformed vertex or face, or of a face that refers
     *                                  to an element the file does not have
     */
    public static MeshView loadObj(String path) {
        var points = new ArrayList<float[]>();
        var texCoords = new ArrayList<float[]>();
        var normals = new ArrayList<float[]>();
        var faces = new ArrayList<Face>();
        ArrayList<String> lines = readTextFile(path);
        for (int x = 0; x < lines.size(); x++) {
            String line = lines.get(x);
            if (line == null || line.isBlank() || line.strip().startsWith("#")) {
                continue;
            }
            var tokens = line.strip().split("\\s+");
            var where = path + " line " + (x + 1) + ": ";
            switch (tokens[0]) {
                case "v" -> points.add(numbers(tokens, 3, where));
                case "vt" -> texCoords.add(numbers(tokens, 1, where));   // v is 0 when the file gives u alone
                case "vn" -> normals.add(numbers(tokens, 3, where));
                case "f" -> faces.add(new Face(x + 1, corners(tokens, points.size(), texCoords.size(), normals.size(),
                                                              where)));
                default -> warning("loadObj", "Cannot handle `" + tokens[0] + "` on line " + (x + 1));
            }
        }

        boolean withNormals = faces.isEmpty() ? !normals.isEmpty()
                                              : faces.stream()
                                                     .flatMap(face -> Arrays.stream(face.corners()))
                                                     .allMatch(corner -> corner.normal() >= 0);
        var mesh = new TriangleMesh(withNormals ? VertexFormat.POINT_NORMAL_TEXCOORD : VertexFormat.POINT_TEXCOORD);
        points.forEach(point -> mesh.getPoints().addAll(point[0], point[1], point[2]));
        texCoords.forEach(uv -> mesh.getTexCoords().addAll(uv[0], uv[1]));
        if (withNormals) {
            normals.forEach(normal -> mesh.getNormals().addAll(normal[0], normal[1], normal[2]));
        }

        int defaultTexCoord = -1;
        for (var face : faces) {
            var where = path + " line " + face.line() + ": ";
            for (var corner : face.corners()) {
                requireWithin(corner.point(), points.size(), "vertex", where);
                requireWithin(corner.texCoord(), texCoords.size(), "texture coordinate", where);
                requireWithin(corner.normal(), normals.size(), "normal", where);
                if (corner.texCoord() < 0 && defaultTexCoord < 0) {
                    defaultTexCoord = texCoords.size();
                    mesh.getTexCoords().addAll(0f, 0f);
                }
            }
            var corners = face.corners();
            for (int k = 1; k + 1 < corners.length; k++) {
                for (var corner : new Corner[] { corners[0], corners[k], corners[k + 1] }) {
                    mesh.getFaces().addAll(corner.point());
                    if (withNormals) {
                        mesh.getFaces().addAll(corner.normal());
                    }
                    mesh.getFaces().addAll(corner.texCoord() < 0 ? defaultTexCoord : corner.texCoord());
                }
            }
        }
        return new MeshView(mesh);
    }

    /** The numbers after the keyword: the first three, 0 for any the line leaves out beyond {@code required}. */
    private static float[] numbers(String[] tokens, int required, String where) {
        if (tokens.length - 1 < required) {
            throw new IllegalArgumentException(where + "`" + tokens[0] + "` needs " + required + " numbers");
        }
        var values = new float[3];
        for (int i = 0; i < Math.min(3, tokens.length - 1); i++) {
            try {
                values[i] = Float.parseFloat(tokens[i + 1]);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(where + "bad number `" + tokens[i + 1] + "`", e);
            }
        }
        return values;
    }

    private static Corner[] corners(String[] tokens, int points, int texCoords, int normals, String where) {
        if (tokens.length < 4) {
            throw new IllegalArgumentException(where + "a face needs at least three corners");
        }
        var corners = new Corner[tokens.length - 1];
        for (int i = 0; i < corners.length; i++) {
            var parts = tokens[i + 1].split("/", -1);
            if (parts.length > 3) {
                throw new IllegalArgumentException(where + "bad face corner `" + tokens[i + 1] + "`");
            }
            int point = index(parts[0], points, where);
            // the middle index may be left out only between two slashes: v//vn
            int texCoord = parts.length == 1 || (parts.length == 3 && parts[1].isEmpty()) ? -1
                                                                                          : index(parts[1], texCoords,
                                                                                                  where);
            int normal = parts.length == 3 ? index(parts[2], normals, where) : -1;
            corners[i] = new Corner(point, texCoord, normal);
        }
        return corners;
    }

    /**
     * An index of the file, from 0. A positive one is checked once the whole file is read; a negative one counts back
     * from the {@code count} elements read so far.
     */
    private static int index(String text, int count, String where) {
        int index;
        try {
            index = Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(where + "bad index `" + text + "`", e);
        }
        if (index > 0) {
            return index - 1;
        }
        if (index < 0 && count + index >= 0) {
            return count + index;
        }
        throw new IllegalArgumentException(where + "index " + index + " with " + count + " elements read");
    }

    private static void requireWithin(int index, int count, String what, String where) {
        if (index >= count) {
            throw new IllegalArgumentException(where + what + " " + (index + 1) + " of " + count);
        }
    }

    /**
     * loadStl()
     *
     * Loads an STL file from disk and convert it to a mesh.
     *
     * NOTE: STL files do not contain texture coordinate data, so we generate default UV coordinates.
     * Normals are preserved from the STL file.
     *
     * @param path The file path to load the STL from.
     * @return The mesh of the selected file.
     **/
    public static MeshView loadStl(String path) {
        TriangleMesh mesh = new TriangleMesh(VertexFormat.POINT_NORMAL_TEXCOORD);
        ArrayList<String> lines = readTextFile(path);
        int vertexCount = 0;
        int normalCount = 0;
        
        // First pass: count vertices to allocate texture coordinates
        for (String line : lines) {
            if (line != null && line.contains("vertex")) {
                vertexCount++;
            }
        }
        
        // Generate default texture coordinates (0,0) for each vertex
        // STL files don't contain UV data, so we use a single texture coordinate
        mesh.getTexCoords().addAll(0.0f, 0.0f);
        
        // Parse the file
        for (int x = 0; x < lines.size(); x++) {
            String line = lines.get(x);
            if (line == null) continue;
            
            line = line.trim();
            
            // Skip empty lines and structural keywords
            if (line.isEmpty() || line.startsWith("solid") || line.startsWith("endsolid") ||
                line.startsWith("outer loop") || line.startsWith("endloop") || 
                line.startsWith("endfacet")) {
                continue;
            }
            
            if (line.startsWith("facet normal")) {
                // Parse and store the normal
                String[] normalParts = line.substring("facet normal".length()).trim().split("\\s+");
                if (normalParts.length >= 3) {
                    float nx = Float.parseFloat(normalParts[0]);
                    float ny = Float.parseFloat(normalParts[1]);
                    float nz = Float.parseFloat(normalParts[2]);
                    
                    // Each face has one normal, but we need to duplicate it for each vertex
                    // We'll add the normal three times (once for each vertex of the triangle)
                    for (int i = 0; i < 3; i++) {
                        mesh.getNormals().addAll(nx, ny, nz);
                    }
                }
                
                // Read the three vertices of this face
                int vertexIndex = mesh.getPoints().size() / 3;
                for (int v = 0; v < 3; v++) {
                    // Skip lines until we find a vertex
                    while (x < lines.size() - 1) {
                        x++;
                        line = lines.get(x);
                        if (line != null && line.trim().startsWith("vertex")) {
                            String[] vertexParts = line.trim().substring("vertex".length()).trim().split("\\s+");
                            if (vertexParts.length >= 3) {
                                mesh.getPoints().addAll(
                                    Float.parseFloat(vertexParts[0]),
                                    Float.parseFloat(vertexParts[1]),
                                    Float.parseFloat(vertexParts[2])
                                );
                            }
                            break;
                        }
                    }
                }
                
                // Add face indices
                // Format: vertex/normal/texcoord for each of the 3 vertices
                int normalIndex = normalCount * 3;
                mesh.getFaces().addAll(
                    vertexIndex, normalIndex, 0,         // First vertex
                    vertexIndex + 1, normalIndex + 1, 0, // Second vertex
                    vertexIndex + 2, normalIndex + 2, 0  // Third vertex
                );
                
                normalCount++;
            }
        }
        
        return new MeshView(mesh);
    }

    public static ArrayList<String> readTextFile(String path) {
        try (BufferedReader br = new BufferedReader(new FileReader(path))) {
            ArrayList<String> lines = new ArrayList<String>();
            lines.add(br.readLine());
            while (lines.get(lines.size() - 1) != null) {
                lines.add(br.readLine());
            }
            return lines;
        } catch (Exception e) {
            error("readTextFile", "Exception thrown when reading `" + path + "`");
        }
        return null;
    }

    /**
     * warning()
     *
     * Display a warning message for a loading issue.
     *
     * @param mthd The method the failure happened in.
     * @param msg  The message to be displayed as a result.
     **/
    private static void warning(String mthd, String msg) {
        log.warn("Loader->{}() {}", mthd, msg);
    }
}
