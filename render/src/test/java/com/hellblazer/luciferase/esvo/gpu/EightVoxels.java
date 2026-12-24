package com.hellblazer.luciferase.esvo.gpu;

import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.ESVORay;
import com.hellblazer.luciferase.esvo.core.ESVOTraversal;
import com.hellblazer.luciferase.sparse.gpu.AbstractOpenCLRenderer;

import javax.vecmath.Vector3f;
import java.lang.reflect.Field;
import java.nio.FloatBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A root with eight voxel children, and the check that a DAG renderer draws the DAG of it.
 *
 * <p>The kernel draws a node with no children only when its leaf mask is 0xFF, and the CPU reader takes the leaf from the
 * parent's mask, as {@code OctreeBuilder} writes both. A tree without them is empty, and a test that only uploads it
 * cannot tell (Luciferase-8znoq.71).
 */
public final class EightVoxels {
    /** Fewest pixels the reader must hit, and fewest it must miss, for the comparison to say something. */
    private static final int MIN_PIXELS = 1_000;
    /** The reader's t of a ray runs from 0 to 1 along this much of the unit direction. */
    private static final float SPAN = 8.0f;

    private EightVoxels() {
    }

    /** The tree to upload. */
    public static ESVOOctreeData tree() {
        return voxels();
    }

    /**
     * Render one frame of the uploaded DAG of {@link #tree()} and require the pixels lit to be the pixels the CPU reader
     * of the tree hits. The camera stands far enough off that some pixels miss, so a render that lights every pixel fails
     * too.
     */
    public static void assertDrawn(DAGOpenCLRenderer renderer) throws ReflectiveOperationException {
        renderer.renderFrame(new Vector3f(2.75f, 2.35f, 1.95f), new Vector3f(0.5f, 0.5f, 0.5f), 40.0f);
        Field field = AbstractOpenCLRenderer.class.getDeclaredField("cpuRayBuffer");
        field.setAccessible(true);
        var rays = (FloatBuffer) field.get(renderer);
        var results = renderer.getResultBufferForTesting();
        var reader = ESVOTraversal.Tree.of(voxels());
        int pixels = renderer.getFrameWidth() * renderer.getFrameHeight();
        int readerHits = 0, lit = 0, differ = 0;
        for (int i = 0; i < pixels; i++) {
            int b = i * 8;
            var hit = ESVOTraversal.castRay(new ESVORay(rays.get(b), rays.get(b + 1), rays.get(b + 2),
                                                        rays.get(b + 3) * SPAN, rays.get(b + 4) * SPAN,
                                                        rays.get(b + 5) * SPAN), reader);
            boolean drawn = results.get(i * 4 + 3) >= 0;
            readerHits += hit.hit ? 1 : 0;
            lit += drawn ? 1 : 0;
            differ += hit.hit != drawn ? 1 : 0;
        }
        var counts = "the kernel lights " + lit + " pixels, the reader hits " + readerHits;
        assertTrue(readerHits >= MIN_PIXELS && pixels - readerHits >= MIN_PIXELS, counts + " of " + pixels);
        assertEquals(0, differ, counts + "; pixels they disagree on");
    }

    private static ESVOOctreeData voxels() {
        var octree = new ESVOOctreeData(1024);
        var root = new ESVONodeUnified();
        root.setValid(true);
        root.setChildMask(0xFF);
        root.setLeafMask(0xFF);
        root.setChildPtr(1);
        octree.setNode(0, root);
        for (int i = 0; i < 8; i++) {
            var leaf = new ESVONodeUnified();
            leaf.setValid(true);
            leaf.setChildMask(0);
            leaf.setLeafMask(0xFF);
            octree.setNode(1 + i, leaf);
        }
        return octree;
    }
}
