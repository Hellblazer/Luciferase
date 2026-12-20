# Common Module

**Last Updated**: 2026-12-17
**Status**: Active
**Owner**: Project maintainers

Shared utilities for Luciferase: primitive list and hash-set collections, geometry helpers, a `Clock` abstraction, and gRPC security helpers. Counts below were taken from the tree on 2026-12-17: 20 main Java files and 12 test files.

## Packages

| Package | Contents |
|---------|----------|
| `com.hellblazer.luciferase.common` | `FloatArrayList`, `IntArrayList`, `ShortArrayList`, `OpenAddressingSet` (abstract), `OaHashSet`, `IdentitySet` |
| `com.hellblazer.luciferase.geometry` | `Geometry`, `GeometryAdaptive`, `MortonCurve`, `HilbertCurveComparator`, `KdTree`, `Point3i`, `PshOffsetTable`, `Rotor3f` |
| `com.hellblazer.luciferase.geometry.rd` | `RDGCoordinates` (rhombic-dodecahedron / FCC coordinate math on `javax.vecmath`; moved here from the former `geometry` module in SU-4.1, same package name; importers are `simulation` `bubble/BubbleBounds.java` and `portal` `Tetrahedral.java`) |
| `com.hellblazer.luciferase.common.time` | `Clock` (injectable time source; use it instead of `System.currentTimeMillis()` or `System.nanoTime()`) |
| `com.hellblazer.luciferase.common.grpc` | `GrpcCredentialFactory`, `GrpcServerHardening`, `PeerAuthInterceptor`, `PeerVerifier` |

There is no `mesh` subpackage in this module.

## Primitive lists

`FloatArrayList`, `IntArrayList`, and `ShortArrayList` store primitives in growable arrays. Each has two access styles:

- Object methods (`add(Float)`, `get(int)` returning `Float`) box the value.
- Primitive methods (`addFloat`, `getFloat`, `setFloat` for floats; `addInt`, `getInt` for ints; `addShort`, `getShort`, `setShort` for shorts) do not box.

Use the primitive methods on hot paths. The object methods exist so the classes can implement `List`.

```java
import com.hellblazer.luciferase.common.FloatArrayList;

var floats = new FloatArrayList();
floats.addFloat(3.14f);
floats.addFloat(2.71f);

float first = floats.getFloat(0);
floats.setFloat(1, 1.41f);
int size = floats.size();
floats.clear();
```

```java
import com.hellblazer.luciferase.common.IntArrayList;

var ints = new IntArrayList();   // no-argument constructor only
ints.addInt(42);
int value = ints.getInt(0);
```

All three have a no-argument constructor and `emptyList()`. Growth and capacity are internal; there is no public `capacity()` method.

## Hash sets

`OpenAddressingSet<T>` is an abstract open-addressing set with linear probing. It extends `AbstractSet<T>` and supports `add`, `contains`, `remove`, `iterator`, `size`, `clear`, and `clone`.

- `OaHashSet<T>`: equality by `equals()`.
- `IdentitySet<T>`: equality by `==`.

```java
import com.hellblazer.luciferase.common.OaHashSet;

var set = new OaHashSet<String>();
set.add("alpha");
boolean has = set.contains("alpha");
set.remove("alpha");
```

`IdentitySet` is used in the `sentry` module for object tracking.

## Thread safety

None of the classes in this module are thread-safe. `OpenAddressingSet`'s Javadoc says the same. Synchronize externally when sharing, or use `java.util.concurrent` collections.

## Testing

```bash
mvn test -pl common
mvn test -pl common -Dtest=FloatArrayListTest
```

Test classes are in `common/src/test/java/com/hellblazer/luciferase/common` (four top-level test classes plus a `grpc` subpackage with `GrpcAuthTest`) and in `.../geometry` (six files: `HilbertCurveComparatorTest`, `HilbertCurveExample`, `KdTreeTest`, `Point3iTest`, `PshSmokeTest`, `TestMorton`) and `.../geometry/rd` (`RDGCoordinatesTest`).

## Test support jar

`common` also builds a `tests` classifier jar (`<type>test-jar</type>`). It is a published artifact and stays one (owner decision of 2026-12-20). It holds exactly three classes, listed by name in the `maven-jar-plugin` `<includes>` in `common/pom.xml`:

- `com.hellblazer.luciferase.common.time.TestClock`: the one test clock; its only constructor takes the start time in milliseconds.
- `com.hellblazer.luciferase.common.testing.CIEnvironmentCheck`
- `com.hellblazer.luciferase.common.testing.TestCredentials`: generates an EC key pair and a self-signed certificate with `keytool` at test time, so no key material is committed.

A class that is not on that list, and any nested class of a listed one, is left out of the jar. Consumers declare it with `<type>test-jar</type>` and `<scope>test</scope>`. A module built alone with `-pl` resolves it from the local Maven repository, so run `./mvnw install -DskipTests` first and again after a change to one of the three classes.

## Dependencies

From `common/pom.xml`:

- `javax.vecmath` (3D vector types used by the geometry packages)
- `grpc-api` (used by the `grpc` package)
- `logback-classic` (runtime logging)
- JUnit 5 and AssertJ (test scope)

`common` must stay headless. A `maven-enforcer-plugin` `bannedDependencies` rule in `common/pom.xml` (execution `ban-ui-toolkits`, bound to `validate`) fails the build if `org.openjfx:*` or `org.lwjgl:*` appears in its dependency tree, transitive dependencies included. The same rule runs in `lucien`, `lucien-distributed`, `sentry` and `simulation`, each on its own dependency graph. `simulation` reaches `render` and keeps both toolkits off its classpath through the exclusions on that dependency (RDR-006). `render` and `portal` carry them by design and have no rule.

## License

AGPL-3.0. See the root `LICENSE` file.
