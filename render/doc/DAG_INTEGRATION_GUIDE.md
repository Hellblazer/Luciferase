# DAG Compression Integration Guide

**Last Updated**: 2026-12-16
**Status**: Active
**Owner**: Render module maintainers

This guide covers building a DAG from an ESVO octree, choosing options, measuring the result, and saving or loading it. Types and signatures are in `DAG_API_REFERENCE.md`. The algorithm is in `ESVO_DAG_COMPRESSION.md`.

## What the DAG build does

`DAGBuilder` takes an `ESVOOctreeData` and returns a `DAGOctreeData`. Subtrees with identical content are hashed, one copy is kept, and every reference to a duplicate points at the kept copy. The result uses absolute addressing: a child is found through a pointer array, not a relative offset. Shaders and CPU traversal read it through `DAGOctreeData.resolveChildIndex`.

Size. The child pointer of a node is 14 bits and is an offset from the base of the page of 2048 nodes the node is in (`getPageBases()`), so the child-pointer table is not limited by the pointer; there is no far flag in a DAG. The limits are those of the array, the buffer and the file (`DAGLimits`). In memory, the child-pointer table is a Java array: the builder refuses a source tree that needs more than 2,147,483,631 entries. In a buffer (`nodesToByteBuffer()`, the OpenCL upload), a `ByteBuffer` holds 2,147,483,647 bytes: at most 268,435,455 nodes or 536,870,911 table entries, and past that the call throws `IllegalStateException` with the count and the limit. In a file, at most 100,000,000 nodes and 1 GiB (1,073,741,824 bytes) in all, because the reader reads the file whole: the writer refuses, before it writes anything, a DAG the reader would refuse, and the message names the count and the ceiling. A DAG of 100,000,000 nodes with the usual two entries per node is about 1.2 GB and does not fit in a file; the node pool alone is 800 MB. A DAG of 100,000 scattered voxels in a 1024-cube (97,314 unique nodes, 197,268 entries) builds, writes, reads back and renders. Pass the index of the node as `parentIdx` to `resolveChildIndex`: the page of the node is found from it. A `.dag` file of version 1 is refused by the reader and must be rebuilt; a file of more than 1 GiB is refused too.

The compression ratio depends on how much identical structure the scene contains. This guide gives no typical ratio. Measure your own data with the metrics classes below.

## Quick start

```java
import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.dag.DAGBuilder;

ESVOOctreeData svo = loadYourOctree();     // from OctreeBuilder or a saved file

var dag = DAGBuilder.from(svo).build();

System.out.printf("Compression ratio: %.2f%n", dag.getCompressionRatio());
System.out.printf("Bytes saved (estimate): %d%n", dag.getMetadata().memorySavedBytes());
```

`memorySavedBytes()` multiplies the removed node count by 8, the node size.

## Options

```java
var dag = DAGBuilder.from(svo)
    .withHashAlgorithm(HashAlgorithm.SHA256)                  // the only value
    .withCompressionStrategy(CompressionStrategy.BALANCED)    // default
    .withProgressCallback(p -> System.out.println(p.phase() + " " + p.percentComplete()))
    .withValidation(true)                                     // default
    .build();
```

- Hash algorithm. `SHA256` is the only value. Its `toString()` is `"SHA-256"`.
- Compression strategy. `CONSERVATIVE`, `BALANCED`, and `AGGRESSIVE` are accepted and stored in the metadata. The build runs the same algorithm for each, so the choice has no effect on the output or on timing today.
- Progress callback. Receives `BuildProgress` records. See `DAG_API_REFERENCE.md` for the phase boundaries.
- Validation. On by default. It checks the node pool after the build and adds a validation phase. Turn it off only when you have checked the source.

## Failure cases

| Exception | Cause | Action |
|-----------|-------|--------|
| `InvalidInputException` | source is null, or has no nodes | check the source before `DAGBuilder.from` |
| `ValidationFailedException` | the built pool has a null or invalid node, or no root | the source is probably malformed; inspect it, or rebuild with validation off to see the output |
| `MemoryBudgetExceededException` | raised by `DAGPipelineAdapter` when a budget is set | raise the budget or compress a smaller scene |

