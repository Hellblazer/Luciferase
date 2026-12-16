# Mesh Handling Guide

**Last Updated**: 2026-12-16
**Status**: Current

This describes the mesh classes in `portal/src/main/java/com/hellblazer/luciferase/portal/mesh` at HEAD. Method names were checked against the sources on 2026-12-16.

## Classes

- **Mesh**: vertex positions and normals in lists, and faces that refer to them by index. `getFaces()`, `getEdges()`, `getVertices(double radius)` (spheres for display), `toTriangleMesh()`, `toObjFile(File)`.
- **Face**: a polygon with any number of vertices. Methods include `centroid()`, `getFaceNormal()`, `divideIntoTriangles()`, `getVertices()`, `getEdges()` and `constructMeshView()`.
- **Edge**: two vertex indices, with `getEnds()`, `getEndLocations()` and `createLine(double radius)`.
- **Polyhedron**: `extends Mesh`. A polyhedron is a mesh and is used as one.
- **Platonic solids** (`polyhedra/plato`): `Tetrahedron`, `Cube`, `Octahedron`, `Dodecahedron`, `Icosahedron`. Each extends `PlatonicSolid`, which extends `Polyhedron`.
- **Archimedean solids** (`polyhedra/archimedes`): `Cuboctahedron`, `Icosidodecahedron`, `RhombicDodecahedron`, `ArchimedeanSolid`.
- **Spheres** (`polyhedra/sphere`): `Icosphere`, `Goldberg`.
- **Other shapes**: `Prism`, `Antiprism`, `Pyramid`, `ThreeOrthoscheme`.
- **Adjacency** (`struct`): see below.
- **Utilities** (`util`): `Canonicalize`, `Geometry`, `PolyhedraUtils`, `Struct`, `VectorMath`.

The package has no mesh file loader. `Mesh` writes OBJ with `toObjFile`.

## Creating meshes

```java
import com.hellblazer.luciferase.portal.mesh.Mesh;
import com.hellblazer.luciferase.portal.mesh.polyhedra.plato.Cube;
import com.hellblazer.luciferase.portal.mesh.polyhedra.plato.Icosahedron;
import com.hellblazer.luciferase.portal.mesh.polyhedra.sphere.Icosphere;

Mesh cube = new Cube(1.0);                 // edge length
Mesh ico = new Icosahedron(2.0);           // edge length
Mesh sphere = new Icosphere(1.0, 3);       // circumradius, subdivisions
```

For a mesh built by hand, use `Mesh.addVertexPositions(Vector3d...)`, `addVertexNormals(Vector3d...)`, and add faces with the `Face` constructors. The constructors and methods are in `Mesh.java` and `Face.java`.

## Polyhedron operations

`Polyhedron` provides Conway-style operations, each returning a `Polyhedron`:

```java
Polyhedron p = new Cube(1.0);

Polyhedron ambo = p.ambo();
Polyhedron dual = p.dual();
Polyhedron expand = p.expand();
Polyhedron gyro = p.gyro();
Polyhedron kis = p.kis();          // kis(int n) also exists
Polyhedron snub = p.snub();
Polyhedron truncate = p.truncate(); // truncate(int n) also exists
Polyhedron subdivided = p.subdivide();
```

The list also includes `bevel`, `chamfer`, `edgeMedial`, `exalt`, `join`, `lace`, `loft`, `medial`, `needle`, `ortho`, `propellor` (spelled that way in the code), `quinto`, `stake`, `volute`, `whirl`, `yank` and `zip`. `canonicalize(...)` and `clone()` are also present.

Chaining works because each operation returns a `Polyhedron`:

```java
Polyhedron soccerBall = new Icosahedron(1.0).truncate();
```

## Faces and vertices

```java
for (Face face : mesh.getFaces()) {
    Vector3d centroid = face.centroid();
    Vector3d normal = face.getFaceNormal();
    Face[] triangles = face.divideIntoTriangles();
    List<Vector3d> corners = face.getVertices();
}
```

## Adjacency

Each structure is built from a mesh and answers one kind of query:

```java
var edgeToFaces = new EdgeToAdjacentFace(mesh);
Face[] facesOnEdge = edgeToFaces.getAdjacentFaces(edge);

var faceToFaces = new FaceToAdjacentFace(mesh);
List<Face> neighbours = faceToFaces.getNeighborFaces(face);

var vertexToFaces = new VertexToAdjacentFace(mesh);
Set<Face> facesAtVertex = vertexToFaces.getAdjacentFaces(vertexIndex);

var orderedEdges = new OrderedVertexToAdjacentEdge(mesh);
List<Edge> edgeRing = orderedEdges.getAdjacentEdges(vertexIndex);

var orderedFaces = new OrderedVertexToAdjacentFace(mesh);
List<Face> faceRing = orderedFaces.getAdjacentFaces(vertexIndex);
```

`EdgeToAdjacentFace` returns arrays. `FaceToAdjacentFace` and the two `Ordered` classes return lists. `VertexToAdjacentFace` returns a set. All five are in the `struct` package.

## Export and display

```java
mesh.toObjFile(new File("output.obj"));    // throws IOException
```

`Mesh.toTriangleMesh()` returns a `Mesh` whose faces are triangles. `Face.constructMeshView()` returns a JavaFX `MeshView` for one face. The package does not convert a whole `Mesh` to a JavaFX `MeshView` in one call.

## Caveats

- Normals are set through `setVertexNormals` or `addVertexNormal`. `Mesh` has no `generateNormals` method.
- `Mesh` has no `calculateCentroid` method. Compute the centroid from `getVertices` or from the faces.
- `Polyhedron.subdivide()` takes no arguments. `Icosphere` and `Goldberg` take a circumradius and a subdivision count.
