# Performance Metrics Master Reference

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

**Purpose**: The single place for lucien performance figures. Other documents link here instead of copying numbers.

**Rule for every figure**: each figure below names its source (benchmark class or test, in the tree) and the date it
was recorded. A figure whose source is not in the tree is marked as unverified. Nothing here was re-measured for this
revision; the dates tell you how old each figure is. Code changes after a run can invalidate the run.

## Source status

| Section | Source | Recorded | Status |
|---------|--------|----------|--------|
| Four-way index comparison | `lucien/src/test/java/com/hellblazer/luciferase/lucien/benchmark/FourWaySpatialIndexBenchmark.java` | 2025-12-25 | Source exists |
| Octree, Tetree, Prism comparison | `.../benchmark/OctreeVsTetreeVsPrismBenchmark.java` | 2025-08-03 | Source exists; run predates the 2025-07-11 and later code changes |
| PyramidKey vs MortonKey | `.../benchmark/PyramidKeyVsMortonKeyBenchmark.java` | 2026-05-30 | Source exists |
| Morton encoding baseline | `.../benchmark/baseline/MortonEncodingBaselineBenchmark.java` | 2025-12-08 | Source exists; no numbers recorded |
| Ray traversal, contour memory, rendering baselines | none | 2025-12-08 | Source does not exist in the tree; no numbers recorded |
| 12-DOP containment | none named | 2026-03 | Unverified; no benchmark class named |
| AABT traversal | none named | undated | Unverified |
| k-NN cache and concurrency | none named | 2025-12-06 | Invalid: produced by a cache that returned other points' answers (note of 2026-12-22) |
| Ghost layer | `lucien-distributed/src/test/java/com/hellblazer/luciferase/lucien/ghost/GhostPerformanceBenchmark.java` | 2025-07-13 | Source exists |

## Four-way comparison (2025-12-25)

Source: `FourWaySpatialIndexBenchmark`, after the LITMAX/BIGMIN `cells(Q)` change. World size 10,000 units, level 10,
k=10 for k-NN, 5 benchmark iterations. Prism is excluded from this benchmark. Prism covers the full cube (`Prism.java` bounds check on x, y, z), so a triangular-domain reason does not apply. Check the exclusion against the benchmark source.
Each cell is the time relative to the fastest index for that row (1.00x is fastest).

### 1,000 entities

| Operation | SFCArrayIndex | Octree | Tetree |
|-----------|---------------|--------|--------|
| Insertion | 1.00x (fastest) | 2.71x | 2.72x |
| Range Query | 1.00x (fastest) | 2.05x | 6.42x |
| K-NN | 1.00x (fastest) | 3.21x | 4.13x |

### 10,000 entities

| Operation | SFCArrayIndex | Octree | Tetree |
|-----------|---------------|--------|--------|
| Insertion | 1.00x (fastest) | 1.16x | 3.86x |
| Range Query | 1.00x (tied) | 1.00x (tied) | 1.35x |
| K-NN | 2.05x | 1.95x | 1.00x (fastest) |

### 50,000 entities

| Operation | SFCArrayIndex | Octree | Tetree |
|-----------|---------------|--------|--------|
| Insertion | 1.00x (fastest) | 1.16x | 3.04x |
| Range Query | 3.25x | 3.38x | 1.00x (fastest) |
| K-NN | 3.37x | 5.16x | 1.00x (fastest) |

**2026-12-22: the K-NN rows of this comparison are invalid.** The Tetree of that code missed neighbours: in the
benchmark's own setup its answers differed from a brute-force scan for 34, 32 and 20 of the 100 queries at 1,000,
10,000 and 50,000 entities (checked 2026-12-22 on `main` at 1dd01235, before the fix; Octree and SFCArrayIndex were right there).
Iterations 2 to 5 of the benchmark were hits of the k-NN cache on the same 100 points, and that cache keyed answers by
the level-15 cell of the query point, so a second point in a cell got the first one's answer. Both are fixed (the key
is the exact point, and the ranges hold every cell within the distance). The k-NN rows, and "Tetree fastest at 50K
k-NN", have not been re-measured.

In this run SFCArrayIndex was fastest at small scale (under 10K entities), and Tetree was fastest at 50K entities
for range queries and k-NN (the k-NN half is invalid; see the note of 2026-12-22 above).

### LITMAX/BIGMIN cells(Q) by index

