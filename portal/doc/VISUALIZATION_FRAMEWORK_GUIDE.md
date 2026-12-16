# Visualization Framework Guide

**Last Updated**: 2026-12-16
**Status**: Current

This guide covers the JavaFX base classes, camera and transform helpers, and grid classes in the `portal` module at HEAD. Names were checked against `portal/src/main/java/com/hellblazer/luciferase/portal` on 2026-12-16.

## Base application classes

### MagicMirror

`MagicMirror` (package `com.hellblazer.luciferase.portal`) is an abstract `javafx.application.Application`. Its `start` method builds the scene:

- `root` holds `world` (an `Xform`, where scene content goes) and `cameraTransform`.
- `camera` is a `PerspectiveCamera`. `axisGroup` holds the coordinate axes. `transformingGroup` is a second `Xform` for content that the V key toggles.
- Protected constants set the initial camera distance (`CAMERA_INITIAL_DISTANCE`), angles, clip planes, and the mouse and key speeds.
- `title()` returns the window title. The default implementation is in the class.

A subclass adds nodes to `world`:

```java
public class MyApp extends MagicMirror {
    @Override
    protected String title() {
        return "My app";
    }

    @Override
    public void start(Stage primaryStage) throws Exception {
        super.start(primaryStage);
        world.getChildren().add(new Box(100, 100, 100));
    }

    public static void main(String[] args) {
        launch(args);
    }
}
```

`MagicMirror` has a `main` method of its own. A subclass that needs its own `main` must call `launch(args)` as above.

### Abstract3DApp

`Abstract3DApp` (package `com.hellblazer.luciferase.portal.mesh.explorer`) is an alternative base with the same camera constants. Its subclasses implement:

- `protected abstract Group build()`, which returns the content group,
- `protected abstract String title()`.

`GeometryViewer`, `RDGridViewer` and `GridInspector` extend it, and so does `CollisionDebugViewer`. `TetreeInspector` does not extend it.

## Controls

### MagicMirror and Abstract3DApp

| Input | Action |
|-------|--------|
| Primary button drag | Rotate |
| Middle button drag, or primary and secondary together | Pan in X and Y |
| Secondary button drag | Move the camera along Z |
| Scroll wheel | Move the camera along Z. Ctrl and Shift change the step. |
| Z | Reset the camera transform (`MagicMirror`) or the camera position and angles (`Abstract3DApp`) |
| X | Toggle the axes |
| V | Toggle the transforming group |

`MagicMirror` handles Z, X and V in `handleKeyboard`. The `rotation(KeyEvent, float)` helper maps A, D, W, S, Q and E to rotations about the axes. Nothing in `src/main` calls it, so a subclass that wants these keys must call it from its own key handler.

### CameraView

`CameraView` is a first-person camera for a `SubScene`. Its controls are different and are described in `CAMERA_CONTROLS_ENHANCEMENT.md`.

## Camera and transform helpers

- **CameraBoom** (`portal`): wraps a `Camera` with a transform chain. Methods: `translate(float, float, float)`, `rotate(float, float, float)`, `rotate(RotationOrder, float, float, float)`, `setXY(float, float)`, `reset()`, `getCamera()`, `getControl()`, `getRoot()`, `getTranslation()`, `getInverse()`.
- **OrientedGroup** (`portal`): a `Group` that applies an `OrientedTxfm`. `apply()` runs the transform, and `getTransform()` returns it.
- **OrientedTxfm** (`portal`): an orientation-aware transform chain. Methods include `next()`, `next(OrientedTxfm)`, `accept(Node)`, `rotate(RotationOrder, ...)`, `scale()`, `pivot(Tuple3f)`, `orientation()` and `reset()`.
- **Xform** (`portal.mesh.explorer`): a `Group` with translation, rotation, and a `Scale` (`s`) component. Its constructors take an optional `RotateOrder`, and `setScale(double)` sets the scale factor.
- **AutoScalingGroup** (`portal.mesh.explorer`): a group whose constructor takes a size. It exposes `enabledProperty()`.

## Grids

- **Grid** (`portal`, abstract): holds interval, origin and extent information, and provides `addAxes`, `forEach`, the static `cone` and `addConeBaseSegments` helpers, and `extend(Point3D, Point3D, float)`. Subclasses implement `construct(Material, Material, Material)`, `position`, `positionTransform`, `faceConnectedNeighbors(Point3i)` and `vertexConnectedNeighbors(Point3i)`.
- **CubicGrid** (`portal`, extends `Grid`): an orthogonal grid. Constructors take a `Neighborhood` and a `Cube`, with optional origin, extent and interval. Static helpers `xAxis(Cube)`, `yAxis(Cube)` and `zAxis(Cube)` give the axes.
- **RDGCS** (`portal`, abstract, extends `Grid`): coordinates for the rhombic dodecahedron grid. Constructors take an edge length or intervals, and an extent. It has `toCartesian(Point3D)`, `rotateVectorCC`, `cross`, `dot`, `position(int, int, int, Node)` and `positionTransform`.
- **Tetrahedral** (`portal`, extends `RDGCS`): the tetrahedral variant. `toCartesian(Tuple3i)` and `faceConnectedNeighbors(Point3i)` are implemented here.
- **AdaptiveGrid** (`portal.mesh.explorer.grid`): level-dependent grid construction through a `ScalingStrategy`. `constructForLevel(int, Material, Material, Material)` builds one level and `updateViewFrustum(BoundingBox)` updates the visible area.

Constructor overloads differ in their arguments. Check `CubicGrid.java` for the one you need.

## Tree and spatial visualizations

The `portal` module contains these tree views and inspectors. Each is a separate class:

- **TetreeView** and **ScaledTetreeView** (`portal.mesh.spatial`): tetrahedral tree visualization, with **CellViews** and **ScaledCellViews** for cell geometry.
- **SpatialInspectorApp** (`portal.inspector`): inspector for spatial indices. It creates a `SceneGroupManager` and a `PerformanceOverlay`, and it is generic over a `SpatialBridge` implementation (`ESVOBridge` and `ESVTBridge` are the two in the tree). The web side of the spatial queries is `portal.web.SpatialInspectorServer`.
- **OctreeInspectorApp** (`portal.esvo`): ESVO octree inspector. See `OCTREE_INSPECTOR_ARCHITECTURE.md`.

No generic `SpatialIndexView` base class exists. The node and entity visualization hooks (`createNodeVisualization`, `createEntityVisualization`) are private methods of `SpatialIndexDebugVisualizer` in the `portal.collision` package. There are no level colour mappers or selection callbacks in the code.

## Lighting and materials

The modules use the standard JavaFX types: `PhongMaterial`, `AmbientLight`, `DirectionalLight` and `PointLight`, added to a scene's children. `MagicMirror` sets the scene fill to `LIGHTGRAY` and uses `SceneAntialiasing.BALANCED`.

## Demo launchers

Each demo has a `main` method or an inner `Launcher` class. See `portal/README.md` for the run commands.