The builder holds state for the whole build. A large source needs a heap that fits the hash and map state. The module does not publish a memory formula; measure with your scene and the JVM's heap settings.

## Metrics

### Compression metrics

```java
import com.hellblazer.luciferase.esvo.dag.metrics.CompressionMetricsCollector;

var collector = new CompressionMetricsCollector();
for (var svo : octrees) {
    var dag = DAGBuilder.from(svo).build();
    collector.recordCompression(svo, dag);
}

var summary = collector.getSummary();
System.out.printf("Compressions: %d%n", summary.totalCompressions());
System.out.printf("Build time: avg %.2f ms, min %d ms, max %d ms%n",
    summary.averageTimeMs(), summary.minTimeMs(), summary.maxTimeMs());
```

The collector takes its timestamp from an injected `Clock`. Tests should set a fixed clock with `setClock`.

### Cache metrics

For code that keeps DAGs in a cache:

```java
import com.hellblazer.luciferase.esvo.dag.metrics.CacheMetricsCollector;

var cache = new CacheMetricsCollector();
cache.recordHit();
cache.recordMiss();
cache.recordEviction();

var m = cache.getMetrics();
System.out.printf("Hit rate: %.1f%%%n", m.hitRate() * 100);
```

### Export

```java
import com.hellblazer.luciferase.esvo.dag.metrics.FileMetricsExporter;
import java.nio.file.Path;

try (var exporter = new FileMetricsExporter(Path.of("metrics.csv"),
                                           FileMetricsExporter.Format.CSV)) {
    exporter.exportCompression(metrics);   // CompressionMetrics
    exporter.exportCache(cacheMetrics);    // CacheMetrics
}
```

CSV writes a header on the first compression row. JSON writes one array, closed on `close()`. Errors while writing are logged, not thrown. See `DAG_API_REFERENCE.md` for the column list.

## Saving and loading

```java
import com.hellblazer.luciferase.esvo.dag.io.DAGDeserializer;
import com.hellblazer.luciferase.esvo.dag.io.DAGSerializer;

DAGSerializer.serialize(dag, Path.of("scene.dag"));

var loaded = DAGDeserializer.deserialize(Path.of("scene.dag"));
System.out.printf("Loaded: %d nodes, ratio %.2f%n",
    loaded.nodeCount(), loaded.getCompressionRatio());
```

The file has a 32-byte little-endian header, the node pool, and a JSON metadata section. The header carries the hash algorithm, strategy, node counts, max depth, build time, and source hash, so a loaded DAG keeps its metadata. Malformed files raise `DAGFormatException`.

There is no byte-array form of the serializer. To send a DAG over a socket, write the file and send its bytes.

## Parallel builds

Each `DAGBuilder` holds its own state, so separate builders on separate octrees can run on separate threads. Do not share one builder between threads, and do not change a source octree while it is being built.

```java
var dags = octrees.parallelStream()
    .map(svo -> DAGBuilder.from(svo).withValidation(false).build())
    .toList();
```

Turning validation off saves the validation pass. It is not measured here; decide from your own timings.

## GPU upload

`DAGOctreeData` exposes the node pool as a `ByteBuffer` through `nodesToByteBuffer()`. The shader side needs absolute addressing, so use the DAG kernels (`rayTraverseDAG`, `rayTraverseDAGBatch` in `dag_ray_traversal.cl`) and not the ESVO relative-addressing kernel. See `PHASE_5_GPU_ACCELERATION_COMPLETE_GUIDE.md`.

## Troubleshooting

**`InvalidInputException: Source octree is empty (no nodes)`**
The octree has no nodes. Check `svo.nodeCount() > 0` before building.

**`ValidationFailedException`**
The builder found a null node, an invalid node, or no root in the output. Check the source octree for the same problem.

**Ratio is close to 1.0**
The scene has little repeated structure. The DAG cannot share what is not identical.

**Out of memory during build**
Raise the JVM heap (`-Xmx`) or split the scene into smaller octrees. The module has no streaming build.

## Related

- `DAG_API_REFERENCE.md`: types, methods, exceptions
- `ESVO_DAG_COMPRESSION.md`: how the build works
- `PHASE_5_GPU_ACCELERATION_COMPLETE_GUIDE.md`: GPU rendering