| Index | cells(Q) method |
|-------|-----------------|
| Octree | Direct Morton intervals (`MortonKeyInterval`) |
| SFCArrayIndex | Direct Morton intervals |
| Tetree | Grid-cell hybrid: Morton intervals over grid cells, then the 6 tetrahedra per cell are enumerated |

Tetree keys store 6 bits per level (3 coordinate bits and 3 type bits), which breaks Morton order. The grid-cell
hybrid works around that.

## Octree, Tetree and Prism comparison (2025-08-03)

Source: `OctreeVsTetreeVsPrismBenchmark`. Recorded environment: Mac OS X aarch64, Java HotSpot 64-Bit Server VM
(recorded as version 24), 16 processors, 512 MB. The run predates the 2025-07-11 change that altered insertion
behaviour and the later December and March changes, so treat these figures as history. They are not a current
measurement.

### Insertion

| Entity Count | Octree Time | Tetree Time | Tetree vs Octree | Prism Time | Prism vs Octree | Prism vs Tetree |
| ------------- | ------------- | ------------- | ------------------ | ------------ | ----------------- | ----------------- |
| 100         | 1.429 ms    | 0.777 ms    | 1.8x faster      | 0.024 ms   | 60x faster      | 32x faster      |
| 1,000       | 23.899 ms   | 4.168 ms    | 5.7x faster      | 0.336 ms   | 71x faster      | 12x faster      |
| 10,000      | 764.464 ms  | 142.980 ms  | 5.3x faster      | 5.000 ms   | 153x faster     | 29x faster      |

### k-NN search

| Entity Count | Octree Time | Tetree Time | Tetree vs Octree | Prism Time | Prism vs Octree | Prism vs Tetree |
| ------------- | ------------- | ------------- | ------------------ | ------------ | ----------------- | ----------------- |
| 100         | 0.030 ms    | 0.021 ms    | 1.4x faster      | 0.010 ms   | 3.0x faster     | 2.1x faster     |
| 1,000       | 0.027 ms    | 0.024 ms    | 1.1x faster      | 0.055 ms   | 2.0x slower     | 2.3x slower     |
| 10,000      | 0.103 ms    | 0.121 ms    | 1.2x slower      | 0.929 ms   | 9.0x slower     | 7.7x slower     |

### Range query

| Entity Count | Octree Time | Tetree Time | Tetree vs Octree | Prism Time | Prism vs Octree | Prism vs Tetree |
| ------------- | ------------- | ------------- | ------------------ | ------------ | ----------------- | ----------------- |
| 100         | 0.004 ms    | 0.033 ms    | 8.3x slower      | 0.007 ms   | 1.8x slower     | 4.7x faster     |
| 1,000       | 0.009 ms    | 0.033 ms    | 3.7x slower      | 0.054 ms   | 6.0x slower     | 1.6x slower     |
| 10,000      | 0.038 ms    | 0.122 ms    | 3.2x slower      | 0.951 ms   | 25x slower      | 7.8x slower     |

### Memory

| Entity Count | Octree Memory | Tetree Memory | Tetree vs Octree | Prism Memory | Prism vs Octree | Prism vs Tetree |
| ------------- | --------------- | --------------- | ------------------ | -------------- | ----------------- | ----------------- |
| 100         | 0.050 MB      | 0.040 MB      | 20% less         | 0.052 MB   | 4% more         | 30% more        |
| 1,000       | 0.420 MB      | 0.380 MB      | 10% less         | 0.487 MB   | 16% more        | 28% more        |
| 10,000      | 3.800 MB      | 3.750 MB      | 1% less          | 4.835 MB    | 27% more        | 29% more        |

### Update

| Entity Count | Octree Time | Tetree Time | Tetree vs Octree | Prism Time | Prism vs Octree | Prism vs Tetree |
| ------------- | ------------- | ------------- | ------------------ | ------------ | ----------------- | ----------------- |
| 100         | 0.003 ms    | 0.001 ms    | 3.0x faster      | 0.117 ms  | 39x slower      | 117x slower     |
| 1,000       | 0.005 ms    | 0.003 ms    | 1.7x faster      | 0.030 ms  | 6.0x slower     | 10x slower      |
| 10,000      | 0.094 ms    | 0.035 ms    | 2.7x faster      | 0.039 ms  | 2.4x faster     | 1.1x slower     |

### Removal

