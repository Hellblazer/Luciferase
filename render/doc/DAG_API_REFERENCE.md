# DAG Compression API Reference

**Last Updated**: 2026-12-16
**Status**: Active
**Owner**: Render module maintainers

Signatures in this file were checked against `render/src/main/java/com/hellblazer/luciferase/esvo/dag` on 2026-12-16. The package has 12 top-level files, `io` has 3 (`DAGSerializer`, `DAGDeserializer`, `DAGFormatException`), `metrics` has 6, `cache` has 5, `config` has 5, and `pipeline` has 6.

## Package layout

```
com.hellblazer.luciferase.esvo.dag
├── DAGBuilder                 builder; entry point
├── DAGOctreeData              interface for a compressed DAG
├── DAGMetadata                record of build statistics
├── BuildProgress              progress callback payload
├── BuildPhase                 enum: HASHING, DEDUPLICATION, COMPACTION, VALIDATION, COMPLETE
├── HashAlgorithm              enum (SHA256 only)
├── CompressionStrategy        enum (CONSERVATIVE, BALANCED, AGGRESSIVE)
├── DAGBuildException          sealed exception hierarchy
└── CompressionEstimate, DigestKey, Hasher, JavaMessageDigestHasher
com.hellblazer.luciferase.esvo.dag.io
├── DAGSerializer              static serialize(DAGOctreeData, Path)
├── DAGDeserializer            static deserialize(Path)
└── DAGFormatException
com.hellblazer.luciferase.esvo.dag.metrics
├── CompressionMetrics         record
├── CompressionMetricsCollector
├── CacheMetrics               record
├── CacheMetricsCollector
├── MetricsExporter            interface; nested MetricsExportException
└── FileMetricsExporter        CSV and JSON file output
```

`cache`, `config` and `pipeline` hold the cache, memory budget, compression configuration, and `ESVOCompressionCoordinator`. They are not described here.

## DAGBuilder

Fluent builder. Not safe to share between threads: the builder holds per-build state.

```java
public static DAGBuilder from(ESVOOctreeData source)
```

Throws `DAGBuildException.InvalidInputException` if `source` is null.

```java
public DAGBuilder withHashAlgorithm(HashAlgorithm algorithm)
```

Default `HashAlgorithm.SHA256`.

```java
public DAGBuilder withCompressionStrategy(CompressionStrategy strategy)
```

Default `CompressionStrategy.BALANCED`. A null argument also selects `BALANCED`. The build records the chosen strategy in `DAGMetadata` but runs the same algorithm for every value.

```java
public DAGBuilder withProgressCallback(Consumer<BuildProgress> callback)
```

Null disables the callback.

```java
public DAGBuilder withValidation(boolean validate)
```

Default `true`. Validation checks that the node pool is non-empty, has no null or invalid nodes, and has a root.

```java
public DAGOctreeData build()
```

Throws:

- `DAGBuildException.InvalidInputException` if the source has no nodes.
- `DAGBuildException.ValidationFailedException` if validation fails.

Example:

```java
var dag = DAGBuilder.from(octree)
    .withHashAlgorithm(HashAlgorithm.SHA256)
    .withValidation(true)
    .build();
```

## Progress reporting

`BuildProgress(BuildPhase phase, int percentComplete)` is a record. `BuildProgress.of(phase, percent)` clamps the percentage to 0 through 100.

Phases, in the order the builder reports them:

| Phase | Reported percentages | Work |
|-------|----------------------|------|
| `HASHING` | 0, 33 | subtree hashes, bottom-up |
| `DEDUPLICATION` | 33, 66 | canonical node map |
| `COMPACTION` | 66, 90 | compacted node pool and child pointers |
| `VALIDATION` | 90, 100 | only when validation is enabled |
| `COMPLETE` | 100 | final report |

## DAGOctreeData

```java
public interface DAGOctreeData extends CompressibleOctreeData
```

