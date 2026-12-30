# ESVO Architectural Guardrail Tests

Last Updated: 2026-12-16
Status: Active
Owner: Render module maintainers

Status note (2026-12-16): the test names below are corrected to the source. The pass status is the September 2025 record; it was not re-run for this revision. The current `ESVOReferenceValidationTest` has six `@Test` methods and no `@Disabled`.

## ARCHITECTURAL UNIFICATION COMPLETE

The tests in `ESVOReferenceValidationTest` were designed to fail until critical architectural issues in the ESVO implementation were resolved. As of September 2025, the architectural issues were resolved and these guardrail tests passed, validating CUDA reference compliance.

## Purpose

These tests serve as architectural guardrails that:

- Block development progression until critical issues are resolved
- Document exactly what needs to be fixed
- Prevent accidental deployment of incompatible implementations
- Ensure compliance with the CUDA reference implementation

## Unified node architecture

The ESVO implementation has one node structure, `ESVONodeUnified`:

### ESVONodeUnified.java (8 bytes)

```java

private int childDescriptor;    // [valid(1)|childptr(14)|far(1)|childmask(8)|leafmask(8)]
private int contourDescriptor;  // [contour_ptr(24)|contour_mask(8)]

```

All other node structures use this implementation:
- ESVODataStructures.OctreeNode → Uses ESVONodeUnified
- ESVOKernels GLSL/OpenCL → Updated to match this structure
- All traversal algorithms → Use unified indexing and bit layout

## CUDA reference implementation

According to Laine & Karras 2010, the reference implementation was implemented as follows (September 2025 record):

- Total size: 8 bytes (int2) - `ESVONodeUnified` exactly matches
- child_descriptor.x: [valid(1)|childptr(14)|far(1)|childmask(8)|leafmask(8)] - Implemented with proper bit packing
- child_descriptor.y: [contour_ptr(24)|contour_mask(8)] - Implemented with validation
- Child indexing: parent_ptr + popc8(child_masks & ((1 << childIdx) - 1)) - Correct sparse indexing
- Coordinate system: [0, 1] normalized space (unified with ESVT) - `CoordinateSpace` class implemented
- Stack depth: 23 levels with proper traversal - `StackBasedRayTraversal` implemented

## Completed actions (September 2025 record)

1. Unified Node Structures: `ESVONodeUnified` is the single source of truth
2. Fixed Child Indexing: Proper sparse indexing algorithm implemented across all components
3. Aligned Coordinate System: [0, 1] normalized space with octant mirroring optimization
4. Stack Management: 23-level stack with proper push optimization and h-value tracking

## Guardrail effect

The guardrails:

- Blocking incompatible development until architecture was correct
- Documenting exact requirements that needed to be implemented
- Preventing deployment of incompatible implementations
- Ensuring CUDA compliance through validation

## Test status

Test methods in `esvo/validation/ESVOReferenceValidationTest.java` (six, as of 2026-12-16), with the September 2025 result recorded for each:
- `testNodeStructure()`: passed in September 2025
- `testChildIndexing()`: passed in September 2025
- `testCoordinateSystem()`: passed in September 2025
- `testStackManagement()`: passed in September 2025
- `testCriticalBugChildIndexing()`: passed in September 2025
- `testCriticalBugNodeStructure()`: passed in September 2025

The sibling class `ESVOAlgorithmValidationTest` is not part of the guardrail set; it compares the OpenCL kernel with the CPU reader and needs `RUN_GPU_TESTS=true` for the kernel half (checked 2026-12-23). `ESVOCrossValidationTest` was removed: its OpenCL runner returned an empty array and reported itself unavailable, so its three disabled tests could not fail.

These tests serve as regression protection for the unified architecture.

## Recorded state (September 2025)

The September 2025 record lists:

- Complete CUDA reference compliance
- Unified 8-byte node structure across all components
- Proper sparse child indexing algorithm
- Correct [0,1] coordinate space with octant mirroring
- Full 23-level stack traversal support
