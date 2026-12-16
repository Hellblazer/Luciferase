# Mathematical Property Tests

**Last Updated**: 2026-12-16
**Status**: Planned
**Owner**: Project Maintainers

This package is meant to hold shared property-based test utilities for the DyAda math classes. At HEAD it holds no Java code.

## Where the property tests are today

jqwik `@Property` tests, counted on 2026-12-16:

| File | `@Property` methods | Other annotated tests |
| ---- | ------------------- | --------------------- |
| `core/CoordinatePropertyTest.java` | 23 | none |
| `discretization/SpatialDiscretizerTest.java` | 2 | 10 `@Test`, 1 `@ParameterizedTest` |
| `discretization/SpatialQueryEngineTest.java` | 2 | 20 `@Test`, 1 `@ParameterizedTest` |

The transformation tests share two base classes instead of jqwik utilities: `transformations/TransformationTestBase.java` and `transformations/InvertibleTransformationTestBase.java`. A test class extends one of them to run the checks it defines.

## Conventions in use

- Tolerances are literals in each test. `1e-10` is the most common (165 occurrences across the test tree); `1e-12` and `1e-15` appear in a few tests.
- Generators are `@ForAll` parameters and `@Provide` methods. Each property test file defines its own.
- A property that depends on time follows the Clock injection rule in the root `CLAUDE.md`.

## Adding a shared utility

Add a shared helper here only when two or more test classes need the same law check. Until then, keep the check in the test class that uses it. When you add a helper, put its name and the laws it checks in this file, and delete any entry that no longer matches a class.

## Dependencies

- jqwik 1.8.4 and JUnit 5.11.4, versions set in the root `pom.xml`.
- The DyAda classes under test in `com.dyada.core`, `com.dyada.transformations` and `com.dyada.discretization`.
