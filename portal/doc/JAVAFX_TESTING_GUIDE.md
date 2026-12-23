# JavaFX Testing Guide

**Last Updated**: 2026-12-23
**Status**: Current
**Owner**: Project Maintainers

## Which tests need the toolkit

A test that needs a running JavaFX toolkit (the FX thread, animation timers, controls) extends `JavaFXTestBase`, which carries `@Tag("javafx")`, or carries the tag itself. A test that only builds scene-graph nodes needs neither: `CellViewsTest`, `ScaledCellViewsTest` and `VoxelRendererTest` are untagged and run everywhere, CI included.

## Writing one

```java
class MyPaneTest extends JavaFXTestBase {

    @Test
    void showsTheLatestValue() throws Exception {
        runOnFxThreadAndWait(() -> {
            var pane = new MyPane();
            pane.update(42);
            assertEquals("42", pane.getText());
        });
    }
}
```

- `runOnFxThreadAndWait` runs the code on the FX thread and rethrows on the test thread whatever it throws, so assert inside it. It gives up after 60 seconds, as a hang guard.
- To wait for something the FX thread does later (an animation timer, a `Platform.runLater`), wait on the test thread with a latch or a polled condition and a 60 second guard. A wait on the FX thread stops the work it is waiting for. Do not sleep and then assert.
- The toolkit is started once per fork and never shut down (`Platform.setImplicitExit(false)`). If it does not start, every class that asks for it fails with "The JavaFX toolkit did not start" and the cause.
- A class outside `JavaFXTestBase` that needs the toolkit calls `JavaFXTestBase.ensureStarted()` in `@BeforeAll`; do not call `Platform.startup` or `Platform.exit`.

## Running them

```bash
./mvnw install -DskipTests            # once, so portal's upstream modules are in the local repository
./mvnw test -pl portal -Dgroups=javafx
./mvnw test -pl portal -Dtest=MyPaneTest
```

They need a desktop session. Headless Monocle does not work here: `-Dtestfx.headless=true` selects it, and no `pom.xml` declares the Monocle jar.

## Where they run

- `maven.yml` excludes the `javafx` tag from portal. `ViewportControllerTest` and `MetricsIntegrationTest` are also `@DisabledIfEnvironmentVariable(named = "CI")`.
- `.github/workflows/weekly-javafx.yml` runs them on hellmini with `CI=false`: Saturdays 10:23 UTC and on manual dispatch. It fails on a failure, a skip, or a count other than the one it states. As of 2026-12-23 it has not run as the runner's user; the workflow's header says what is unconfirmed.
- The workflow's `EXACT_EXECUTED_TESTS` and `MIN_EXECUTED_TESTS` are the number of `javafx`-tagged test methods in portal, not counting `@Disabled` or `performance`-tagged ones, and `MIN_REPORT_FILES` is the number of classes that hold one. `scripts/check_ci_coverage.py` fails a pull request where they differ, so change them in the same pull request as the tests. A `javafx` test is a plain `@Test`, so that the count can be read from the source.
- Time bounds are `@Tag("performance")` and belong in a class that needs no toolkit, as `MetricsPerformanceTest` does.

`@RequiresJavaFX` skips a test when `CI` is `true`, when `-Dskip.javafx.tests=true`, and on Linux with no `DISPLAY` under `java.awt.headless=true`. No test carries it today.
