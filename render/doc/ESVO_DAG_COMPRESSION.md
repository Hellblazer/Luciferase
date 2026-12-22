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

The DAG output stores a child pointer into the `childPointers` array, and that array holds absolute indices into the pool. Shared subtrees can therefore be referenced from many parents. The pointer of a node is 14 bits, so a node whose children begin at entry 16384 or later of `childPointers` takes the far flag, as an ESVO node does, and its pointer indexes the far table (`getFarPointers()`), which holds the entry. The far table holds absolute entries, not relative offsets as in the ESVO tree: the children of a DAG node are not near it, so no offset is small, and every node whose children begin beyond entry 16383 needs an entry of its own. That caps a DAG at 16384 nodes with a direct pointer plus 16384 with a far one (32768 unique internal nodes); the builder refuses a source tree that needs more.

Node size is unchanged: 8 bytes per node, the same `ESVONodeUnified` layout as the source. The compaction step is what differs.

## What compression changes

- The node pool shrinks from the source node count to the number of unique subtrees.
- `DAGMetadata.sharingByDepth` records, for each depth, how many subtrees were merged there.
- `DAGMetadata.compressionRatio()` is the source node count divided by the unique node count.

The ratio depends on the scene. Repeated geometry (tiles, identical blocks, uniform empty regions) compresses well; irregular geometry does not. The repository has no benchmark that establishes a typical ratio, and this document quotes none.

## Limitations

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