| Entity Count | Octree Time | Tetree Time | Tetree vs Octree | Prism Time | Prism vs Octree | Prism vs Tetree |
| ------------- | ------------- | ------------- | ------------------ | ------------ | ----------------- | ----------------- |
| 100         | 0.001 ms    | 0.000 ms    | 2.0x faster      | 0.003 ms  | 3.0x slower     | 6.0x slower     |
| 1,000       | 0.001 ms    | 0.001 ms    | 1.0x faster      | 0.001 ms  | 1.0x faster     | 1.0x faster     |
| 10,000      | 0.005 ms    | 0.003 ms    | 1.7x faster      | 0.002 ms  | 2.5x faster     | 1.5x faster     |

## PyramidKey vs MortonKey microbenchmark (2026-05-30)

Source: `PyramidKeyVsMortonKeyBenchmark` (JMH, throughput). Run with `-f 1 -wi 3 -i 5 × 1s`, `keyCount=10000`,
JDK 25 GraalVM. The benchmark quantifies the cost of the 128-bit two-`long` `PyramidKey` against the 64-bit `MortonKey`.

| Benchmark | Morton (1-long) | Pyramid (2-long) | Ratio |
|-----------|-----------------|------------------|-------|
| `compareTo` | 190.5 ± 10.0 ops/ms | 110.6 ± 3.7 ops/ms | Pyramid about 1.72x the compare cost |
| `skipListGet` | 1.131 ± 0.25 ops/ms | 0.938 ± 0.04 ops/ms | Pyramid about 1.21x slower at scale |

At about 10⁵ elements the storage difference is about 1 MB (16 versus 8 bytes per key). The RDR-010 Finding #7
representation decision rests on these figures. The 640 GB versus 320 GB key-storage figure at 40·10⁹ elements is
a projection from the RDR text, not a measurement.

Run in process: `mvn -pl lucien exec:java -Dexec.mainClass=...PyramidKeyVsMortonKeyBenchmark
-Dexec.classpathScope=test -Dexec.args="-f 0 ..."`. The `jmh-generator-annprocess` processor in `lucien/pom.xml`
generates the benchmark list.

## Baseline benchmarks

Source: `lucien/src/test/java/com/hellblazer/luciferase/lucien/benchmark/baseline/`. Recorded 2025-12-08.

- `MortonEncodingBaselineBenchmark` exists. Its metrics are Morton encode, index calculation, decode and round trip.
  No baseline numbers were recorded, so the 2-4x SIMD target stays a target. See `SIMD_INFRASTRUCTURE.md`.
- `RayTraversalBaselineBenchmark`, `ContourMemoryBaselineBenchmark` and `RenderingPerformanceBaselineBenchmark` are
  not in the tree. Their targets (30-50% fewer nodes visited, contour packing, FPS) have no recorded measurement.
- `DatasetGenerator` and `DatasetVerificationTest` are in the same directory. The `small_sparse_10` dataset named in
  the original plan is not generated by any file in the tree.

## 12-DOP exact containment (RDR-002, March 2026)

The source benchmark is not named in the original record, so these figures are unverified.

| Operation | Old method | Old cost | 12-DOP method | 12-DOP cost | Speedup |
|-----------|-----------|----------|---------------|-------------|---------|
| Point containment | determinant (`containsUltraFast`) | about 4.1 ns (84 ops) | `contains12DOP` | about 4.2 ns (11 ops) | about 1x |
| AABB versus tet | SAT (incomplete, 1.2% false positives) | 100+ ops | `intersects12DOP` | about 4.7 ns (21 ops) | Exact (see `12DOP_SLAB_RANGES.md`) |
| Tet versus tet | `TetrahedralGeometry` SAT | about 135 ns | `mayIntersectTet12DOP` | about 4.3 ns (18 ops) | None claimed. `mayIntersectTet12DOP` is a conservative filter and SAT is exact, so the ratio is not a like-for-like speedup |

The operation counts were recounted from `Tet.java` on 2026-12-16. A count is comparisons plus difference subtractions, without the additions of `h`: `contains12DOP` 11, `intersects12DOP` 21 (12 comparisons, 9 subtractions), `mayIntersectTet12DOP` 18 (12 comparisons, 6 subtractions). The old-method counts and the nanosecond figures have no benchmark in the tree (see Source status above).

### AABT traversal

