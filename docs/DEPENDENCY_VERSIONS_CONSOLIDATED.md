# Dependency Versions - Consolidated Guide

**Last Updated**: 2026-12-30
**Status**: Active
**Owner**: Project Maintainers

Every version below was checked on 2026-12-16 or 2026-12-20 (see the Verification Record) against the root `pom.xml` (`<properties>`, `<dependencyManagement>`, `<pluginManagement>`) and the module poms. The root pom is the authority. If a version here disagrees with it, the pom is right and this file is stale.

---

## Java and Maven

| Component | Version | Where set |
|-----------|---------|-----------|
| Java target | 25 | `java.target.version` (`maven.compiler.source` and `target`, `maven-compiler-plugin` `<release>`) |
| Maven | 3.9.1 or later | `maven-enforcer-plugin` `requireMavenVersion` `[3.9.1,)` |
| Java runtime | 25 or later | `maven-enforcer-plugin` `requireJavaVersion` `[25,)` |

The compiler arguments are `--enable-preview` and `--add-modules jdk.incubator.vector`. The surefire `argLine` adds `--enable-native-access=ALL-UNNAMED`.

---

## Property Versions

Root `pom.xml` `<properties>`:

| Property | Value |
|----------|-------|
| `junit.version` | 5.11.4 |
| `logback.version` | 1.5.13 |
| `jackson.version` | 2.17.2 |
| `jetty.version` | 11.0.23 |
| `grpc.version` | 1.77.0 |
| `protobuf.version` | 4.28.3 |
| `javafx.version` | `${java.target.version}` (25) |
| `prime-mover.version` | 1.3.0 |
| `delos.version` | 0.5.6 |
| `jmh.version` | 1.37 |
| `lwjgl.version` | 3.3.6 |
| `gpu-support.version` | 1.0.11 |
| `javalin.version` | 6.3.0 |

---

## Direct Version Pins in dependencyManagement

| Artifact | Version |
|----------|---------|
| `checker-qual` | 3.46.0 |
| `animal-sniffer-annotations` | 1.24 |
| `caffeine` | 3.1.8 |
| `error_prone_annotations` | 2.18.0 |
| `annotations-api` | 6.0.53 |
| `kotlin-stdlib`, `-jdk7`, `-jdk8` | 1.9.25 |
| `bcprov-jdk18on` | 1.79 |
| `janus` | 1.0.1-SNAPSHOT |
| `vecmath` | 1.5.2 |
| `guava` | 32.0.1-jre |
| `commons-lang3` | 3.18.0 (transitive only: render tests, simulation run time) |
| `panama-gl-ui-javafx` | 1.2.0-SNAPSHOT |
| `testfx-core`, `testfx-junit5` | 4.0.18 |
| `mockito-core` | 4.8.1 |
| `assertj-core` | 3.27.4 |
| `awaitility` | 4.2.0 |
| `slf4j-api` | 2.0.16 |
| `jackson-databind`, `jackson-core`, `jackson-annotations`, `jackson-datatype-jsr310` | `jackson.version` (2.17.2) |
| `jetty-server`, `jetty-util`, `websocket-jetty-api` | `jetty.version` (11.0.23) |
| `jetty-jakarta-servlet-api` | 5.0.2 |
| `joou` | 0.9.4 |
| `micrometer-core` | 1.9.5 |
| `okhttp` | 4.12.0 |
| `opentest4j` | 1.3.0 |

---

## Property-Driven Groups

### PrimeMover

| Artifact | Version property |
|----------|------------------|
| `com.hellblazer.primeMover:api` | `prime-mover.version` |
| `com.hellblazer.primeMover:runtime` | `prime-mover.version` |
| `com.hellblazer.primeMover:primemover-maven-plugin` | `prime-mover.version` |

See `docs/PRIMEMOVER_1_0_6_UPGRADE.md`.

### GPU support

| Artifact | Version property |
|----------|------------------|
| `resource` | `gpu-support.version` (1.0.11) |
| `gpu-test-framework` | `gpu-support.version` (1.0.11) |
| `resource-lifecycle-testing` | `gpu-support.version` (1.0.11) |

### Delos

| Artifact | Version property |
|----------|------------------|
| `fireflies` | `delos.version` (0.5.6) |
| `memberships` | `delos.version` (0.5.6) |
| `grpc`, `cryptography`, `stereotomy` (`com.hellblazer.delos`) | `delos.version` (0.5.6) |

### gRPC and Protobuf

| Artifact | Version property |
|----------|------------------|
| `grpc-core`, `grpc-api`, `grpc-protobuf`, `grpc-stub` | `grpc.version` (1.77.0) |
| `grpc-netty-shaded`, `grpc-netty`, `grpc-services`, `grpc-servlet`, `grpc-inprocess`, `protoc-gen-grpc-java` | `grpc.version` (1.77.0) |
| `protobuf-java` | `protobuf.version` (4.28.3) |

The root pom does not pin a `protoc` artifact version. The `protobuf-maven-plugin` (0.6.1, in `pluginManagement`) is used in `grpc/pom.xml`.

### LWJGL

`lwjgl`, `lwjgl-opengl`, `lwjgl-glfw` and `lwjgl-opencl` are all at `lwjgl.version` (3.3.6). Native classifiers come from profiles in the root pom: `lwjgl-natives-linux-amd64`, `lwjgl-natives-linux-aarch64`, `lwjgl-natives-linux-arm`, `lwjgl-natives-linux-arm32`, `lwjgl-natives-macos-x86_64`, `lwjgl-natives-macos-aarch64`, `lwjgl-natives-windows-amd64`, `lwjgl-natives-windows-x86` and `lwjgl-natives-windows-aarch64`. The default `lwjgl.natives` is `natives-linux`.

