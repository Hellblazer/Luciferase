# Collision Visualization Guide

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

This guide shows how to use the collision debugging tools in `portal/src/main/java/com/hellblazer/luciferase/portal/collision` for a debugging session. The class reference is in `collision/README.md`. Names below were checked against the sources on 2026-12-16.

## Workflow

A typical session has four steps: draw the shapes, profile the test, record the events, and replay a recording.

### 1. Draw the shapes

`CollisionVisualizer` draws the shapes and rigid bodies it holds. Add the root group to a scene, then call `update()` after each change:

```java
var visualizer = new CollisionVisualizer();
visualizer.addShape(sphere);
visualizer.addShape(box);
visualizer.addRigidBody(body);
scene.getRoot().getChildren().add(visualizer.getRootGroup());
visualizer.update();
```

Show or hide each layer through its property. For example, `showContactPointsProperty()` controls the contact markers and `showAABBsProperty()` controls the bounding boxes. Colours and scales are properties too (`wireframeColorProperty()`, `vectorScaleProperty()`).

For a spatial index view, use `SpatialIndexDebugVisualizer`. Call `setSpatialIndex(...)`, register each shape with `addCollisionShape(shape, entityId)`, then `refresh()`. `minLevelProperty()` and `maxLevelProperty()` select which index levels are drawn.

### 2. Profile the test

Wrap each collision test in a timing context and record the pair result:

```java
var profiler = CollisionProfiler.getInstance();
var frame = profiler.startFrame();
var timing = profiler.startTiming("collision_detection");
boolean collided = runCollisionTest();
timing.stop();
profiler.recordCollisionPair("Sphere", "Box", collided);
profiler.endFrame(frame);
```

`getHotPaths()` lists operations over 1 ms. `generateReport()` returns the text report with timing and pair statistics. `reset()` clears the counters before a new run.

### 3. Record the events

```java
var recorder = new CollisionEventRecorder();
recorder.startRecording();
// For each collision found:
recorder.recordCollision(shapeA, shapeB, contactPoint, normal, depth);
recorder.nextFrame();
recorder.stopRecording();
recorder.saveSession(new File("session.bin"));
```

`exportAsText()` gives the same events as text for a diff or a spreadsheet. `saveSession` and `loadSession` throw `IOException`, and `loadSession` also throws `ClassNotFoundException`.

### 4. Replay

```java
recorder.loadSession(new File("session.bin"));
recorder.startReplay();
recorder.stepReplay();        // one frame forward
recorder.seekToFrame(120);    // jump to a frame
recorder.stopReplay();
```

Observe `currentFrameProperty()` and `totalFramesProperty()` to show progress. A `ReplayListener` added with `addReplayListener` is told about each step.

## Demo

`CollisionDebugViewer` puts the visualizers into a working scene. Run it with:

```bash
mvn exec:java -pl portal -Dexec.mainClass="com.hellblazer.luciferase.portal.collision.CollisionDebugViewer"
```

Read its source for a complete example of a scene that uses these classes.

## Limits

- Scene changes belong on the JavaFX Application Thread.
- Only the seven shape types that `CollisionShapeRenderer` handles are drawn: sphere, box, oriented box, capsule, mesh, convex hull and heightmap.
- The profiler's hot-path threshold is fixed at 1 ms. It is not a property.
