# Portal Module Architecture

**Last Updated**: 2026-12-20
**Status**: Current

## Overview

The portal module is the JavaFX 3D visualization layer for Luciferase. It provides base applications and camera helpers, a mesh package with polyhedra and adjacency structures, collision debugging tools, and inspectors for the ESVO, ESVT, and spatial index structures. The module targets JavaFX 25 and Java 25 (`java.target.version` in the root `pom.xml`).

## Module structure

Package layout under `portal/src/main/java/com/hellblazer/luciferase/portal/`:

```
portal/
├── MagicMirror.java, CameraView.java                    # base app, first-person camera
├── OrientedGroup.java, OrientedTxfm.java                # transform chains
├── Grid.java, CubicGrid.java, RDGCS.java, Tetrahedral.java, RDG.java
├── LuciferaseLauncher.java                              # menu of demos
├── mesh/                                                # meshes, polyhedra, adjacency, explorers, spatial views
│   ├── polyhedra/  (plato, archimedes)
│   ├── struct/     (adjacency structures)
│   ├── spatial/    (TetreeView, ScaledTetreeView, CellViews)
│   ├── explorer/   (GeometryViewer, RDGridViewer, TetreeInspector, grid/GridInspector)
│   └── util/
├── collision/                                           # collision debugging and visualization
├── esvo/                                                # ESVO octree inspector (OctreeInspectorApp)
├── esvt/                                                # ESVT inspector (ESVTInspectorApp)
├── inspector/                                           # spatial index inspector (SpatialInspectorApp)
├── overlay/                                             # metrics overlays
└── web/                                                 # spatial inspector server and DTOs
```

The `doc/` directory holds this document and the other portal guides.

## Core components

### 1. Base applications

- `MagicMirror` (`portal` package): an abstract `Application`. Its `start` method sets up the camera, axes, keyboard and mouse handlers, and the scroll handler on the stage. Scene content goes into the `world` group. `title()` gives the window title.
- `Abstract3DApp` (`portal.mesh.explorer`): an abstract `Application` with the same camera constants. Subclasses implement `build()` and `title()`.

### 2. Camera and transforms

- `CameraView` (`portal`): an `ImageView` that renders a `SubScene` through a `PerspectiveCamera` and shows the snapshot. It has first-person keyboard and mouse control, enabled with `setFirstPersonNavigationEnabled(true)`. See `CAMERA_CONTROLS_ENHANCEMENT.md`.
- `OrientedGroup` (`portal`, extends `Group`) and `OrientedTxfm` (`portal`): a group that applies an orientation-aware transform chain.

### 3. Mesh handling

- `Mesh` (`portal.mesh`): vertex positions and normals in lists, and faces that index them. `toObjFile` writes OBJ.
- `Face` and `Edge` (`portal.mesh`): polygon faces of any vertex count, and edges between two vertex indices.
- `Polyhedron` (`portal.mesh.polyhedra`): a `Mesh` with Conway-style operations: `ambo`, `dual`, `expand`, `gyro`, `kis`, `snub`, `truncate`, `subdivide` and others. `propellor` is spelled that way in the code.
- Solids: Platonic solids (`plato`: `Tetrahedron`, `Cube`, `Dodecahedron`) and Archimedean solids (`archimedes`: `RhombicDodecahedron`). `ThreeOrthoscheme` is in `polyhedra` directly.
- Adjacency (`portal.mesh.struct`): `EdgeToAdjacentFace`, `VertexToAdjacentFace`, `OrderedVertexToAdjacentEdge`, `OrderedVertexToAdjacentFace`.

The package has no mesh file loader. See `MESH_HANDLING_GUIDE.md`.

### 4. Grids

- `Grid` (`portal`, abstract): axis and grid geometry helpers.
- `CubicGrid` (`portal`, extends `Grid`): orthogonal grid.
- `RDGCS` (`portal`, abstract, extends `Grid`): rhombic dodecahedron grid coordinates. `Tetrahedral` (`portal`, extends `RDGCS`) is the tetrahedral variant.
- `RDG` (`portal`, extends `RDGCS`): a non-orthogonal rhombic dodecahedron lattice in which each grid point is the centroid of one cell.

### 5. Collision visualization