Declares:

```java
DAGMetadata getMetadata();
float getCompressionRatio();
int[] getChildPointers();   // the node indices the children of a node are read from
int[] getPageBases();       // for each page of 2048 nodes, the entry of getChildPointers() where the run of its first node begins
```

and defaults `getAddressingMode()` to `PointerAddressingMode.ABSOLUTE`. The rest of the surface comes from `SparseVoxelData`: `nodes()`, `nodeCount()`, `leafCount()`, `internalCount()`, `maxDepth()`, `getContours()`, `nodesToByteBuffer()` and `getCoordinateSpace()`.

The children of the node at index `n` begin at entry `start = getPageBases()[n >> DAGOctreeData.PAGE_SHIFT] + childPtr` of the child-pointer table, where `childPtr` is the 14-bit pointer of the node: an offset within its page of `DAGOctreeData.NODES_PER_PAGE` (2048) nodes. The child in slot `s` is `getChildPointers()[start + popcount(childMask & ((1 << s) - 1))]`. `resolveChildIndex(int parentIdx, ESVONodeUnified node, int octant)` does this and returns the index of a child in the compacted node array; `parentIdx` is the index of `node`, which the page needs (it was ignored before this change). It throws `IndexOutOfBoundsException` for an octant outside 0 through 7, a page the page base table lacks, or an entry outside the child-pointer table. `DAGOctreeData.childEntry(nodeIdx, node, octant, pageBases)` and `firstEntry(nodeIdx, node, pageBases)` give the entry.

**Changed in this release (Luciferase-r8jrw).** `getFarPointers()` used to return the child-pointer table for a DAG (it was repurposed); it now returns an empty array, because a DAG has no far flag, and `getChildPointers()` and `getPageBases()` are new abstract methods, so an implementation of `DAGOctreeData` outside this repository must add them. `resolveChildPtr(node)` and `farPointerCount()` of `SparseVoxelData` cannot answer for a DAG from a node alone: the first throws `UnsupportedOperationException`, the second returns 0. DAG files of version 1 must be rebuilt (see Serialization).

The ceilings are in `DAGLimits`, and each is a different one. In memory, the child-pointer table is a Java array: the builder refuses a source tree that needs more than 2,147,483,631 entries. In a buffer (`nodesToByteBuffer()`, the OpenCL upload), a `ByteBuffer` holds 2,147,483,647 bytes: at most 268,435,455 nodes or 536,870,911 table entries, and past that the call throws `IllegalStateException` with the count and the limit. In a file, at most 100,000,000 nodes and 1 GiB (1,073,741,824 bytes) in all, because the reader reads the file whole: the writer refuses, before it writes anything, a DAG the reader would refuse, and the message names the count and the ceiling. A DAG of 100,000,000 nodes with the usual two entries per node is about 1.2 GB and does not fit in a file; the node pool alone is 800 MB. Measured: 20000 voxels scattered over a 1024-cube (a tree that shares little) give 31575 unique nodes and 51572 child-pointer entries in 16 pages, and 100000 give 97314 nodes, 197268 entries and 48 pages. Before the page base table the builder refused such a scatter at about 16000 voxels (and, before the far table, at a number not measured).

The implementation returned by `build()` and by `DAGDeserializer` is the public class `DAGOctreeDataImpl`. Callers use the interface.

## DAGMetadata

```java
public record DAGMetadata(
    int uniqueNodeCount,
    int originalNodeCount,
    int maxDepth,
    int sharedSubtreeCount,
    Map<Integer, Integer> sharingByDepth,
    Duration buildTime,
    HashAlgorithm hashAlgorithm,
    CompressionStrategy strategy,
    long sourceHash
)
```

Methods:

- `float compressionRatio()`: `originalNodeCount / uniqueNodeCount`, or `1.0f` when `uniqueNodeCount` is 0.
- `float compressionPercent()`: `100 * (1 - unique / original)`, or `0` when `originalNodeCount` is 0.
- `long memorySavedBytes()`: `(originalNodeCount - uniqueNodeCount) * 8`. The 8 is the node size in bytes.

`sharingByDepth` gives per-level sharing counts.

## Enumerations

```java
public enum HashAlgorithm { SHA256; public Hasher createHasher(); }
```

`toString()` returns `"SHA-256"`. There is no XXHASH64 value in this revision.

```java
public enum CompressionStrategy { CONSERVATIVE, BALANCED, AGGRESSIVE }
```

```java
public enum BuildPhase { HASHING, DEDUPLICATION, COMPACTION, VALIDATION, COMPLETE }
```

## Exceptions

`DAGBuildException` is a `sealed` class extending `RuntimeException`. Its permitted subclasses:

| Class | Thrown by | Extra accessors |
|-------|-----------|-----------------|
| `InvalidInputException` | `DAGBuilder.from` (null source), `build()` (no nodes) | none |
| `ValidationFailedException` | `DAGBuilder.build()` when validation fails | none |
| `MemoryBudgetExceededException` | `cache/pipeline` path in `DAGPipelineAdapter` | `getBudgetBytes()`, `getEstimatedBytes()` |
| `OutOfMemoryException` | no call site in `esvo/dag` as of 2026-12-16 | `getRequiredBytes()`, `getAvailableBytes()` |
| `BuildTimeoutException` | no call site in `esvo/dag` as of 2026-12-16 | none |
| `CorruptedDataException` | no call site in `esvo/dag` as of 2026-12-16 | none |

The last three are declared and can be constructed, but nothing in the module throws them yet. There is no `HashCollisionException`.

`DAGBuilder.build()` throws `InvalidInputException` when the child-pointer table would pass `DAGLimits.MAX_BUILD_TABLE_ENTRIES` (2,147,483,631) entries, and `ValidationFailedException` when the run of a node would begin more than 16383 entries after the base of its page (cannot happen: the largest offset is 8 * 2047 = 16376). New with the page scheme, from outside the builder:

| Exception | Thrown by | When |
|-----------|-----------|------|
| `DAGFormatException` (runtime) | `DAGDeserializer.deserialize` | a file of version 1, or of a version 2 draft written before the page base table (page shift 0), or of another page shift: the message says to rebuild the DAG and write it again; a file over 1 GiB; a node count over 100,000,000; trailing bytes; a table or node pool the file is too short for; a page base table of another length than the nodes need |
| `IllegalArgumentException` | `DAGSerializer.serialize` | a DAG the reader would refuse for its size (more than 100,000,000 nodes, or a file over 1 GiB), or whose nodes and tables do not make a DAG; nothing is written |
| `IllegalStateException` | `DAGOctreeData.nodesToByteBuffer()`, the OpenCL upload | a buffer of more than 268,435,455 nodes or 536,870,911 table entries (`DAGLimits`) |
| `UnsupportedOperationException` | `resolveChildPtr(node)` | any call on a DAG: use `resolveChildIndex(parentIdx, node, octant)` |

## Serialization

```java
// io.DAGSerializer
public static void serialize(DAGOctreeData dag, Path file) throws IOException

// io.DAGDeserializer
public static DAGOctreeData deserialize(Path file) throws IOException
```

File layout, little-endian:

- 32-byte header: magic `0x44414721` ("DAG!"), version 2, hash algorithm ordinal, strategy ordinal, the page shift (11), node count, original node count, max depth, shared subtree count, build time in milliseconds, source hash.
- Node pool, 8 bytes per node.
- Child-pointer table: entry count, then the entries, 4 bytes each.
- Page base table: entry count (one per page of 2048 nodes), then the entries, 4 bytes each.
- JSON metadata section, length-prefixed.

