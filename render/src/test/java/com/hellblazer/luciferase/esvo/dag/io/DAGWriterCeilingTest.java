package com.hellblazer.luciferase.esvo.dag.io;

import com.hellblazer.luciferase.esvo.dag.DAGBuilder;
import com.hellblazer.luciferase.esvo.core.OctreeBuilder;
import com.hellblazer.luciferase.esvo.dag.DAGOctreeData;
import com.hellblazer.luciferase.geometry.Point3i;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The writer refuses, before it writes anything, a DAG the reader would refuse (Luciferase-r8jrw). The DAG here is a real one
 * that reports a larger node count, so no memory is allocated for the nodes: a writer that reaches an allocation fails.
 */
class DAGWriterCeilingTest {

    @TempDir
    Path dir;

    /** A DAG that answers as {@code real} does, except that it says it has {@code nodes} nodes. */
    private static DAGOctreeData claiming(DAGOctreeData real, int nodes) {
        return (DAGOctreeData) Proxy.newProxyInstance(DAGOctreeData.class.getClassLoader(), new Class<?>[] { DAGOctreeData.class },
                                                      (proxy, method, args) -> {
                                                          if (method.getName().equals("nodeCount") && method.getParameterCount() == 0) {
                                                              return nodes;
                                                          }
                                                          try {
                                                              return method.invoke(real, args);
                                                          } catch (java.lang.reflect.InvocationTargetException e) {
                                                              throw e.getCause();
                                                          }
                                                      });
    }

    private static DAGOctreeData small() {
        var voxels = List.of(new Point3i(1, 2, 3), new Point3i(5, 5, 5));
        try (var builder = new OctreeBuilder(3)) {
            return DAGBuilder.from(builder.buildFromVoxels(voxels, 3)).build();
        }
    }

    @Test
    void theWriterRefusesANodeCountTheReaderRefusesNamingTheCountAndTheCeiling() {
        var file = dir.resolve("big.dag");
        var e = assertThrows(IllegalArgumentException.class, () -> DAGSerializer.serialize(claiming(small(), 100_000_001), file));
        assertTrue(e.getMessage().contains("100000001") && e.getMessage().contains("100000000"), e.getMessage());
        assertFalse(Files.exists(file), "nothing is written for a DAG the reader would refuse");
    }

    @Test
    void theWriterRefusesANodeCountWhoseByteSizeOverflowsAnIntWithAMessage() {
        var file = dir.resolve("huge.dag");
        // 2^28 nodes of 8 bytes is 2^31 bytes: an int overflow in the old node buffer, a negative array size
        var e = assertThrows(IllegalArgumentException.class, () -> DAGSerializer.serialize(claiming(small(), 1 << 28), file));
        assertTrue(e.getMessage().contains(Integer.toString(1 << 28)), e.getMessage());
        assertFalse(Files.exists(file));
    }

    @Test
    void aDagWithinTheCeilingsIsStillWritten() throws Exception {
        var file = dir.resolve("ok.dag");
        var dag = small();
        DAGSerializer.serialize(dag, file);
        assertEquals(dag.nodeCount(), DAGDeserializer.deserialize(file).nodeCount());
    }
}