- `CollisionVisualizer` (`portal.collision`): holds shapes and rigid bodies, and exposes JavaFX properties that show or hide wireframes, contact points, penetration, velocity, force and AABB layers.
- `CollisionShapeRenderer`: builds wireframe nodes for each shape type. It dispatches on the shape class with a type-pattern `switch`.
- `CollisionDebugViewer`: a demo application that extends `Abstract3DApp`.
- `SpatialIndexDebugVisualizer`: shows spatial index nodes, entities, bounds and hotspots, with level filtering.
- `CollisionProfiler`: timing and collision-pair statistics. Obtained with `getInstance()`.
- `CollisionEventRecorder`: records collision events, saves and loads sessions, and replays them.
- `WireframeBox`: a supporting node for the above.

### 6. Tree and spatial visualizations

- `TetreeView` and `ScaledTetreeView` (`portal.mesh.spatial`): tetrahedral tree rendering.
- `OctreeInspectorApp` (`portal.esvo`): ESVO octree inspector. See `OCTREE_INSPECTOR_ARCHITECTURE.md`.
- `ESVTInspectorApp` (`portal.esvt`): ESVT inspector.
- `SpatialInspectorApp` (`portal.inspector`): spatial index inspector. Its server side is `portal.web.SpatialInspectorServer`, which has no authentication and so listens on loopback (`127.0.0.1`) unless a bind host is named: the five-argument constructor takes it first, and `main` takes `[port [bindHost]]` (pass `0.0.0.0` to accept other machines). Every way of starting it, including `JavalinTest.test(server.app(), ...)`, binds that host.

The portal has no `SpatialIndexView` base class and no `OctreeView` class at HEAD.

## Key features

### Interactive controls

`MagicMirror` and `Abstract3DApp` share these mouse controls:

- Primary drag rotates. Middle drag, or primary and secondary together, pans. Secondary drag moves along Z.
- Scroll zooms along Z. Ctrl and Shift change the step.

Both also bind keys: Z resets the camera, X toggles the axes, and V toggles the transforming group.

In `CameraView`, W, A, S, D, Q and E move the camera, and R resets it. Space toggles pan mode.

### Overlays and metrics

`overlay/BeamMetricsOverlay` creates the `FrameTimePane`, `DispatchStatsPane` and `CoherenceHeatmapPane` metric panes. `ViewportController` creates a `MetricsOverlayController`. `inspector/PerformanceOverlay` is a separate overlay that `SpatialInspectorApp` creates.

## Architecture patterns

### JavaFX properties

The visualizers expose configuration through `BooleanProperty`, `DoubleProperty`, `IntegerProperty` and `ObjectProperty` values, with `xxxProperty()` accessors. Callers can bind them to controls.

### Scene graph

`SpatialIndexDebugVisualizer` builds `rootGroup` with four child groups (`nodeGroup`, `entityGroup`, `boundsGroup`, `hotspotGroup`). Each child's `visible` property is bound to its `show...` property. `CollisionVisualizer` has its own root group, returned by `getRootGroup()`.

### Materials

Renderers use `PhongMaterial` from JavaFX, with colors from the visualizer's color properties.

## Usage

### A 3D application

```java
public class MyApp extends MagicMirror {
    @Override
    protected String title() {
        return "My app";
    }

    public static void main(String[] args) {
        launch(args);
    }
}
```

Add nodes to `world` in an override of `start`. See `VISUALIZATION_FRAMEWORK_GUIDE.md`.

### Collision debugging

```java
var visualizer = new CollisionVisualizer();
visualizer.showWireframesProperty().set(true);
visualizer.showContactPointsProperty().set(true);
visualizer.addShape(sphere);
scene.getRoot().getChildren().add(visualizer.getRootGroup());
visualizer.update();
```

## Dependencies

- JavaFX 25 (`javafx.version` follows `java.target.version`).
- `lucien` for the spatial index classes used by the visualizers.
- `common` for `GeometryAdaptive`, `IdentitySet`, and other utilities.
- `javax.vecmath` for vector maths.
- JUnit 5 and TestFX 4.0.18 (`testfx-core`) for tests.

## Performance notes

1. Use `minLevel` and `maxLevel` on `SpatialIndexDebugVisualizer` to limit the nodes rendered.
2. Batch updates before calling `CollisionVisualizer.update()` when many shapes change.

## Not implemented

No WebGL export, VR or AR support, or mesh editor integration exists in the module at HEAD.
