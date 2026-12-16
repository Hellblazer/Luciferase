# ESVO Octree Inspector - Architecture

**Task ID**: Luciferase-q65
**Created**: 2025-12-09
**Last Updated**: 2026-12-16
**Owner**: Project Maintainers
**Status**: Current. Describes the classes at HEAD; counts and names checked on 2026-12-16.

The ESVO octree inspector is a JavaFX tool for building a voxel shape, converting it to an ESVO octree, and viewing the octree, the voxels and ray casts through it. It is built on the generic `SpatialInspectorApp` base class, which the Tetree inspector uses too.

## Classes

| Class | Package (`com.hellblazer.luciferase.portal.*`) | Role |
|-------|-----------------------------------------------|------|
| `OctreeInspectorApp` | `esvo` | JavaFX application. Holds the renderers, the GPU bridge and the ESVO-specific controls. Has a nested `Launcher`. |
| `SpatialInspectorApp<D, B>` | `inspector` | Abstract base class. Builds the window, camera, toolbar, panels, keyboard handling and background build executor. |
| `ESVOBridge` | `esvo.bridge` | Implements `inspector.SpatialBridge<ESVOOctreeData>`. Builds the octree and casts rays. |
| `ProceduralVoxelGenerator` | `esvo` | Generates voxel lists for the shapes `SPHERE`, `CUBE`, `TORUS` and `MENGER_SPONGE`. |
| `OctreeRenderer` | `esvo.renderer` | Draws octree nodes as JavaFX geometry. `ColorScheme` has `DEPTH_GRADIENT`, `RANDOM`, `SINGLE_COLOR` and `LEVEL_BANDS`. |
| `VoxelRenderer` | `esvo.renderer` | Draws the voxel list. `RenderMode` is `FILLED`, `WIREFRAME` or `POINTS`. `MaterialScheme` selects the colouring. |
| `ESVOOpenCLRenderBridge` | `esvo.renderer` | Optional GPU renderer. `isAvailable()` reports whether OpenCL can be used. Implements `AutoCloseable`. |
| `RayCastVisualizer` | `esvo.visualization` | Draws a ray cast and its traversal result. |
| `OctreeControlPanel` | `esvo.ui` | Control panel with display toggles, shape and resolution, render and material modes, and pan and speed settings. No code in `src/main` constructs it. |
| `OctreeStructureDiagram` | `esvo.ui` | Structure diagram of the octree. No code in `src/main` constructs it. |

The `ESVO*` types in the `esvo` and `esvo.bridge` packages come from the `render` module (packages `com.hellblazer.luciferase.esvo.*`). The `Point3i` voxel type comes from `common`.

```mermaid
classDiagram
    class SpatialInspectorApp~D,B~
    class OctreeInspectorApp
    class ESVOBridge
    class ProceduralVoxelGenerator
    class OctreeRenderer
    class VoxelRenderer
    class ESVOOpenCLRenderBridge
    class RayCastVisualizer
    class OctreeControlPanel
    class OctreeStructureDiagram

    SpatialInspectorApp <|-- OctreeInspectorApp
    OctreeInspectorApp --> ProceduralVoxelGenerator
    OctreeInspectorApp --> OctreeRenderer
    OctreeInspectorApp --> VoxelRenderer
    OctreeInspectorApp --> RayCastVisualizer
    OctreeInspectorApp --> ESVOOpenCLRenderBridge
    OctreeInspectorApp --> ESVOBridge
```

The diagram shows the fields that `OctreeInspectorApp` declares or creates. `OctreeControlPanel` and `OctreeStructureDiagram` have no edge because nothing in `src/main` constructs them. The `ESVOBridge` edge is the bridge the base class creates through `createBridge`. The `SpatialBridge` interface is in `inspector`.

## Base class

`SpatialInspectorApp` declares the abstract hooks that a subclass implements: `getApplicationTitle`, `getDataTypeName`, `createBridge`, `generateVoxels`, `renderData`, `supportsGPURendering`, `enableGPUMode`, `disableGPUMode`, `createDataSpecificControls`, `createAnalysisTabs`, `getAvailableShapes` and `getDefaultShape`. `start` is final. `OctreeInspectorApp` implements each of them, and adds its ESVO controls in the private methods `createLodControls`, `createVoxelControls` and `createRayCastingPanel`. The base class creates the `CameraView` on the sub-scene.

Generation and octree building run on the base class's single-thread `buildExecutor`, so the JavaFX thread does not wait for them.

## Build and render flow

1. The user picks a shape and resolution. `generateVoxels` calls `ProceduralVoxelGenerator.generate`.
2. `ESVOBridge.buildOctree` builds an `ESVOOctreeData` with `OctreeBuilder` from the render module.
3. `renderData` draws the octree with `OctreeRenderer`. `updateVoxelVisualization` draws the voxel list with `VoxelRenderer`.
4. With GPU mode on, `enableGPUMode` starts an `AnimationTimer` (`startGpuRenderTimer`) that drives `ESVOOpenCLRenderBridge`. `updateGpuCamera` passes the camera to the bridge each frame.

## Ray casting

A primary-button click with Ctrl held, or with the interactive ray option on, casts a ray from the camera (`handleMouseClick`). `ESVOBridge.castRay` creates the ray with `RayTraversalUtils`, traverses the octree with `StackBasedRayTraversal` and returns a `DeepTraversalResult`. `RayCastVisualizer` draws the result, and the ray statistics text area shows `formatRayStatistics`.

## Keyboard and mouse

The base class binds these keys in `setupKeyboardShortcuts`:

| Key | Action |
|-----|--------|
| X | Show or hide the axes |
| G | Show or hide the grid |
| O | Show or hide the content |
| R | Reset the camera |
| S | Save a screenshot |

Any other key goes to `handleCustomKeyPress`. `OctreeInspectorApp` uses V there to show or hide the voxels.

Camera drags and scrolling are handled by `CameraView`, not by the inspector classes.

## Tests

Three test classes exist under `portal/src/test/java/com/hellblazer/luciferase/portal/esvo`:

- `ProceduralVoxelGeneratorTest`
- `bridge/ESVOBridgeTest`
- `renderer/VoxelRendererTest`

The app itself has no test class.

## Not in the code

These class names do not exist in the tree: `ControlPanel`, `RayVisualizer`, `InteractionController`, `AnimationController`, `RebuildController`, `HelpOverlay`, `MemoryManager`, `ESVOMetrics` and `MultiLevelOctree`. Use the class names in the table above.

## Build and run

```bash
mvn exec:java -pl portal -Dexec.mainClass="com.hellblazer.luciferase.portal.esvo.OctreeInspectorApp\$Launcher"
```