Version 1 held no child-pointer table, so a version 1 file read back with each node's pointer taken as the index of its first child, which is wrong for every DAG the builder makes. The reader refuses version 1 files (rebuild and write the DAG again: the table is not in the file, so there is no converter) and the writer writes version 2. The reader also refuses a file of more than 1 GiB (it reads the file whole) and bytes after the metadata. The writer refuses a DAG whose tables and nodes do not make a DAG (`IllegalArgumentException`), and the reader checks the same before it returns one. `DAGFormatException` (a `RuntimeException`) is thrown for a malformed file, a child that is no node, a page base outside the child-pointer table, a node with the far flag, or a cycle.

## Metrics

### CompressionMetrics

```java
public record CompressionMetrics(int compressedNodeCount, int sourceNodeCount,
                                 int uniqueInternalNodes, int uniqueLeafNodes,
                                 Duration buildTime, long timestamp)
```

Methods: `compressionRatio()`, `compressionPercent()`, `memorySavedBytes()` (8 bytes per node), `memorySavedPercent()`, and `strategy()`, which returns the constant `"HASH_BASED"`.

### CompressionMetricsCollector

```java
public CompressionMetricsCollector()
public CompressionMetricsCollector(Clock clock)
public void setClock(Clock clock)
public void recordCompression(SparseVoxelData source, DAGOctreeData result)
public CompressionSummary getSummary()
public List<CompressionMetrics> getAllMetrics()   // copy
public void reset()
```

`recordCompression` throws `NullPointerException` for a null argument. It takes the timestamp from the injected `Clock`. `CompressionSummary` is a record nested in the collector: `(int totalCompressions, long totalTimeMs, double averageTimeMs, long minTimeMs, long maxTimeMs)`. An empty collector returns zeros.

The collector guards its list with a `ReentrantLock` and a synchronized list. It is safe to share.

### CacheMetrics and CacheMetricsCollector

```java
public record CacheMetrics(long hitCount, long missCount, long evictionCount)
float hitRate()   // hits / (hits + misses), 0 when there were no lookups

public class CacheMetricsCollector
void recordHit(); void recordMiss(); void recordEviction();
CacheMetrics getMetrics(); void reset();
```

The counters are `AtomicLong`. The collector is safe to share.

### MetricsExporter and FileMetricsExporter

```java
public interface MetricsExporter extends AutoCloseable {
    void exportCompression(CompressionMetrics metrics);
    void exportCache(CacheMetrics metrics);
    @Override void close();
}

public class FileMetricsExporter implements MetricsExporter {
    public FileMetricsExporter(Path outputPath, Format format)   // Format.CSV or Format.JSON
}
```

- CSV: the header is written on the first compression export. Columns: `timestamp,sourceNodeCount,compressedNodeCount,uniqueInternalNodes,uniqueLeafNodes,compressionRatio,compressionPercent,memorySavedBytes,buildTimeMs`.
- JSON: the file holds one array. `[` is written at construction and `]` at `close()`.
- I/O errors are logged as warnings, not thrown. Calling an export after `close()` throws `IllegalStateException`. `close()` is idempotent.
- `MetricsExporter.MetricsExportException` exists and is declared on the interface, but `FileMetricsExporter` does not throw it.

Usage:

```java
try (var exporter = new FileMetricsExporter(Path.of("metrics.csv"), FileMetricsExporter.Format.CSV)) {
    exporter.exportCompression(metrics);
}
```

## Thread safety

| Type | Mechanism |
|------|-----------|
| `DAGBuilder` | none; one builder per build |
| `DAGOctreeData` implementations | fields are `final`; no setters in `DAGBuilder.DAGOctreeDataImpl` |
| `DAGMetadata`, `CompressionMetrics`, `CacheMetrics`, `BuildProgress` | records |
| `CompressionMetricsCollector` | `ReentrantLock` plus synchronized list |
| `CacheMetricsCollector` | `AtomicLong` |
| `FileMetricsExporter` | `ReentrantLock` |

