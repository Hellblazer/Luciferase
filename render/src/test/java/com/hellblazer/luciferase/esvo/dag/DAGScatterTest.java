package com.hellblazer.luciferase.esvo.dag;

import com.hellblazer.luciferase.esvo.dag.io.DAGDeserializer;
import com.hellblazer.luciferase.esvo.dag.io.DAGFileChildPointersTest;
import com.hellblazer.luciferase.esvo.dag.io.DAGSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A tree that shares little is a DAG too, whatever its size (Luciferase-r8jrw). The child pointer of a node is 14 bits, so
 * the first scheme (the entry itself below 16384, a far table of 16384 entries beyond) refused a scatter of about 16,000
 * voxels in a cube of 1024; the nodes of a page take their pointer from the base of the page, which has no such ceiling.
 * Each case builds the DAG, decodes its voxels through {@code resolveChildIndex}, casts rays through it against the tree
 * it was built from, writes it, reads it back and does both again.
 */
class DAGScatterTest {

    @TempDir
    Path dir;

    private void check(int count, long seed) throws IOException {
        var voxels = DAGFileChildPointersTest.scattered(count, 10, seed);
        var source = DAGBuilderTreeTest.tree(voxels, 10);
        var dag = DAGBuilder.from(source).build();
        System.out.printf("DAG_SCATTER %d voxels in a cube of 1024: %d nodes, %d table entries, %d pages%n", count, dag.nodes().length,
                          dag.getChildPointers().length, dag.getPageBases().length);
        int maxOffset = 0;
        for (var node : dag.nodes()) {
            maxOffset = Math.max(maxOffset, node.getChildPtr());
            assertTrue(!node.isFar(), "no node has the far flag");
        }
        assertTrue(maxOffset <= DAGOctreeData.MAX_PAGE_OFFSET, "the largest offset in a page " + maxOffset);
        assertTrue(dag.getChildPointers().length > (1 << 15), "more entries than a pointer and a far table address: " + dag.getChildPointers().length);
        var expected = new HashSet<>(voxels);
        assertEquals(expected, DAGBuilderTreeTest.decode(dag, 10), "the DAG decodes to the voxels the tree was built from");
        DAGBuilderTreeTest.sameRays(source, dag, 2000, 11L, 50, voxels, 10);

        var file = dir.resolve("scatter-" + count + ".dag");
        DAGSerializer.serialize(dag, file);
        var loaded = DAGDeserializer.deserialize(file);
        assertEquals(dag.getChildPointers().length, loaded.getChildPointers().length, "entries after the round trip");
        assertEquals(expected, DAGBuilderTreeTest.decode(loaded, 10), "the loaded DAG decodes to the same voxels");
        DAGBuilderTreeTest.sameRays(source, loaded, 2000, 12L, 50, voxels, 10);
    }

    @Test
    void twentyThousandScatteredVoxelsBuildRoundTripAndAreRead() throws IOException {
        check(20_000, 5);
    }

    @Test
    void oneHundredThousandScatteredVoxelsBuildRoundTripAndAreRead() throws IOException {
        check(100_000, 7);
    }

    /**
     * The page of the node matters: on a DAG of more than 2048 nodes the same node with the index of a node of another page
     * resolves to another child (or to no entry), so a reader that passed a wrong {@code parentIdx} would read the wrong tree.
     */
    @Test
    void theChildOfANodeIsFoundThroughThePageOfItsIndex() {
        var voxels = DAGFileChildPointersTest.scattered(20_000, 10, 5);
        var dag = DAGBuilder.from(DAGBuilderTreeTest.tree(voxels, 10)).build();
        assertTrue(dag.nodeCount() > 2 * DAGOctreeData.NODES_PER_PAGE, "more than two pages: " + dag.nodeCount());
        int checked = 0;
        for (int index = DAGOctreeData.NODES_PER_PAGE; index < dag.nodeCount() && checked < 500; index++) {
            var node = dag.getNode(index);
            if (node.getChildMask() == 0) {
                continue;
            }
            int slot = Integer.numberOfTrailingZeros(node.getChildMask());
            int right = dag.resolveChildIndex(index, node, slot);
            int wrongIndex = index % DAGOctreeData.NODES_PER_PAGE;           // the same offset in page 0
            int wrong;
            try {
                wrong = dag.resolveChildIndex(wrongIndex, node, slot);
            } catch (IndexOutOfBoundsException e) {
                wrong = -1;
            }
            assertTrue(wrong != right, "node " + index + " with the index " + wrongIndex + " of page 0 resolves to the same child " + right);
            checked++;
        }
        assertTrue(checked >= 100, "nodes checked: " + checked);
    }
}
