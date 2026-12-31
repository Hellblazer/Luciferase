# Local motion and dated queries

RDR-026 L1 uses one MotionIndex per local frame. Each native lucien entity
stores its leg, current geometric key and holding key. Only the holding
address goes through the float point API. The controller queries the timed
walk, which keeps references to the same immutable legs and refits swept
bounds along a compressed radix tree. Each backend uses this same query
path. The five-backend tests check the actual filing address separately.

## Contract

- Use integer milliseconds and double local coordinates. Velocity is in
  model units per second. An immutable frame path identifies the coordinate
  system. Convert into one frame before a query. This increment has no
  cross-frame executor.
- Evaluate the original leg at observation time. At a shared face choose
  the lowest incident Morton key. Rank squared distances, then entity IDs.
  Never serve a previous time's cached nearest neighbours.
- At a crossing call advance before perception. In a border band the
  source retains the record. Use turn to reverse direction, or waitAt at
  the last legal instant before an unavailable transfer. The fixed margin
  cannot exceed one quarter of the difference between clearance and maximum
  sensing reach. With several owners, supply the ownership map at admission.
  Invalid routes that would skip an intermediate owner are rejected.
- Predict contact independently from cell exits. Retain both legs and
  the physical point until the ending interval has been resolved. Only
  then replace the views. Handle initial overlap once and rearm on separation.
  A 50 ms reaction delay is a behaviour setting. Geometry uses 1 ms.

## Initial cost measurement

At revision 45c47c67f on chas, lab-m, JDK 25, MotionCostTest ran twenty
nearest-eight queries and leg changes per entity per simulated second.
The search radius was 84 and the seed was 42. Each scene used a checked
replay with sampled brute-force comparisons, a split measurement and a
combined measurement. The table reports one run, not a throughput guarantee.

| Agents | Scene | Query p50 / p95 (µs) | Replacement p50 (µs) | Combined mean (µs) | Bytes per pair | Candidates p50 |
|---:|---|---:|---:|---:|---:|---:|
| 2,000 | sparse | 3.59 / 6.41 | 0.84 | 4.77 | 2,030 | 5 |
| 2,000 | crowded | 6.73 / 10.11 | 0.75 | 7.78 | 3,114 | 14 |
| 10,000 | sparse | 3.05 / 5.14 | 0.97 | 5.10 | 1,876 | 4 |
| 10,000 | crowded | 9.37 / 13.78 | 0.98 | 10.80 | 4,718 | 42 |

The historical 0.6–0.8 µs query target was missed. At the highest density,
200,000 combined operations consumed about 2.16 seconds and allocated
944 MB. These measurements exclude contact prediction, ownership checks,
controller execution and display. The tick demo remains the baseline.
