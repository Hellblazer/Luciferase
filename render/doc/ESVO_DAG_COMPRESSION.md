# ESVO Sparse Voxel DAG Compression

**Last Updated**: 2026-12-16
**Status**: Active
**Owner**: Render module maintainers

This document describes how `DAGBuilder` turns an ESVO octree into a DAG, what the output layout is, and what the implementation does not do. It checks the code under `render/src/main/java/com/hellblazer/luciferase/esvo/dag`. API details are in `DAG_API_REFERENCE.md`; usage is in `DAG_INTEGRATION_GUIDE.md`.

## Components

```
com.hellblazer.luciferase.esvo.dag
├── DAGBuilder              build entry point; runs the phases below
├── DAGOctreeData           interface for the result
├── DAGMetadata             record of build statistics
├── HashAlgorithm           SHA256 only
├── Hasher, JavaMessageDigestHasher, DigestKey
├── CompressionStrategy     recorded in the metadata; no effect on the build
├── BuildPhase, BuildProgress
└── DAGBuildException       sealed exception hierarchy

com.hellblazer.luciferase.esvo.dag.io       DAGSerializer, DAGDeserializer
com.hellblazer.luciferase.esvo.dag.metrics  collectors, records, FileMetricsExporter
```

Other subpackages (`cache`, `config`, `pipeline`) sit above the builder: a cache of built DAGs, a memory budget, configuration, and a coordinator that holds several named octrees.

## Build phases

`DAGBuilder.build()` runs four phases over the source octree. Progress percentages are those reported to the callback.

1. Hashing (0 to 33 percent). `computeSubtreeHashes()` walks the source node indices in reverse, so children are hashed before their parents. For each node it feeds the child descriptor, the contour descriptor, and the full digest bytes of each existing child into a fresh hasher. The digest for the node is stored in `nodeDigests`. Work is linear in the node count.

2. Deduplication (33 to 66 percent). `identifyDuplicates()` maps each digest (wrapped in `DigestKey`) to a canonical node index. The first node with a digest is canonical; later nodes with the same digest are duplicates and point at the canonical node.

3. Compaction (66 to 90 percent). The builder writes only canonical nodes into a new pool and builds a child-pointer array. Every child reference in the output is an index into this pool. The output's addressing mode is `PointerAddressingMode.ABSOLUTE`.

4. Validation (90 to 100 percent), optional. `validateDAG()` checks that the pool is non-empty, every node is non-null and valid, and the root exists. A failure raises `ValidationFailedException`.

The builder is single-threaded. It has no `ForkJoinPool` or executor use in `DAGBuilder`.

## Addressing

An ESVO node stores a child pointer relative to its own position. Finding a child means adding an offset to the parent index, and far pointers handle offsets that do not fit.

The DAG output stores a child pointer into the `childPointers` array, and that array holds absolute indices into the pool. Shared subtrees can therefore be referenced from many parents. The pointer of a node is 14 bits, so it cannot be the entry itself in a large DAG: it is an offset from the base of the page of the node (`DAGOctreeData.PAGE_SHIFT` = 11, 2048 nodes to a page), and the entry where its children begin is `getPageBases()[nodeIdx >> 11] + childPtr`. The builder lays the runs of `childPointers` out in node order, so the offsets of the nodes of a page are the children of the nodes before them in the page, at most 8 * 2047 = 16376, and the page base table has one entry per page. There is no far flag in a DAG and `getFarPointers()` is empty.

Node size is unchanged: 8 bytes per node, the same `ESVONodeUnified` layout as the source. The compaction step is what differs.

## What compression changes

- The node pool shrinks from the source node count to the number of unique subtrees.
- `DAGMetadata.sharingByDepth` records, for each depth, how many subtrees were merged there.
- `DAGMetadata.compressionRatio()` is the source node count divided by the unique node count.

The ratio depends on the scene. Repeated geometry (tiles, identical blocks, uniform empty regions) compresses well; irregular geometry does not. The repository has no benchmark that establishes a typical ratio, and this document quotes none.

## Limitations

- Size ceilings (`DAGLimits`). The ceilings are in `DAGLimits`, and each is a different one. In memory, the child-pointer table is a Java array: the builder refuses a source tree that needs more than 2,147,483,631 entries. In a buffer (`nodesToByteBuffer()`, the OpenCL upload), a `ByteBuffer` holds 2,147,483,647 bytes: at most 268,435,455 nodes or 536,870,911 table entries, and past that the call throws `IllegalStateException` with the count and the limit. In a file, at most 100,000,000 nodes and 1 GiB (1,073,741,824 bytes) in all, because the reader reads the file whole: the writer refuses, before it writes anything, a DAG the reader would refuse, and the message names the count and the ceiling. A DAG of 100,000,000 nodes with the usual two entries per node is about 1.2 GB and does not fit in a file; the node pool alone is 800 MB. Measured: 20,000 voxels scattered over a 1024-cube build (31,575 unique nodes, 51,572 entries), and so do 100,000 (97,314 nodes, 197,268 entries). Memory is the limit in practice: the builder holds the source tree, the digests and the new pool at once.
- Single-threaded build. Hashing and deduplication run on one thread.
- Strategy is recorded, not used. `CONSERVATIVE`, `BALANCED`, and `AGGRESSIVE` produce the same output. The metadata field is the only place the value appears.
- One hash algorithm. `SHA256` is the only `HashAlgorithm` value.
- Peak memory. The hash array, the digest map, and the new pool are all live during the build. No measured figure for peak memory is given here.
- No incremental update. A changed source octree needs a full rebuild.
- Infrastructure-level exceptions. `OutOfMemoryException`, `BuildTimeoutException`, and `CorruptedDataException` are declared but not thrown by the builder.

## Use in rendering

`DAGOctreeData` is consumed by `DAGOpenCLRenderer` (`esvo/gpu`), which uses the DAG kernels in `src/main/resources/kernels/dag_ray_traversal.cl`. CPU traversal reads the same data through `resolveChildIndex`. See `PHASE_5_GPU_ACCELERATION_COMPLETE_GUIDE.md`.

## Tests

The DAG package has unit tests under `render/src/test/java/com/hellblazer/luciferase/esvo/dag`. The subdirectories are `cache`, `config`, `io`, `metrics`, `pipeline`, plus the top-level builder tests. Counts were not re-taken for this revision; count with `find render/src/test/java/com/hellblazer/luciferase/esvo/dag -name '*Test.java' | wc -l`.

## References

- Kämpe, Sintorn, Assarsson, "High Resolution Sparse Voxel DAGs", 2013.
- Laine and Karras, "Efficient Sparse Voxel Octrees", 2010 (the node layout this builder reads).
