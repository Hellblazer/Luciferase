# dependency:analyze allowlist

**Last Updated**: 2026-12-17
**Status**: Current

`maven-dependency-plugin` is pinned to 3.9.0 in the root `pluginManagement`. Version 3.7.0 stops at the first Java 25 class file (major 69).

Run it after a build, so the module outputs exist:

```bash
./mvnw -B -DskipTests test-compile org.apache.maven.plugins:maven-dependency-plugin:analyze
```

The analyzer reads bytecode references. It misses a dependency that is used only reflectively, through a `ServiceLoader`, by an annotation processor, or at run time. The entries below are reported as unused or test-only and are kept on purpose.

## Unused declared: kept

| Dependency | Modules | Why it stays |
|---|---|---|
| `org.junit.jupiter:junit-jupiter` (test) | all | Aggregator for api, engine and params. The analyzer sees only the api and params classes. |
| `net.jqwik:jqwik` (test) | dyada-java | Engine for the `jqwik-api` the tests import. |
| `org.openjdk.jmh:jmh-generator-annprocess` (test) | lucien, sentry, render, simulation | Annotation processor; no source references it. lucien names it in `annotationProcessorPaths`. |
| `ch.qos.logback:logback-classic` | common, sentry, render (test); portal, dyada-java (compile) | SLF4J backend, bound at run time by the `ServiceLoader`. |
| `org.lwjgl:*:natives-linux` (`${lwjgl.natives}`) | render | Native libraries LWJGL unpacks and loads at run time. |
| `io.grpc:grpc-netty-shaded` (runtime) | lucien-distributed | gRPC transport, found through gRPC's `ManagedChannelProvider` and `NameResolverProvider` service files. No source names it. |
| `org.apache.tomcat:annotations-api` | grpc | Declared for Java 9+ (comment in `grpc/pom.xml`). Not changed in 8znoq.16. |
| `org.openjfx:javafx-controls` | render, portal | Brings `javafx-graphics` and `javafx-base`, which the sources use. |
| `org.openjfx:javafx-swing` | portal | The analyzer reports the `linux` classifier artifact as used and the plain one as unused. |
| `org.jetbrains.kotlin:kotlin-stdlib` | portal | Javalin run-time dependency, pinned here for convergence. |
| `org.testfx:testfx-core` (test) | portal | Pulled in by `testfx-junit5`; declared so the managed version applies. |

## Non-test scope, test-only use: kept

| Dependency | Module | Why it stays |
|---|---|---|
| `com.fasterxml.jackson.core:jackson-databind` | portal | Javalin `ctx.json(...)` (40 calls in `SpatialInspectorServer`) needs it at run time. Main code also imports `jackson-annotations`. |
| `org.lwjgl:lwjgl-glfw` | render | `ESVTInteractiveMode` loads `org.lwjgl.glfw.GLFW` with `Class.forName`. |
| `org.slf4j:slf4j-api` | dyada-java | `module-info.java` has `requires org.slf4j`. |

## Used undeclared (not changed by 8znoq.16)

These existed before the cleanup and are unchanged, except that `grpc-inprocess` (lucien-distributed tests) is now declared. The rest: `javax.vecmath` (lucien, lucien-distributed, sentry, portal, simulation), `protobuf-java` and `grpc-api` (grpc, lucien-distributed, simulation), `grpc-stub` (lucien-distributed, simulation), `guava` (grpc, simulation), `slf4j-api` (lucien-distributed, portal, simulation), `javafx-base` and `javafx-graphics` (render, portal), `lwjgl`, `lwjgl-opengl`, `lwjgl-opencl` and `lwjgl-glfw` (portal), `lwjgl-opencl` (render), `junit-jupiter-api` and `junit-jupiter-params` (most modules), and the Delos, Jetty, jOOQ and Micrometer artifacts in simulation. Declaring them is a separate change.
