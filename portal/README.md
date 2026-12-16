# Luciferase Portal - Visualization Suite

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

Interactive JavaFX visualization applications for spatial data structures, physics, and geometry. The module targets Java 25 and JavaFX 25.

## Quick Start

### Launch the Master Menu

The easiest way to run any demo is through the master launcher:

```bash
mvn clean compile -pl portal
mvn exec:java -pl portal -Dexec.mainClass="com.hellblazer.luciferase.portal.LuciferaseLauncher"
```

This opens a menu where you can select which demo to launch.

## Available Demos

### 1. ESVO Octree Inspector

**Class**: `com.hellblazer.luciferase.portal.esvo.OctreeInspectorApp.Launcher`

Interactive octree visualization with:

- Procedural geometry generation (sphere, cube, torus, fractals)
- Ray casting with visualization
- LOD (Level of Detail) controls
- Screenshot capture (the "Take Screenshot" button, labelled S)
- Frame sequence recording
- Performance metrics overlay

**Direct launch**:

```bash
mvn exec:java -pl portal -Dexec.mainClass="com.hellblazer.luciferase.portal.esvo.OctreeInspectorApp\$Launcher"
```

### 2. Collision Debug Viewer

**Class**: `com.hellblazer.luciferase.portal.collision.CollisionDebugViewer`

Physics and collision detection visualization with:

- Multiple collision shapes (sphere, box, capsule)
- Real-time contact point visualization
- Penetration vector display
- Velocity and force vectors
- AABB visualization
- Interactive physics simulation

**Direct launch**:

```bash
mvn exec:java -pl portal -Dexec.mainClass="com.hellblazer.luciferase.portal.collision.CollisionDebugViewer"
```

### 3. Tetree Inspector

**Class**: `com.hellblazer.luciferase.portal.mesh.explorer.TetreeInspector` (extends `javafx.application.Application` directly, not `Abstract3DApp`)

Tetrahedral space partitioning tree visualization.

**Direct launch**:

```bash
mvn exec:java -pl portal -Dexec.mainClass="com.hellblazer.luciferase.portal.mesh.explorer.TetreeInspector"
```

### 4. Grid Inspector

**Class**: `com.hellblazer.luciferase.portal.mesh.explorer.grid.GridInspector`

Cubic grid and neighborhood exploration. Extends `Abstract3DApp`.

**Direct launch**:

```bash
mvn exec:java -pl portal -Dexec.mainClass="com.hellblazer.luciferase.portal.mesh.explorer.grid.GridInspector"
```

### 5. Geometry Viewer

**Class**: `com.hellblazer.luciferase.portal.mesh.explorer.GeometryViewer`

3D geometry and mesh visualization. Extends `Abstract3DApp`.

**Direct launch**:

```bash
mvn exec:java -pl portal -Dexec.mainClass="com.hellblazer.luciferase.portal.mesh.explorer.GeometryViewer"
```

### 6. RD Grid Viewer

**Class**: `com.hellblazer.luciferase.portal.mesh.explorer.RDGridViewer`

Rhombic dodecahedron grid (`RDG`) visualization. Extends `Abstract3DApp`.

**Direct launch**:

```bash
mvn exec:java -pl portal -Dexec.mainClass="com.hellblazer.luciferase.portal.mesh.explorer.RDGridViewer"
```

## Common Controls

The `MagicMirror` and `Abstract3DApp` demos share these controls:

- **Primary drag**: Rotate
- **Middle drag** (or primary and secondary together): Pan
- **Secondary drag**: Move along Z
- **Scroll wheel**: Zoom along Z
- **Z**: Reset camera transform
- **X**: Toggle axes
- **V**: Toggle the transforming group

The first-person `CameraView` uses W, A, S, D, Q and E to move, R to reset, and Space to toggle pan mode. The Tetree Inspector and the ESVO inspector have their own controls. See the demo's on-screen panel.

## Requirements

- Java 25 (`java.target.version` in the root `pom.xml`)
- JavaFX 25 (`javafx.version` follows the Java target)
- Maven 3.9.1+

## Output Directories

When using screenshot/recording features:

- **screenshots/**: Screenshot PNG files with timestamps
- **recordings/**: Frame sequence PNG files for video creation
