/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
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
package com.hellblazer.luciferase.esvo.gpu;

import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.TreeRays;
import com.hellblazer.luciferase.esvo.dag.DAGBuilder;
import com.hellblazer.luciferase.esvo.dag.DAGOctreeData;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The trees the OpenCL kernels are refused (Luciferase-r8jrw): a child that is no node, a node with two parents or its own
 * ancestor, more levels than the kernel's stack holds, a far-pointer entry the table lacks, node indices with a gap.
 * No device is needed: {@link KernelTreeCheck} is what both renderers call before they upload.
 */
class KernelTreeCheckTest {

    /** A chain of {@code length} nodes below the root: one child in slot 0, the last a voxel. */
    private static ESVOOctreeData chain(int length) {
        var data = new ESVOOctreeData(1 << 16);
        for (int i = 0; i < length; i++) {
            data.setNode(i, new ESVONodeUnified((byte) 0, (byte) 1, false, 1, (byte) 0, 0));
        }
        data.setNode(length, new ESVONodeUnified((byte) 0xFF, (byte) 0, false, 0, (byte) 0, 0));
        data.updateStatistics();
        return data;
    }

    @Test
    void theBuilderTreesTheRenderersAreMeantForAreAccepted() {
        assertNull(KernelTreeCheck.problem(TreeRays.block(8, 24, 5)));
        assertNull(KernelTreeCheck.problem(TreeRays.block(4, 60, 6)), "a tree with far pointers");
        assertNull(KernelTreeCheck.problem(TreeRays.sphere(11f, 5)));
        assertNull(KernelTreeCheck.problem(new ESVOOctreeData(1 << 10)), "a tree of no node");
        assertNull(KernelTreeCheck.problem(chain(23)), "23 levels below the root is the deepest the format has");
    }

    @Test
    void aTreeWithMoreLevelsThanTheStackHoldsIsRefusedWithTheDepth() {
        var problem = KernelTreeCheck.problem(chain(24));
        assertNotNull(problem);
        assertTrue(problem.contains("24 levels") && problem.contains("24 frames"), problem);
        assertTrue(KernelTreeCheck.problem(chain(5_000)).contains("5000 levels"));
    }

    @Test
    void aDepthTheDataClaimsThatTheStackCannotHoldIsRefused() {
        var data = TreeRays.block(8, 24, 5);
        data.setMaxDepth(30);
        var problem = KernelTreeCheck.problem(data);
        assertNotNull(problem);
        assertTrue(problem.contains("its depth is 30 levels"), problem);
    }

    @Test
    void aChildThatIsNoNodeIsRefused() {
        var data = new ESVOOctreeData(1 << 10);
        data.setNode(0, new ESVONodeUnified((byte) 0, (byte) 3, false, 1, (byte) 0, 0));   // two children, at 1 and 2
        data.setNode(1, new ESVONodeUnified((byte) 0xFF, (byte) 0, false, 0, (byte) 0, 0));   // there is no node 2
        var problem = KernelTreeCheck.problem(data);
        assertNotNull(problem);
        assertTrue(problem.contains("1 child slots lead to no node"), problem);
    }

    @Test
    void aFarPointerEntryTheTableLacksIsRefused() {
        var data = new ESVOOctreeData(1 << 10);
        data.setNode(0, new ESVONodeUnified((byte) 0, (byte) 1, true, 4, (byte) 0, 0));
        data.setNode(1, new ESVONodeUnified((byte) 0xFF, (byte) 0, false, 0, (byte) 0, 0));
        data.setFarPointers(new int[] {1});
        var problem = KernelTreeCheck.problem(data);
        assertNotNull(problem);
        assertTrue(problem.contains("far-pointer entry outside the table of 1"), problem);
    }

    @Test
    void aNodeWithTwoParentsAndACycleAreRefused() {
        var shared = new ESVOOctreeData(1 << 10);
        shared.setNode(0, new ESVONodeUnified((byte) 0, (byte) 3, false, 1, (byte) 0, 0));     // children at 1 and 2
        shared.setNode(1, new ESVONodeUnified((byte) 0, (byte) 1, false, 2, (byte) 0, 0));     // 1 -> 3
        shared.setNode(2, new ESVONodeUnified((byte) 0, (byte) 1, false, 1, (byte) 0, 0));     // 2 -> 3
        shared.setNode(3, new ESVONodeUnified((byte) 0xFF, (byte) 0, false, 0, (byte) 0, 0));
        var problem = KernelTreeCheck.problem(shared);
        assertNotNull(problem);
        assertTrue(problem.contains("1 child slots lead to a node that another slot or an ancestor already leads to"), problem);

        var cycle = new ESVOOctreeData(1 << 10);
        cycle.setNode(0, new ESVONodeUnified((byte) 0, (byte) 1, false, 1, (byte) 0, 0));
        cycle.setNode(1, new ESVONodeUnified((byte) 0, (byte) 1, true, 0, (byte) 0, 0));
        cycle.setFarPointers(new int[] {-1});                                                   // 1 -> 0
        assertNotNull(KernelTreeCheck.problem(cycle));
    }

    @Test
    void nodeIndicesWithAGapAreRefused() {
        var data = new ESVOOctreeData(1 << 10);
        data.setNode(0, new ESVONodeUnified((byte) 0, (byte) 1, false, 2, (byte) 0, 0));
        data.setNode(2, new ESVONodeUnified((byte) 0xFF, (byte) 0, false, 0, (byte) 0, 0));
        var problem = KernelTreeCheck.problem(data);
        assertNotNull(problem);
        assertTrue(problem.contains("node indices are not 0 to 1"), problem);
    }