Measured 2026-12-20 with `AABTvAABBBenchmark` (tree level 10, one run on a loaded laptop). The benchmark runs
`Tet.intersectingBound`, an exact box-vs-tet test of each tet against the query's AABB. It does not run the tet-vs-tet
filter that `Tetree.boundingFiltered` uses, so none of its figures describe that method. Counts: for tet queries the
AABT path returned 50% fewer cells (48 to 24) for a query half a cell wide and 0% fewer for queries of 2, 8 and 32
cells, so the earlier 50-80% figure does not hold in general. Timing: the AABT path was slower than the AABB path in
every row. Direction only: the AABB side counts cells by integer arithmetic and builds no keys, while the AABT side
builds a `Tet` and a `tmIndex` per hit, so the ratio is not a filter cost. The earlier 0.10-0.20x ratio is undated.
The bottleneck is `tmIndex` at O(level). Allocation-free `intersects12DOPStatic` and a table-based `tmIndex` were
applied.

See `AABT_12DOP_EXACT_CONTAINMENT.md` and `12DOP_SLAB_RANGES.md`.

## k-NN results and caching (2025-12-06)

**2026-12-22: these figures are invalid.** They were produced by a cache that returned other points' answers: the key was
the spatial cell of the query point, so every query in a cell got the answer computed for the first. The key is now the
exact query point, `k` and `maxDistance`, so a hit needs an exact repeat with no write in between. Hit latency,
speedup and throughput have not been re-measured.

The source for these figures is not named in the original record.

Caching: version-based invalidation through a global `AtomicLong`, LRU eviction through a `LinkedHashMap`
with access order, and a synchronised map wrapper. The cache key was the spatial cell of the query point.

Reported figures (10,000 entities, k=20, maxDistance=100.0f):

- Cache hit latency of 0.0015 ms against a 0.05-0.1 ms target.
- Cache hit speedup of 50-102x.
- Concurrent read-only workload of 12 threads at 593,066 queries per second, and a 5-second sustained run at
  2,998,362 queries per second with 0 errors.

The code that holds this state is `cache/KNNCache`, `cache/KNNQueryKey` and `cache/KnnSearcher`.

## k-NN unlimited-distance fix (2025-12-25)

`kNearestNeighbors(point, k, Float.MAX_VALUE)` returned no results. The SFC range was computed at level 0 while
entities were stored at a finer level, and Morton codes at different levels are incompatible. The fix is a full scan
when `maxDistance >= Constants.MAX_COORD`, implemented then as `performFullScanKNN` in `cache/KnnSearcher.java`. Since
2026-12-22 that method is `performNearestCellsKNN`, which visits node cells nearest first and stops at the k-th
distance.

Tests covering the fix: `OctreeKNearestNeighborTest.testKNNPerformance`, `OctreeBalancingTest.testNodeSplitting`,
`SpatialIndexKNNGeometricValidationTest.testAdaptiveRadiusExpansion`.

## Ghost layer (2025-07-13)

Source: `lucien-distributed/src/test/java/com/hellblazer/luciferase/lucien/ghost/GhostPerformanceBenchmark.java`.
Recorded results: memory overhead 0.01x-0.25x of local storage (target below 2x); ghost creation overhead between
-95% and -99% against local operations (target below 10%); protobuf serialisation 4.8M-108M operations per second;
network utilisation up to 100% at scale; concurrent sync speedup 1.36x at 1,000 or more ghosts. The original record
states that 7 of 7 ghost integration tests passed on that date.

## Dated changes that affect the figures

- 2025-07-11: insertion behaviour changed after the `ConcurrentSkipListMap` refactoring. Before this date Octree was
  2.3x to 11.4x faster for insertion. After it, Tetree was 2.3x to 5.4x faster. The 2025-08-03 table reflects the
  post-change code.
- 2025-12-25: LITMAX/BIGMIN `cells(Q)` for Octree, SFCArrayIndex and Tetree, and the k-NN unlimited-distance fix.
- 2026-03: exact 12-DOP containment replaced the SAT and determinant tests.

## Recommendations (from the recorded figures)

These follow from the sections above and carry the same dates and caveats.

- SFCArrayIndex: small to medium datasets (under 10K entities), write-heavy or static data, memory-constrained use.
  No run in this file records SFCArrayIndex memory.
- Octree: range-query-critical loads and medium datasets (1K to 50K) where cubic subdivision is preferred.
- Tetree: large datasets (50K and above) and update-heavy loads, per the 2025-08-03 and 2025-12-25 runs (their k-NN
  figures excepted; see the note of 2026-12-22 under the four-way comparison).
- Prism: insertion-heavy loads of anisotropic or layered data, at the cost of higher memory (in the 2025-08-03 run,
  4-27% more than Octree and 28-30% more than Tetree).
- k-NN cache: helps only where the same query point, `k` and distance repeat between writes. Not re-measured since the
  key changed (2026-12-22).