### JavaFX

`javafx-graphics`, `javafx-controls` and `javafx-swing` are all at `javafx.version`, which is 25 because it follows `java.target.version`.

### Web (Javalin)

`javalin` and `javalin-testtools` are at `javalin.version` (6.3.0).

### Testing and benchmarks

| Artifact | Version |
|----------|---------|
| `junit-jupiter-api`, `junit-jupiter-engine`, `junit-jupiter` | `junit.version` (5.11.4) |
| `jmh-core`, `jmh-generator-annprocess` | `jmh.version` (1.37) |

### Logging

`slf4j-api` is pinned at 2.0.16. `logback-classic` and `logback-core` are at `logback.version` (1.5.13).

---

## Maven Plugins

| Plugin | Version | Where |
|--------|---------|-------|
| `maven-compiler-plugin` | 3.11.0 | `pluginManagement` |
| `maven-surefire-plugin` | 3.7.0 (`surefire.plugin.version`) | `pluginManagement`; `performance` profile overrides it |
| `maven-failsafe-plugin` | 3.7.0 (`surefire.plugin.version`) | `simulation/pom.xml`, same property as surefire |
| `maven-enforcer-plugin` | 3.1.0 | `pluginManagement`, rules in the root `<build>` |
| `maven-source-plugin` | 2.2.1 | `pluginManagement` |
| `maven-deploy-plugin` | 3.1.1 | `pluginManagement` |
| `build-helper-maven-plugin` | 3.4.0 | `pluginManagement` |
| `protobuf-maven-plugin` | 0.6.1 | `pluginManagement` |
| `versions-maven-plugin` | 2.8.1 | `pluginManagement` |
| `maven-dependency-plugin` | 3.9.0 | `pluginManagement`; 3.7.0 cannot read Java 25 class files |
| `os-maven-plugin` (extension) | 1.7.1 | root `<build><extensions>` |
| `primemover-maven-plugin` | `prime-mover.version` (1.3.0) | `pluginManagement`; executed in `simulation/pom.xml` |

The enforcer runs `requireMavenVersion`, `requireJavaVersion` and `dependencyConvergence`. The convergence rule runs during the build, so a conflict fails it.

---

## Repositories

The root pom lists Maven Central first, then the GitHub Packages repositories:

| Id | URL |
|----|-----|
| `central` | `https://repo.maven.apache.org/maven2` |
| `github` | `https://maven.pkg.github.com/Hellblazer/gpu-support` |
| `github-prime-mover` | `https://maven.pkg.github.com/Hellblazer/Prime-Mover` |
| `github-delos` | `https://maven.pkg.github.com/Hellblazer/Delos` |

Central is first so that most artifacts resolve before any GitHub Packages request. CI writes `~/.m2/settings.xml` with server entries for the `github` and `github-prime-mover` ids (`.github/workflows/maven.yml`). A local build needs matching credentials for those ids.

---

## Checking Versions

```bash
mvn dependency:tree
mvn enforcer:enforce
mvn versions:display-dependency-updates
mvn versions:display-plugin-updates
```

To add a dependency, put its version in the root `<dependencyManagement>` (using a property if several artifacts share a group), and reference it without a version in the module pom.

---

## Troubleshooting

**Build hangs on dependency resolution.** The GitHub Packages repositories are the likely cause. Run `mvn -X clean install | grep -i "central\|github"` to see which repository answers.

**Could not find artifact.** Confirm the artifact is in a configured repository, run `mvn clean`, then retry with `mvn -U install` to force re-resolution.

**Dependency convergence error.** Run `mvn dependency:tree` and find the transitive version that differs from the one the root pom pins.

**NoClassDefFoundError for a class that should exist.** Run `mvn dependency:tree | grep -A5 "<artifact>"` and check which version wins.

---

## Verification Record

- 2026-12-16: every version above was compared against the root `pom.xml` and `grpc/pom.xml`. Versions not listed here (for example transitive dependencies and the Maven wrapper) were not checked.
- 2026-12-20: the rows added with Luciferase-8znoq.66 (jackson-core and jackson-annotations, the Jetty artifacts, joou, micrometer-core, okhttp, the Delos grpc, cryptography and stereotomy artifacts, logback-core, opentest4j) were compared against the root `pom.xml`. The `commons-lang3` entry was checked with `dependency:tree -Dverbose`.
- 2026-12-24: `gpu-support.version` raised to 1.0.10. No other row was compared again.
- 2026-12-25: `gpu-support.version` raised to 1.0.11 (`setFloat3Arg` passes 16 bytes). No other row was compared again.
- 2026-12-30: `prime-mover.version` raised to 1.2.0. No other row was compared again.
- 2026-12-30: `prime-mover.version` raised to 1.3.0. No other row was compared again.
- The enforcer result and build status were not re-run for this revision.
- 2026-12-26: `delos.version` raised to 0.5.3; the Delos rows said 0.5.1, one release behind the pom before this change. No other row was compared again.
- 2026-12-28: `delos.version` raised to 0.5.5, in the property table and the Delos rows. No other row was compared again.
- 2026-12-29: `delos.version` raised to 0.5.6, in the property table and the Delos rows. No other row was compared again.