    /** The indices -1, 1, 2 end at count - 1 = 2, so the contiguity check alone passed them: there is no node 0. */
    @Test
    void aTreeWithNoNodeZeroIsRefusedEvenWhenTheLastIndexIsRight() {
        var data = new ESVOOctreeData(1 << 10);
        data.setNode(-1, new ESVONodeUnified((byte) 0, (byte) 1, false, 2, (byte) 0, 0));
        data.setNode(1, new ESVONodeUnified((byte) 0xFF, (byte) 0, false, 0, (byte) 0, 0));
        data.setNode(2, new ESVONodeUnified((byte) 0xFF, (byte) 0, false, 0, (byte) 0, 0));
        var problem = KernelTreeCheck.problem(data);
        assertNotNull(problem);
        assertTrue(problem.contains("no node 0"), problem);
    }

    // ---- the DAG: a node may have many parents, the child-pointer table holds node indices ----

    /** The DAG of {@code source} with its child-pointer table (getChildPointers) replaced by {@code pointers}. */
    private static DAGOctreeData withPointers(DAGOctreeData dag, int[] pointers) {
        return with(dag, "getChildPointers", pointers);
    }

    /** The DAG with the table {@code getter} returns replaced. */
    private static DAGOctreeData with(DAGOctreeData dag, String getter, int[] pointers) {
        return (DAGOctreeData) Proxy.newProxyInstance(KernelTreeCheckTest.class.getClassLoader(), new Class<?>[] {DAGOctreeData.class},
                                                      (proxy, method, args) -> {
                                                          if (method.getName().equals(getter)) {
                                                              return pointers;
                                                          }
                                                          try {
                                                              return method.invoke(dag, args);
                                                          } catch (java.lang.reflect.InvocationTargetException e) {
                                                              throw e.getCause();
                                                          }
                                                      });
    }

    @Test
    void aDagThatSharesNodesIsAcceptedAndOneWithABadTableIsNot() {
        var dag = DAGBuilder.from(TreeRays.block(4, 60, 6)).build();
        assertNull(KernelTreeCheck.problem(dag), "a built DAG, whose nodes have many parents");
        var table = dag.getChildPointers();
        assertTrue(table.length > 2);

        var outside = table.clone();
        outside[1] = dag.nodeCount() + 7;
        assertTrue(KernelTreeCheck.problem(withPointers(dag, outside)).contains("leads to node " + (dag.nodeCount() + 7)));

        var cycle = table.clone();
        for (int i = 0; i < cycle.length; i++) {
            cycle[i] = 0;                       // every child is the root
        }
        assertTrue(KernelTreeCheck.problem(withPointers(dag, cycle)).contains("own ancestor"));

        var shortTable = java.util.Arrays.copyOf(table, table.length - 1);
        assertTrue(KernelTreeCheck.problem(withPointers(dag, shortTable)).contains("child-pointer entry"));
    }

    /** A DAG of many pages: accepted; a page base table that is short, or one whose base is past the child-pointer table, is not; nor is a far flag. */
    @Test
    void aDagWithManyPagesIsAcceptedAndOneWithAWrongPageBaseTableIsNot() {
        var voxels = com.hellblazer.luciferase.esvo.dag.io.DAGFileChildPointersTest.scattered(20000, 10, 5);
        ESVOOctreeData source;
        try (var builder = new com.hellblazer.luciferase.esvo.core.OctreeBuilder(10)) {
            source = builder.buildFromVoxels(voxels, 10);
        }
        var dag = DAGBuilder.from(source).build();
        var bases = dag.getPageBases();
        assertTrue(bases.length > 10, "pages " + bases.length);
        assertNull(KernelTreeCheck.problem(dag), "a built DAG of many pages");

        var shortTable = java.util.Arrays.copyOf(bases, bases.length - 1);
        var problem = KernelTreeCheck.problem(with(dag, "getPageBases", shortTable));
        assertNotNull(problem);
        assertTrue(problem.contains("page base table has " + shortTable.length), problem);

        var beyond = bases.clone();
        beyond[1] = dag.getChildPointers().length;       // the nodes of page 1 begin after the last entry of the child-pointer table
        problem = KernelTreeCheck.problem(with(dag, "getPageBases", beyond));
        assertNotNull(problem);
        assertTrue(problem.contains("child-pointer entry"), problem);

        var far = dag.nodes().clone();
        far[1] = new ESVONodeUnified(far[1].getChildDescriptor() | (1 << 16), far[1].getContourDescriptor());
        problem = KernelTreeCheck.problem(new com.hellblazer.luciferase.esvo.dag.DAGOctreeDataImpl(far, dag.getChildPointers(), bases, dag.getMetadata()));
        assertNotNull(problem);
        assertTrue(problem.contains("far flag"), problem);
    }

    @Test
    void aDagOfAChainTooDeepForTheStackIsRefused() {
        var dag = DAGBuilder.from(chain(24)).build();
        var problem = KernelTreeCheck.problem(dag);
        assertNotNull(problem);
        assertTrue(problem.contains("24 levels"), problem);
        assertNull(KernelTreeCheck.problem(DAGBuilder.from(chain(23)).build()));
    }
}
