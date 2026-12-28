package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.debug.SpatialIndexDebugger;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.prism.PrismKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.vecmath.Point3f;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A debugger of an index whose keys {@link SpatialIndexDebugger} cannot place, written outside its package: it gives the
 * cell's box, and the export uses it. It is in this package, not the debugger's, so that only what a subclass elsewhere
 * can reach is reachable here.
 */
class OutsideDebuggerTest {

    @TempDir
    Path dir;

    @Test
    void aDebuggerInAnotherPackagePlacesItsOwnCells() throws IOException {
        var prism = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), 100.0f, 10);
        prism.insert(new Point3f(10, 5, 10), (byte) 3, "one");
        var file = dir.resolve("prism.obj");

        new SpatialIndexDebugger<PrismKey, LongEntityID, String>(prism) {
            @Override
            protected NodeBounds getNodeBounds(PrismKey key) {
                return new NodeBounds(new float[] { 1, 2, 3 }, new float[] { 3, 6, 11 });
            }
        }.exportToObj(file.toString());

        var vertices = Files.readAllLines(file).stream().filter(line -> line.startsWith("v ")).toList();
        assertEquals("v 2.000000 4.000000 7.000000", vertices.getFirst(), "the middle of the box");
        assertEquals("v 1.000000 2.000000 3.000000", vertices.get(1));
        assertEquals(1 + 8, vertices.size());
    }
}
