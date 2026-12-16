# Collision debug and visualization

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

This package holds the JavaFX debugging tools for the collision engine in `lucien` (`com.hellblazer.luciferase.lucien.collision`). It has four visualizers, a profiler, an event recorder and a demo application. The sources are in this directory, and the names below match them.

## Components

**CollisionShapeRenderer** builds wireframe nodes for a shape. `renderWireframe(shape, color)` dispatches on the shape type: sphere, box, oriented box, capsule, mesh, convex hull and heightmap each have a wireframe method. `createContactPoint(Point3f, Vector3f, Color)` and `createPenetrationVector` build the contact and depth markers.

**CollisionVisualizer** holds the shapes and rigid bodies to draw. `addShape`, `removeShape`, `addRigidBody` and `removeRigidBody` change its contents, and `update()` redraws. Layers are switched with BooleanProperty values: `showWireframesProperty()`, `showContactPointsProperty()`, `showPenetrationVectorsProperty()`, `showVelocityVectorsProperty()`, `showForceVectorsProperty()` and `showAABBsProperty()`. Colours are ObjectProperty values (`wireframeColorProperty()`, `contactPointColorProperty()` and others), and scales are DoubleProperty values (`vectorScaleProperty()`, `contactPointScaleProperty()`). `getRootGroup()` returns the node to add to a scene. `getShapes()` and `getBodies()` return the current contents.

**SpatialIndexDebugVisualizer** draws spatial index nodes, the entities in them, their bounds and collision hotspots. Call `setSpatialIndex(...)`, `addCollisionShape(shape, entityId)` and `removeCollisionShape`, then `refresh()`. `recordCollision(Point3f)` adds a hotspot. Layers are `showNodesProperty()`, `showEntitiesProperty()`, `showBoundsProperty()`, `showHotspotsProperty()` and `showEmptyNodesProperty()`. `minLevelProperty()` and `maxLevelProperty()` limit the levels drawn. `getStats()` returns the counts.

**CollisionProfiler** collects timing and collision-pair statistics. It is a singleton: `CollisionProfiler.getInstance()`. `startTiming(String)` returns a `TimingContext`, and `stop()` on that context records the time. `startFrame()` and `endFrame(TimingContext)` bracket a frame. `recordCollisionPair(String, String, boolean)` counts a pair and whether it collided. `getTimingStats()`, `getAllTimingStats()`, `getCollisionPairStats()` and `getHotPaths()` return the results. `getHotPaths()` lists operations that took more than 1 ms. `reset()` clears the data, and `generateReport()` returns a text report.

**CollisionEventRecorder** records collision events frame by frame. `startRecording()` and `stopRecording()` control capture, with `isRecordingProperty()` as the observable state. `recordCollision(CollisionShape, CollisionShape, Point3f, Vector3f, float)` adds one event, and `recordRigidBodyState(Object, RigidBody)` adds body state. `nextFrame()` advances the frame counter. For replay: `startReplay()`, `stepReplay()`, `seekToFrame(long)` and `stopReplay()`. `saveSession(File)` and `loadSession(File)` write and read a session, and `exportAsText()` returns the events as text. `ReplayListener` instances can be added with `addReplayListener`.

**CollisionDebugViewer** is a demo application that extends `Abstract3DApp`. Its `main` method calls `launch(args)`. It is a working example of the visualizers above.

## Example

```java
var visualizer = new CollisionVisualizer();
visualizer.addShape(sphere);
visualizer.addRigidBody(body);
visualizer.showWireframesProperty().set(true);
visualizer.showContactPointsProperty().set(true);
visualizer.wireframeColorProperty().set(Color.BLUE);
scene.getRoot().getChildren().add(visualizer.getRootGroup());

var profiler = CollisionProfiler.getInstance();
var recorder = new CollisionEventRecorder();
recorder.startRecording();

// In each frame:
var frame = profiler.startFrame();
var timing = profiler.startTiming("collision_detection");
// ... run the collision test ...
timing.stop();
profiler.recordCollisionPair("Sphere", "Box", collided);
profiler.endFrame(frame);
recorder.nextFrame();
visualizer.update();
```

The collision test itself is not shown. Use the `lucien` collision API for it.

## Configuration

The visualizers are configured through the properties listed above. Set them before `update()` or bind them to controls. Each property is a JavaFX property, so changes take effect without rebuilding the scene.

## Building and running

```bash
mvn compile -pl portal
mvn test -pl portal -Dtest='*Collision*'
mvn exec:java -pl portal -Dexec.mainClass="com.hellblazer.luciferase.portal.collision.CollisionDebugViewer"
```

The second command runs the tests whose names contain `Collision`. Run the full portal suite through `lab-remote` or `lab-run`, as the root `CLAUDE.md` describes.

## Dependencies

- JavaFX 25 for the scene graph and properties.
- `lucien` for the collision shapes, rigid bodies and spatial index.
- Java 25.

## Notes

- Scene graph changes belong on the JavaFX Application Thread, as for any JavaFX node.
- The profiler keeps its state in `ConcurrentHashMap` instances, so `startTiming` and `recordCollisionPair` can be called from worker threads.
- `CollisionShapeRenderer.renderWireframe` is a `switch` with one case per shape listed above. A shape type with no case does not compile.
