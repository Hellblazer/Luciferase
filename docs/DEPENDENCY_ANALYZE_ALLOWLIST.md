# dependency:analyze allowlist

**Last Updated**: 2026-12-23
**Status**: Current

`maven-dependency-plugin` is pinned to 3.9.0 in the root `pluginManagement`. Version 3.7.0 stops at the first Java 25 class file (major 69).

The root `pom.xml` binds `analyze-only` (execution `analyze-dependencies`) to the `verify` phase of every module, with `failOnWarning`. The CI compile job runs `install -DskipTests`, so a pull request fails there on:

- a dependency whose classes the module uses but does not declare,
- a declared dependency no class uses,
- a compile-scope dependency that only tests use.

The exceptions are the `ignored*Dependencies` lists in the root `pluginManagement` entry for the plugin, written as `groupId:artifactId` patterns. The table below says why each is there. The lists live in the root, so every pattern applies to every module: `ch.qos.logback:logback-classic` silences the unused-declared check for logback-classic in every module, not only the ones that bind it at run time. The plugin documents the pattern syntax as `[groupId]:[artifactId]:[type]:[version]`, each segment optional with `*` wildcards (the parameter description in `maven-dependency-plugin` 3.9.0's `plugin.xml`), so there is no classifier segment and `org.lwjgl:lwjgl` matches the plain jar and the `${lwjgl.natives}` jar alike. To check one module by hand:

```bash
./mvnw -B -DskipTests verify -pl <module> -am
```

The analyzer reads bytecode references. It misses a dependency that is used only reflectively, through a `ServiceLoader`, by an annotation processor, or at run time. It also cannot see which jar holds a class when the declaration resolves a different jar for the same artifact, which is the JavaFX and LWJGL case.

## Ignored: declared but unused

| Pattern | Why |
|---|---|
| `org.junit.jupiter:junit-jupiter` | Aggregator for api, engine and params. The analyzer sees only the api and params classes. Every module with tests declares it. |
| `org.openjdk.jmh:jmh-generator-annprocess` | Annotation processor; no source references it. |
| `ch.qos.logback:logback-classic` | SLF4J backend, bound at run time by the `ServiceLoader`. |
| `org.yaml:snakeyaml` | Optional dependency of `liquibase-core` that it needs at run time: without it, `Liquibase.update` of an XML change log fails with `NoClassDefFoundError`. Runtime scope in simulation, for the member identity on disk (`DiskIdentity`). |
| `org.openjfx:javafx-graphics` (render), `org.openjfx:javafx-controls`, `org.openjfx:javafx-swing` (portal) | The classes sit in the platform-classifier jar; the declaration resolves the plain jar, which the analyzer reports unused. Render declares `javafx-graphics` because it imports only `javafx.scene.shape`. |
| `org.lwjgl:lwjgl`, `org.lwjgl:lwjgl-opengl`, `org.lwjgl:lwjgl-glfw` | render's `${lwjgl.natives}` jars hold native libraries that LWJGL unpacks and loads at run time; the analyzer reports them unused. The pattern has no classifier segment, so it also covers the plain jars. |
| `io.grpc:grpc-netty-shaded` | gRPC transport, found through `ManagedChannelProvider` and `NameResolverProvider` service files. lucien-distributed declares it at compile scope (`TlsTransport` builds the TLS context on it, RDR-005); simulation declares it too. |
| `org.apache.tomcat:annotations-api` | Declared for Java 9+ generated code (comment in `grpc/pom.xml`). |
| `org.jetbrains.kotlin:kotlin-stdlib` | Javalin run-time dependency, pinned in portal for convergence. |
| `org.testfx:testfx-core` | Pulled in by `testfx-junit5`; declared so the managed version applies. |
| `org.graalvm.polyglot:js-community` | A pom-type dependency that supplies the JS engine to simulation's tests at run time. |

## Ignored: used but undeclared

| Pattern | Why |
|---|---|
| `org.junit.jupiter:junit-jupiter-api`, `org.junit.jupiter:junit-jupiter-params`, `org.junit.platform:junit-platform-commons` | Reached through the `junit-jupiter` aggregator, which every module with tests declares. These are the three artifacts the analyzer reported when the wildcards were removed. |
| `org.openjfx:javafx-base`, `javafx-graphics`, `javafx-controls`, `javafx-swing` | Structural, in render and portal: the JavaFX classes sit in the platform-classifier jar, the declaration resolves the plain jar, so the analyzer sees the classifier jar as undeclared (`javafx-base` arrives through `javafx-graphics`). Declaring more does not clear it. |

There is no used-undeclared entry for LWJGL. Portal declares `lwjgl`, `lwjgl-opengl`, `lwjgl-glfw` and `lwjgl-opencl` because `ESVTGPURenderBridge` and `GpuService` import them, and render declares `lwjgl-opencl` because six of its main classes import `org.lwjgl.opencl`. An earlier version of the list hid those direct uses.

## Ignored: non-test scope, test-only use

| Pattern | Why |
|---|---|
| `org.junit.jupiter:junit-jupiter-api`, `org.junit.platform:junit-platform-commons` | `gpu-support` brings them at compile scope into render (both) and portal (`junit-jupiter-api`); they are external, so the scope cannot be changed there. |

These entries were removed when the module poms moved the artifacts to `<scope>runtime</scope>`, the scope for something needed at run time that only tests name:

- `org.jooq:joou` and `io.micrometer:micrometer-core` in simulation (Delos needs them at run time).
- `ch.qos.logback:logback-classic` and `logback-core` in simulation (`src/main/resources/logback.xml` configures them).
- `org.lwjgl:lwjgl-glfw` in render (`ESVTInteractiveMode` loads `org.lwjgl.glfw.GLFW` with `Class.forName`; portal declares it at compile scope for its own use).
- `com.fasterxml.jackson.core:jackson-databind` needed no entry: analyze reports nothing for it.

Runtime scope keeps the artifact on the test classpath, so test code still compiles.

## When dependency:analyze fails

The build prints the artifact. Pick the case:

- **Used undeclared** (`Used undeclared dependencies found`): the module's classes reference the artifact and its pom does not declare it. Add it to the module's `pom.xml` without a version; the root `dependencyManagement` sets the version, and the root gets a new entry if there is none. Use `<scope>test</scope>` when only tests use it. Worked example: a merge from main brought in `GLInitFailurePolicyTest`, which imports `org.opentest4j.TestAbortedException`. The gate reported `org.opentest4j:opentest4j` as used undeclared and as non-test scoped. The fix was a managed `opentest4j` entry in the root and a versionless `<scope>test</scope>` declaration in `render/pom.xml`, with no ignore entry.
- **Unused declared** (`Unused declared dependencies found`): no class of the module references the artifact. Remove the declaration. If the dependency is needed at run time without a bytecode reference (a `ServiceLoader` provider, an annotation processor, native libraries), it may go on the ignore list instead.
- **Non-test scoped** (`Non-test scoped test only dependencies found`): only tests use a compile-scope dependency. Give it `<scope>test</scope>`. If it is needed on the main run-time classpath anyway, use `<scope>runtime</scope>` (portal's `jackson-databind`, simulation's `joou`, `micrometer-core` and logback, and render's `lwjgl-glfw` do) before reaching for the ignore list.

Add an ignore entry only for a need that no scope can express, as with a dependency an external artifact brings in at the wrong scope. Name the artifact, not a group wildcard (the JUnit and logback wildcards were replaced by named artifacts in this change), put the reason in a comment in the root `pom.xml` and a row in the table above in the same change. Remember that the entry applies to every module.

Do not build with `-Dmaven.test.skip=true`. It skips compiling the tests, so a clean build reports every test-scope dependency as unused and `verify`, `install` and `deploy` fail (a stale `target/test-classes` hides this). Use `-DskipTests`, which compiles the tests and skips running them. `-Dmdep.analyze.skip=true` skips only this check.

## Declared by 8znoq.66

Used-undeclared dependencies that are now declared where they are used: `lwjgl`, `lwjgl-opengl`, `lwjgl-glfw` and `lwjgl-opencl` (portal), `lwjgl-opencl` (render), `opentest4j` (render, test), `javax.vecmath` (lucien, lucien-distributed, sentry, portal, simulation), `protobuf-java` and `grpc-api` (grpc, lucien-distributed, simulation), `grpc-stub` (lucien-distributed, simulation), `guava` (grpc, simulation), `slf4j-api` (lucien-distributed, portal, simulation), `jackson-annotations` (render, portal, simulation), `jackson-core`, the Jetty artifacts, `joou`, `micrometer-core`, `logback-core` and the Delos `grpc`, `cryptography` and `stereotomy` artifacts (simulation), `logback-core` (lucien, test) and `okhttp` (portal, test). Their versions are the ones that already resolved transitively, set in the root `dependencyManagement`.

`commons-lang3` stays managed with no declaring module. `./mvnw dependency:tree -Dverbose -Dincludes=org.apache.commons:commons-lang3 -pl render,simulation` on 2026-12-20 shows it arriving transitively and the entry moving the version to 3.18.0: in render's test scope from `gpu-test-framework` (3.12.0 otherwise), and in simulation's run-time scope from `delos cryptography` through `teku bls` (3.17.0 otherwise). Remove the entry if both paths go away. `javafx-fxml` had no user and is removed.
