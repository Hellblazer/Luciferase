# dependency:analyze allowlist

**Last Updated**: 2026-12-20
**Status**: Current

`maven-dependency-plugin` is pinned to 3.9.0 in the root `pluginManagement`. Version 3.7.0 stops at the first Java 25 class file (major 69).

The root `pom.xml` binds `analyze-only` (execution `analyze-dependencies`) to the `verify` phase of every module, with `failOnWarning`. The CI compile job runs `install -DskipTests`, so a pull request fails there on:

- a dependency whose classes the module uses but does not declare,
- a declared dependency no class uses,
- a compile-scope dependency that only tests use.

The exceptions are the `ignored*Dependencies` lists in the root `pluginManagement` entry for the plugin, written as `groupId:artifactId` patterns. The table below says why each is there. To check one module by hand:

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
| `org.openjfx:*` | The classes sit in the platform-classifier jar; the declaration resolves the plain jar, which the analyzer reports unused. |
| `org.lwjgl:*` | Native libraries (`${lwjgl.natives}`) that LWJGL unpacks and loads at run time. |
| `io.grpc:grpc-netty-shaded` | gRPC transport, found through `ManagedChannelProvider` and `NameResolverProvider` service files. |
| `org.apache.tomcat:annotations-api` | Declared for Java 9+ generated code (comment in `grpc/pom.xml`). |
| `org.jetbrains.kotlin:kotlin-stdlib` | Javalin run-time dependency, pinned in portal for convergence. |
| `org.testfx:testfx-core` | Pulled in by `testfx-junit5`; declared so the managed version applies. |
| `org.graalvm.polyglot:js-community` | A pom-type dependency that supplies the JS engine to simulation's tests at run time. |

## Ignored: used but undeclared

| Pattern | Why |
|---|---|
| `org.junit.jupiter:*`, `org.junit.platform:*` | Reached through the `junit-jupiter` aggregator. |
| `org.openjfx:*`, `org.lwjgl:*` | The platform-classifier jars of artifacts that are declared in their plain form. |

## Ignored: non-test scope, test-only use

| Pattern | Why |
|---|---|
| `org.junit.jupiter:*`, `org.junit.platform:*` | `gpu-support` brings JUnit at compile scope. |
| `ch.qos.logback:*` | The logging backend is on the main run-time classpath of the demos (simulation, portal). |
| `com.fasterxml.jackson.core:jackson-databind` | Javalin `ctx.json(...)` needs it at run time; only tests name its classes. Portal declares it at runtime scope. |
| `org.lwjgl:*` | `ESVTInteractiveMode` loads `org.lwjgl.glfw.GLFW` with `Class.forName`. |
| `org.jooq:joou`, `io.micrometer:micrometer-core` | Delos needs them at run time; only simulation's tests name their classes. A test scope would remove them from the run-time classpath. |

## Declared by 8znoq.66

Used-undeclared dependencies that are now declared where they are used: `javax.vecmath` (lucien, lucien-distributed, sentry, portal, simulation), `protobuf-java` and `grpc-api` (grpc, lucien-distributed, simulation), `grpc-stub` (lucien-distributed, simulation), `guava` (grpc, simulation), `slf4j-api` (lucien-distributed, portal, simulation), `jackson-annotations` (render, portal, simulation), `jackson-core`, the Jetty artifacts, `joou`, `micrometer-core`, `logback-core` and the Delos `grpc`, `cryptography` and `stereotomy` artifacts (simulation), `logback-core` (lucien, test) and `okhttp` (portal, test). Their versions are the ones that already resolved transitively, set in the root `dependencyManagement`.

`commons-lang3` stays managed with no declaring module: it arrives transitively (render tests, simulation run time) and the entry sets the version that resolves. `javafx-fxml` had no user and is removed.
