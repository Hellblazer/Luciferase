# Geometry

**Last Updated**: 2026-12-16
**Status**: Active
**Owner**: Project Maintainers

## Purpose

`geometry` holds UI-free coordinate math on `javax.vecmath`, with no JavaFX dependency. It is
the headless home of the rhombic-dodecahedron and FCC coordinate kernel (RDGCS), which was
extracted from `portal`'s `Tetrahedral` class so that code without a UI can use it.

## Contents

Counts are from the tree on 2026-12-16.

- `com.hellblazer.luciferase.geometry.rd.RDGCoordinates` (1 main class).
- Tests: `RDGCoordinatesTest` (1 file).

## Dependencies

From `geometry/pom.xml`:

- `javax.vecmath:vecmath`
- Test scope: `junit-jupiter`, `assertj-core`

## Relation to other modules

`geometry` does not depend on `lucien`. The package `com.hellblazer.luciferase.geometry` itself lives in
`common`, which provides `MortonCurve` (imported by `lucien`, for example in `Constants.java` and
`neighbor/MortonNeighborDetector.java`). This module holds only the subpackage
`com.hellblazer.luciferase.geometry.rd`, with `RDGCoordinates`. `lucien` gets the `MortonCurve` classes
through `common`, not through `geometry`. Consumers of
`RDGCoordinates` in the tree are `simulation` (`bubble/BubbleBounds.java`) and `portal`
(`Tetrahedral.java`, the class the kernel was extracted from).

## Building and testing

```bash
mvn -pl geometry test
```
