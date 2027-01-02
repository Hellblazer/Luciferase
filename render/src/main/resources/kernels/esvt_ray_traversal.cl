// ESVT Ray Traversal Kernel - OpenCL Implementation
// Tetrahedral adaptation of ESVO for macOS GPU support
// Based on raycast_esvt.comp (GLSL version)

// ============================================================================
// CONSTANTS
// ============================================================================

#define CAST_STACK_DEPTH 22
#define MAX_RAYCAST_ITERATIONS 10000

// A triangle hit is at a distance above 0, on every vendor's device: an absolute least distance drops the near faces of
// a deep leaf. A triangle is rejected as parallel to the ray when |a|, the determinant, is at most
// DETERMINANT_TOLERANCE (2^-19) times the largest component of each of its two edges from v0 and of the direction: a
// test on the angle, the same at every size of leaf. The same constant, with the same order of factors, is in
// MollerTrumboreIntersection, where it is derived, and in raycast_esvt.comp.
#define DETERMINANT_TOLERANCE 1.9073486328125e-6f
// A hit whose |a| is at most this times the same product is kept only if the point at t is on the triangle
// (MollerTrumboreIntersection.GRAZING_TOLERANCE)
#define GRAZING_TOLERANCE 0.00390625f
// A direction component under the least normal float is a ray parallel to that axis' faces of the unit cube (slab)
#define SMALLEST_NORMAL 1.17549435e-38f
// A ray whose entry into the unit cube is more than REORIGIN_DISTANCE away starts REORIGIN_MARGIN before the entry, so the
// positions and distances of the traversal are of the size of the cube whatever the camera distance (ESVTTraversal.REORIGIN_*)
#define REORIGIN_DISTANCE 2.0f
#define REORIGIN_MARGIN 0.25f
#define TET_TYPES 6
// Slack on the barycentric bounds of a triangle hit, the same as MollerTrumboreIntersection.BOUNDARY_TOLERANCE: a
// ray in a plane two root tetrahedra share crosses a tetrahedron along edges, where u or v is 0 or u + v is 1
#define BOUNDARY_TOLERANCE 1e-5f
// The float error of a ray's position against a triangle, in the unit cube (MollerTrumboreIntersection.BOUNDARY_FLOAT_ERROR):
// the slack is the larger of BOUNDARY_TOLERANCE and this over the shorter of the triangle's two edges from v0 (that
// is the larger one from an edge under 0.04, a leaf of depth 5 or deeper), so a ray that touches a deep leaf only along
// an edge or at a vertex still enters it
#define BOUNDARY_FLOAT_ERROR 4e-7f
// A cell whose side is under SMALL_CELL is tested from an origin on the ray beside it, with the slack of positions known
// to SMALL_CELL_FLOAT_ERROR (MollerTrumboreIntersection, the same constants)
#define SMALL_CELL 0.000244140625f
#define SMALL_CELL_FLOAT_ERROR 1e-7f

// Slack on the barycentric coordinates of the "origin is inside" test (pointInTetrahedron), the same as
// MollerTrumboreIntersection.INSIDE_TOLERANCE.
#define INSIDE_TOLERANCE 1e-5f

// ============================================================================
// DATA STRUCTURES
// ============================================================================

// Ray data is passed as raw floats to avoid ALL struct alignment issues
// Layout per ray (8 floats = 32 bytes):
//   [0] origin.x, [1] origin.y, [2] origin.z
//   [3] direction.x, [4] direction.y, [5] direction.z
//   [6] tmin, [7] tmax
#define RAY_STRIDE 8

// Helper to extract ray data from raw float buffer
inline float3 getRayOriginFromBuffer(__global const float* rays, int rayIdx) {
    int base = rayIdx * RAY_STRIDE;
    return (float3)(rays[base + 0], rays[base + 1], rays[base + 2]);
}

inline float3 getRayDirectionFromBuffer(__global const float* rays, int rayIdx) {
    int base = rayIdx * RAY_STRIDE;
    return (float3)(rays[base + 3], rays[base + 4], rays[base + 5]);
}

inline float getRayTminFromBuffer(__global const float* rays, int rayIdx) {
    return rays[rayIdx * RAY_STRIDE + 6];
}

inline float getRayTmaxFromBuffer(__global const float* rays, int rayIdx) {
    return rays[rayIdx * RAY_STRIDE + 7];
}

// ESVT Node Structure - 8 bytes (matches ESVTNodeUnified.java)
typedef struct {
    uint childDescriptor;   // [childptr(15)|far(1)|childmask(8)|leafmask(8)]
    uint contourDescriptor; // [contour_ptr(20)|normals(4)|contour(4)|type(3)|clip stamp(1)]
} ESVTNode;

typedef struct {
    uint nodeIdx;
    float tMax;
    int parentType;
    int entryFace;
    int siblingPos;  // front-to-back: resume position (sortedPos) in this level's sorted visit order
    int sortedOrder; // front-to-back: packed sorted order — count in bits 27-24, 3-bit Morton childIdx slots at bits 23-0
    // Store actual parent vertices for correct multi-level traversal
    float3 v0, v1, v2, v3;
} StackEntry;

typedef struct {
    bool hit;
    float t;
    float u;
    float v;
} TriangleHit;

typedef struct {
    bool hit;
    float tEntry;
    float tExit;
    int entryFace;
    int exitFace;
} TetrahedronHit;

// ============================================================================
// LOOKUP TABLES
// ============================================================================

// SIMPLEX_STANDARD[6][4] - 6 types x 4 vertices
// Stored as flat array: type * 4 + vertex
constant float3 SIMPLEX_STANDARD[24] = {
    // Type 0
    (float3)(0,0,0), (float3)(1,0,0), (float3)(1,0,1), (float3)(1,1,1),
    // Type 1
    (float3)(0,0,0), (float3)(1,1,1), (float3)(1,1,0), (float3)(1,0,0),
    // Type 2
    (float3)(0,0,0), (float3)(0,1,0), (float3)(1,1,0), (float3)(1,1,1),
    // Type 3
    (float3)(0,0,0), (float3)(1,1,1), (float3)(0,1,1), (float3)(0,1,0),
    // Type 4
    (float3)(0,0,0), (float3)(0,0,1), (float3)(0,1,1), (float3)(1,1,1),
    // Type 5
    (float3)(0,0,0), (float3)(1,1,1), (float3)(1,0,1), (float3)(0,0,1)
};

// The type of a cube root: node 0 of a tree that covers the whole unit cube. Its child slot k (the childMask
// bit k, k = 0-5) is the root tetrahedron of type k (Luciferase-r8jrw). Below the six roots a node is the Bey
// subdivision of its parent. A tree whose node 0 has a type of 0-5 is the older single-root form: one root
// tetrahedron from SIMPLEX_STANDARD, one sixth of the cube.
#define CUBE_ROOT_TYPE 6

// CUBE_ROOT_SIMPLEX[6][4]: the six root tetrahedra of the unit cube, path-ordered (vertex 0 the anchor corner,
// vertex 3 the opposite corner, the two between them along an edge path), the order of Tet.coordinates().
// ESVTChildGeometry.cubeRootChildVertices carries the same table. SIMPLEX_STANDARD above lists the vertices of
// types 1, 3 and 5 in another order, and Bey children of it are not the lucien tetrahedra.
constant float3 CUBE_ROOT_SIMPLEX[24] = {
    // Type 0
    (float3)(0,0,0), (float3)(1,0,0), (float3)(1,0,1), (float3)(1,1,1),
    // Type 1
    (float3)(0,0,0), (float3)(1,0,0), (float3)(1,1,0), (float3)(1,1,1),
    // Type 2
    (float3)(0,0,0), (float3)(0,1,0), (float3)(1,1,0), (float3)(1,1,1),
    // Type 3
    (float3)(0,0,0), (float3)(0,1,0), (float3)(0,1,1), (float3)(1,1,1),
    // Type 4
    (float3)(0,0,0), (float3)(0,0,1), (float3)(0,1,1), (float3)(1,1,1),
    // Type 5
    (float3)(0,0,0), (float3)(0,0,1), (float3)(1,0,1), (float3)(1,1,1)
};

// PARENT_TYPE_TO_CHILD_TYPE[6][8]
constant int PARENT_TYPE_TO_CHILD_TYPE[48] = {
    0, 0, 0, 0, 4, 5, 2, 1,  // Parent type 0
    1, 1, 1, 1, 3, 2, 5, 0,  // Parent type 1
    2, 2, 2, 2, 0, 1, 4, 3,  // Parent type 2
    3, 3, 3, 3, 5, 4, 1, 2,  // Parent type 3
    4, 4, 4, 4, 2, 3, 0, 5,  // Parent type 4
    5, 5, 5, 5, 1, 0, 3, 4   // Parent type 5
};

// INDEX_TO_BEY_NUMBER[6][8] - converts Morton index to Bey child ID
// ESVT tree stores children in Morton order, but Bey subdivision uses Bey order
// [parentType * 8 + mortonIdx] -> beyIdx
constant int INDEX_TO_BEY_NUMBER[48] = {
    0, 1, 4, 5, 2, 7, 6, 3,  // Parent type 0
    0, 1, 5, 4, 7, 2, 6, 3,  // Parent type 1
    0, 4, 5, 1, 2, 7, 6, 3,  // Parent type 2
    0, 1, 5, 4, 6, 7, 2, 3,  // Parent type 3
    0, 4, 5, 1, 6, 2, 7, 3,  // Parent type 4
    0, 5, 4, 1, 6, 7, 2, 3   // Parent type 5
};


// ============================================================================
// NODE ACCESS FUNCTIONS
// ============================================================================

int getTetType(ESVTNode node) {
    return (node.contourDescriptor >> 1) & 0x7;
}

// Note: Validity is derived from masks, matching Java ESVTNodeUnified.isValid()
// A node is valid if it has children or is a leaf.
bool isValid(ESVTNode node) {
    uint childMask = (node.childDescriptor >> 8) & 0xFFu;
    uint leafMask = node.childDescriptor & 0xFFu;
    return childMask != 0 || leafMask != 0;
}

uint getChildMask(ESVTNode node) {
    return (node.childDescriptor >> 8) & 0xFFu;
}

uint getLeafMask(ESVTNode node) {
    return node.childDescriptor & 0xFFu;
}

bool hasChild(ESVTNode node, int childIdx) {
    return (getChildMask(node) & (1u << childIdx)) != 0;
}

bool isChildLeaf(ESVTNode node, int childIdx) {
    return (getLeafMask(node) & (1u << childIdx)) != 0;
}

uint getChildPtr(ESVTNode node) {
    return (node.childDescriptor >> 17) & 0x7FFFu;
}

bool isFar(ESVTNode node) {
    return (node.childDescriptor & 0x10000u) != 0;
}

uint getChildIndex(__global const int* farPointers, ESVTNode node, int childIdx, uint parentIdx) {
    uint childPtr = getChildPtr(node);
    uint mask = getChildMask(node);
    uint offset = popcount(mask & ((1u << childIdx) - 1u));

    if (isFar(node)) {
        childPtr = (uint) farPointers[childPtr];
    }

    return parentIdx + childPtr + offset;
}

// ============================================================================
// CONTOUR ACCESS FUNCTIONS
// ============================================================================

uint getContourMask(ESVTNode node) {
    return (node.contourDescriptor >> 4) & 0xFu;
}

uint getContourPtr(ESVTNode node) {
    return node.contourDescriptor >> 12;
}

bool hasContour(ESVTNode node, int faceIdx) {
    return (getContourMask(node) & (1u << faceIdx)) != 0;
}

// ============================================================================
// CONTOUR DECODING
// ============================================================================

#define EXP2_NEG25 (1.0f / 33554432.0f)
#define EXP2_NEG26 (1.0f / 67108864.0f)

float3 decodeContourNormal(int value) {
    float x = (float)(value << 14) * EXP2_NEG26;
    float y = (float)(value << 20) * EXP2_NEG26;
    float z = (float)(value << 26) * EXP2_NEG26;
    return (float3)(x, y, z);
}

float2 decodeContourPosThick(int value) {
    float pos = (float)(value << 7) * EXP2_NEG25 * 0.75f;
    float thick = (float)((uint)value) * 0.75f * EXP2_NEG25;
    return (float2)(pos, thick);
}

// Contour frame (Luciferase-r8jrw): a contour plane is n . u = pos, where u is the point measured from the
// tetrahedron's anchor vertex (the minimum corner of its cube, vertex 0) in units of the tetrahedron's size.
// Every caller passes rayOrigin already relative to that anchor (rayOrigin - tetAnchor(...)), and tetScale is
// the tetrahedron's size, so the plane position scales by tetScale. Mirrors ESVTTraversal and raycast_esvt.comp.
float3 tetAnchor(float3 v0, float3 v1, float3 v2, float3 v3) {
    // Component-wise minimum by comparison (macOS OpenCL builtins such as fabs() have crashed; keep to arithmetic)
    float x01 = (v0.x < v1.x) ? v0.x : v1.x;
    float y01 = (v0.y < v1.y) ? v0.y : v1.y;
    float z01 = (v0.z < v1.z) ? v0.z : v1.z;
    float x23 = (v2.x < v3.x) ? v2.x : v3.x;
    float y23 = (v2.y < v3.y) ? v2.y : v3.y;
    float z23 = (v2.z < v3.z) ? v2.z : v3.z;
    return (float3)((x01 < x23) ? x01 : x23, (y01 < y23) ? y01 : y23, (z01 < z23) ? z01 : z23);
}

// The tetrahedron's size: the cube edge, which every tetrahedron of the tree spans (max x minus min x). The CPU
// reader takes it from the vertices the same way; a halving counter would be off by two under the cube root.
float tetSize(float3 v0, float3 v1, float3 v2, float3 v3) {
    float x01 = (v0.x > v1.x) ? v0.x : v1.x;
    float x23 = (v2.x > v3.x) ? v2.x : v3.x;
    float xmax = (x01 > x23) ? x01 : x23;
    return xmax - tetAnchor(v0, v1, v2, v3).x;
}

// Clip a leaf hit to its contour slab (owner decision 2026-12-22; mirrors ESVTTraversal.refineWithContour). Only a
// leaf stamped with the contour clip stamp (bit 0 of the contour descriptor) is clipped: the contours of an earlier
// builder only refine the hit, as before the clip, and never drop a leaf. A contour index at or past contourCount
// (a renderer that has not uploaded contours binds a 4-byte stub) is no contour. The slab
// is pos +- thick / 2 along the normal; the ray's part inside the leaf, [tEntry, tExit], is cut to the part inside
// the slab, and a leaf whose interval is empty is not hit (*missOut = 1). A ray parallel to the slab (no component
// along the normal, to 1e-10) is inside it or outside it for its whole length, by its origin. The hit is at the
// slab's centre plane, held to the clipped interval. A leaf with no slot for the entry face is not clipped.
// rayOrigin is relative to the anchor; tetScale is the tetrahedron's size.
// INPLACE VERSION: Avoids struct return AND fabs() crashes on macOS OpenCL
void refineHitWithContoursInplace(ESVTNode node, int entryFace,
                                   float tEntry, float tExit,
                                   float3 rayOrigin, float3 rayDir,
                                   float tetScale,
                                   __global const int* contours, uint contourCount,
                                   float* tOut, float3* normalOut, int* missOut) {
    *tOut = tEntry;
    *normalOut = (float3)(0.0f);
    *missOut = 0;

    uint contourMask = getContourMask(node);
    if (contourMask == 0u || entryFace < 0) {
        return;
    }

    uint contourPtr = getContourPtr(node);
    uint contourOffset = popcount(contourMask & ((1u << entryFace) - 1u));
    if (contourPtr + contourOffset >= contourCount) {
        return;
    }

    if (hasContour(node, entryFace)) {
        int contour = contours[contourPtr + contourOffset];
        if (contour == 0) {
            return; // 0 is no contour (the producer never writes it; a 4-byte stub holds it)
        }
        float3 contourNormal = decodeContourNormal(contour);
        float2 posThick = decodeContourPosThick(contour);
        float pos = posThick.x * tetScale;
        float halfThick = posThick.y * tetScale * 0.5f;

        float denom = dot(contourNormal, rayDir);
        float originDot = dot(contourNormal, rayOrigin);
        // MANUAL absolute value (fabs() crashes on macOS OpenCL)
        float absDenom = (denom >= 0.0f) ? denom : -denom;
        if ((node.contourDescriptor & 1u) == 0u) {
            // Not stamped: refine the hit to the contour plane when it lies inside the leaf's part of the ray
            if (absDenom > 1e-10f) {
                float refinedT = (pos - originDot) / denom;
                if (refinedT >= tEntry && refinedT <= tExit) {
                    *tOut = refinedT;
                    *normalOut = normalize(contourNormal);
                    if (dot(*normalOut, rayDir) > 0) {
                        *normalOut = -(*normalOut);
                    }
                }
            }
            return;
        }
        if (absDenom > 1e-10f) {
            float t1 = (pos - halfThick - originDot) / denom;
            float t2 = (pos + halfThick - originDot) / denom;
            float tNear = (t1 < t2) ? t1 : t2;
            float tFar = (t1 < t2) ? t2 : t1;
            float lo = (tEntry > tNear) ? tEntry : tNear;
            float hi = (tExit < tFar) ? tExit : tFar;
            if (lo > hi) {
                *missOut = 1;
                return;
            }
            float refinedT = (pos - originDot) / denom;
            float clamped = (refinedT < hi) ? refinedT : hi;
            *tOut = (clamped > lo) ? clamped : lo;
            *normalOut = normalize(contourNormal);
            if (dot(*normalOut, rayDir) > 0) {
                *normalOut = -(*normalOut);
            }
        } else {
            float off = originDot - pos;
            float absOff = (off >= 0.0f) ? off : -off;
            if (absOff > halfThick) {
                *missOut = 1;
            }
        }
    }
}

// ============================================================================
// MOLLER-TRUMBORE RAY-TRIANGLE INTERSECTION
// ============================================================================

// The triangle test's cross and dot, written out in the order javax.vecmath's Vector3f does them, with contraction off
// in each: the cross and dot built-ins (and a contracted a * b - c * d) round differently from the CPU reader's Java, and
// a ray that runs along a face or an edge shared by several leaves (a grid plane, or a diagonal of one) is decided by
// that rounding. With the built-ins up to 1 in 100 hits of such rays differed from the CPU reader's: a wrong leaf, or
// none, on one side or the other. This makes the two readers agree; it does not make either more accurate. The pragma
// is needed, and only Apple's compiler has been tried. The contour clip still uses the built-ins.
float3 exactCross(float3 a, float3 b) {
    #pragma OPENCL FP_CONTRACT OFF
    float x = a.y * b.z - a.z * b.y;
    float y = b.x * a.z - b.z * a.x;
    float z = a.x * b.y - a.y * b.x;
    return (float3)(x, y, z);
}

float exactDot(float3 a, float3 b) {
    #pragma OPENCL FP_CONTRACT OFF
    return a.x * b.x + a.y * b.y + a.z * b.z;
}

// The largest component in magnitude, by comparisons (fabs() can crash on macOS OpenCL)
float maxAbs(float3 v) {
    float x = (v.x >= 0.0f) ? v.x : -v.x;
    float y = (v.y >= 0.0f) ? v.y : -v.y;
    float z = (v.z >= 0.0f) ? v.z : -v.z;
    float xy = (x > y) ? x : y;
    return (xy > z) ? xy : z;
}

// Whether the point at t is on the triangle of edge1 and edge2; s is the origin less their common vertex
bool onTriangle(float t, float3 rayDir, float3 s, float3 edge1, float3 edge2, float tol) {
    #pragma OPENCL FP_CONTRACT OFF
    float3 p = fma((float3)(t), rayDir, s);
    float d11 = exactDot(edge1, edge1), d12 = exactDot(edge1, edge2), d22 = exactDot(edge2, edge2);
    float p1 = exactDot(p, edge1), p2 = exactDot(p, edge2);
    float inverse = 1.0f / (d11 * d22 - d12 * d12);
    float u = (d22 * p1 - d12 * p2) * inverse, v = (d11 * p2 - d12 * p1) * inverse;
    return !(u < -tol || v < -tol || u + v > 1.0f + tol);
}

// ARITHMETIC VERSION: Avoids fabs() which can crash on macOS OpenCL
TriangleHit intersectTriangle(float3 rayOrigin, float3 rayDir,
                              float3 v0, float3 v1, float3 v2, float least, float floatError) {
    TriangleHit result;
    result.hit = false;
    result.t = 1e30f;
    result.u = 0.0f;
    result.v = 0.0f;

    float3 edge1 = v1 - v0;
    float3 edge2 = v2 - v0;

    float3 h = exactCross(rayDir, edge2);
    float a = exactDot(edge1, h);

    // MANUAL absolute value (fabs() can crash on macOS OpenCL)
    float absA = (a >= 0.0f) ? a : -a;
    // Multiplications and comparisons only, which round as the CPU reader's do
    float leastA = DETERMINANT_TOLERANCE * maxAbs(edge1) * maxAbs(edge2) * maxAbs(rayDir);
    if (absA <= leastA) {
        return result;
    }

    float f = 1.0f / a;
    float3 s = rayOrigin - v0;
    float u = f * exactDot(s, h);
    float tol = max(BOUNDARY_TOLERANCE, floatError / min(length(edge1), length(edge2)));

    if (u < -tol || u > 1.0f + tol) {
        return result;
    }

    float3 q = exactCross(s, edge1);
    float v = f * exactDot(rayDir, q);

    if (v < -tol || u + v > 1.0f + tol) {
        return result;
    }

    float t = f * exactDot(edge2, q);

    if (t > least) {
        if (absA <= GRAZING_TOLERANCE * maxAbs(edge1) * maxAbs(edge2) * maxAbs(rayDir)
            && !onTriangle(t, rayDir, s, edge1, edge2, tol)) {
            return result;
        }
        result.hit = true;
        result.t = t;
        result.u = u;
        result.v = v;
    }

    return result;
}

// ============================================================================
// RAY-TETRAHEDRON INTERSECTION
// ============================================================================

// The least of the four barycentric coordinates of p, written as MollerTrumboreIntersection writes it so that the two
// readers round it alike; minus infinity for a flat tetrahedron
float leastBarycentric(float3 p, float3 v0, float3 v1, float3 v2, float3 v3) {
    #pragma OPENCL FP_CONTRACT OFF
    float3 a = v1 - v0;
    float3 b = v2 - v0;
    float3 c = v3 - v0;
    float3 d = p - v0;
    float3 bc = exactCross(b, c);
    float det = exactDot(a, bc);
    if (det > -1e-30f && det < 1e-30f) {
        return -INFINITY;
    }
    float inv = 1.0f / det;
    float l1 = exactDot(d, bc) * inv;
    float l2 = exactDot(a, exactCross(d, c)) * inv;
    float l3 = exactDot(a, exactCross(b, d)) * inv;
    float l0 = 1.0f - l1 - l2 - l3;
    return fmin(fmin(l0, l1), fmin(l2, l3));
}

// True when p is inside the tetrahedron (v0..v3) or within rounding of its boundary: all four barycentric
// coordinates are at least -INSIDE_TOLERANCE.
bool pointInTetrahedron(float3 p, float3 v0, float3 v1, float3 v2, float3 v3) {
    return leastBarycentric(p, v0, v1, v2, v3) >= -INSIDE_TOLERANCE;
}

// Inside with no slack: in the tetrahedron's box and with no barycentric coordinate below 0
bool strictlyInside(float3 p, float3 v0, float3 v1, float3 v2, float3 v3) {
    float3 low = fmin(fmin(v0, v1), fmin(v2, v3));
    float3 high = fmax(fmax(v0, v1), fmax(v2, v3));
    return p.x >= low.x && p.y >= low.y && p.z >= low.z && p.x <= high.x && p.y <= high.y && p.z <= high.z
           && leastBarycentric(p, v0, v1, v2, v3) >= 0.0f;
}

// What a ray hits of the four faces of a tetrahedron: how many, and the nearest and farthest of them
typedef struct {
    int count;
    int minFace;
    int maxFace;
    float tMin;
    float tMax;
} FaceHits;

void addFace(FaceHits* faces, int face, TriangleHit tri) {
    if (tri.hit) {
        faces->count++;
        if (tri.t < faces->tMin) { faces->tMin = tri.t; faces->minFace = face; }
        if (tri.t > faces->tMax) { faces->tMax = tri.t; faces->maxFace = face; }
    }
}

// Face i is opposite vertex i
FaceHits castFaces(float3 rayOrigin, float3 rayDir, float3 v0, float3 v1, float3 v2, float3 v3, float least,
                   float floatError) {
    FaceHits faces;
    faces.count = 0;
    faces.minFace = -1;
    faces.maxFace = -1;
    faces.tMin = 1e30f;
    faces.tMax = -1e30f;
    addFace(&faces, 0, intersectTriangle(rayOrigin, rayDir, v1, v2, v3, least, floatError));
    addFace(&faces, 1, intersectTriangle(rayOrigin, rayDir, v0, v2, v3, least, floatError));
    addFace(&faces, 2, intersectTriangle(rayOrigin, rayDir, v0, v1, v3, least, floatError));
    addFace(&faces, 3, intersectTriangle(rayOrigin, rayDir, v0, v1, v2, least, floatError));
    return faces;
}

// INTEGER-BASED tetrahedron intersection (avoids macOS OpenCL crash patterns)
// Uses face index comparison instead of float equality to detect edge/inside cases
void intersectTetrahedronInplace(float3 rayOrigin, float3 rayDir,
                                 float3 v0, float3 v1, float3 v2, float3 v3,
                                 bool* hitOut, float* tEntryOut, float* tExitOut,
                                 int* entryFaceOut, int* exitFaceOut) {
    // Every edge of a tetrahedron of a tree has the cell's side as its largest component. A small cell is tested from an
    // origin on the ray at about its own distance, base further on; a hit must still be ahead of the ray's own origin
    float base = 0.0f;
    float3 from = rayOrigin;
    float floatError = BOUNDARY_FLOAT_ERROR;
    if (maxAbs(v1 - v0) < SMALL_CELL) {
        floatError = SMALL_CELL_FLOAT_ERROR;
        float along = exactDot(v0 - rayOrigin, rayDir) / exactDot(rayDir, rayDir);
        if (along > 0.0f) {
            base = along;
            from = fma((float3)(base), rayDir, rayOrigin);
        }
    }
    FaceHits faces = castFaces(from, rayDir, v0, v1, v2, v3, -base, floatError);
    int hitCount = faces.count;
    int minFace = faces.minFace;
    int maxFace = faces.maxFace;
    float tMin = faces.tMin;
    float tMax = faces.tMax;

    // Integer-based hit determination (avoids float == comparison crash on macOS)
    // Cases, in the order MollerTrumboreIntersection takes them:
    //   a forward hit and the origin inside with no slack: the ray only leaves. Asked first, because a ray aimed at an
    //     edge crosses the two faces of that edge at distances that differ by rounding, which reads as entry and exit
    //   hitCount >= 2 with minFace != maxFace: Valid intersection (normal or edge hit)
    //   one forward distance (one hit, or two at one t where the ray leaves through an edge) with positive t: Ray
    //     starts inside tetrahedron, when the origin is inside it within rounding. A ray that grazes a tetrahedron it
    //     does not start in (for example a ray lying in the plane that two root tetrahedra share) also gives one forward
    //     distance; it is a miss, not a hit at t = 0 (Luciferase-r8jrw).
    //   two or more faces at one distance otherwise: test once more from an origin at that distance
    //   Otherwise: Miss
    bool hit = false;
    if (hitCount >= 1 && maxFace >= 0 && tMax > -base && strictlyInside(rayOrigin, v0, v1, v2, v3)) {
        hit = true;
        minFace = maxFace;
        tMin = -base;
    } else if (hitCount >= 2 && minFace != maxFace) {
        hit = true;
        if (tMin <= -base) {
            tMin = -base;  // Ray starts inside
        }
    } else if (hitCount >= 1 && maxFace >= 0 && tMax > -base && pointInTetrahedron(rayOrigin, v0, v1, v2, v3)) {
        hit = true;
        tMin = -base;  // Ray starts inside
    } else if (hitCount >= 2) {
        // The entry and exit of the cell round to one float distance: from an origin on the ray at that distance a float
        // step is far smaller. Kept only with an entry and an exit.
        float shift = base + tMin;
        float3 nearOrigin = fma((float3)(shift), rayDir, rayOrigin);
        FaceHits again = castFaces(nearOrigin, rayDir, v0, v1, v2, v3, -shift, floatError);
        if (again.count >= 2 && again.minFace != again.maxFace) {
            hit = true;
            minFace = again.minFace;
            maxFace = again.maxFace;
            base = shift;
            tMin = again.tMin;
            tMax = again.tMax;
        }
    }
    tMin += base;
    tMax += base;

    *hitOut = hit;
    *tEntryOut = tMin;
    *tExitOut = tMax;
    *entryFaceOut = minFace;
    *exitFaceOut = maxFace;
}

// Wrapper that returns struct (for compatibility) - may crash on some OpenCL implementations
TetrahedronHit intersectTetrahedron(float3 rayOrigin, float3 rayDir,
                                    float3 v0, float3 v1, float3 v2, float3 v3) {
    TetrahedronHit result;
    intersectTetrahedronInplace(rayOrigin, rayDir, v0, v1, v2, v3,
                                &result.hit, &result.tEntry, &result.tExit,
                                &result.entryFace, &result.exitFace);
    return result;
}

// ============================================================================
// RAY-AABB (UNIT CUBE) INTERSECTION
// ============================================================================
//
// This is the root-level test: it admits any ray that crosses the unit cube. The kernel
// then descends from the cube root's six root tetrahedra (which tile the cube) by Bey
// subdivision. A single-root tree (node 0 of type 0-5) starts from SIMPLEX_STANDARD[rootType]
// instead, one sixth of the cube, and only that part is drawn.

typedef struct {
    bool hit;
    float tEntry;
    float tExit;
    int entryFace;  // 0=+X, 1=-X, 2=+Y, 3=-Y, 4=+Z, 5=-Z
} AABBHit;

// The distances at which the ray enters and leaves the space between the planes 0 and 1 of one axis. A component under
// the least normal float is a parallel ray: everywhere between them, or nowhere, by the origin (the planes included).
// As MollerTrumboreIntersection.slab.
void slab(float origin, float dir, float* nearOut, float* farOut) {
    if (dir < SMALLEST_NORMAL && dir > -SMALLEST_NORMAL) {
        bool between = origin >= 0.0f && origin <= 1.0f;
        *nearOut = between ? -INFINITY : INFINITY;
        *farOut = between ? INFINITY : -INFINITY;
        return;
    }
    float inverse = 1.0f / dir;
    float t1 = (0.0f - origin) * inverse;
    float t2 = (1.0f - origin) * inverse;
    *nearOut = (t1 < t2) ? t1 : t2;
    *farOut = (t1 < t2) ? t2 : t1;
}

// Ray-AABB intersection for unit cube [0,1]^3
// Uses slab method with proper handling of direction signs
void intersectUnitCubeInplace(float3 rayOrigin, float3 rayDir,
                               bool* hitOut, float* tEntryOut, float* tExitOut,
                               int* entryFaceOut) {
    // Compute t values for each slab (avoid struct return)
    float txMin, txMax, tyMin, tyMax, tzMin, tzMax;
    slab(rayOrigin.x, rayDir.x, &txMin, &txMax);
    slab(rayOrigin.y, rayDir.y, &tyMin, &tyMax);
    slab(rayOrigin.z, rayDir.z, &tzMin, &tzMax);

    // Find overall entry/exit and track entry face
    float tEntry = txMin;
    int entryFace = (rayDir.x >= 0.0f) ? 1 : 0;  // -X or +X face

    if (tyMin > tEntry) {
        tEntry = tyMin;
        entryFace = (rayDir.y >= 0.0f) ? 3 : 2;  // -Y or +Y face
    }
    if (tzMin > tEntry) {
        tEntry = tzMin;
        entryFace = (rayDir.z >= 0.0f) ? 5 : 4;  // -Z or +Z face
    }

    float tExit = txMax;
    if (tyMax < tExit) tExit = tyMax;
    if (tzMax < tExit) tExit = tzMax;

    // Check for valid intersection
    bool hit = (tEntry <= tExit) && (tExit > 0.0f);

    // If ray starts inside cube, entry is at origin
    if (hit && tEntry < 0.0f) {
        tEntry = 0.0f;
        // Determine which face is closest for entry direction
        // (simplified - octant-based would be more precise)
        if (rayOrigin.x < 0.5f) entryFace = (rayDir.x >= 0.0f) ? 1 : 0;
        else entryFace = (rayDir.x >= 0.0f) ? 0 : 1;
    }

    *hitOut = hit;
    *tEntryOut = tEntry;
    *tExitOut = tExit;
    *entryFaceOut = entryFace;
}

// ============================================================================
// CHILD VERTICES (BEY SUBDIVISION)
// ============================================================================

// Computes child tetrahedron vertices using Bey 8-way subdivision.
// CRITICAL: Takes ACTUAL parent vertices, not canonical SIMPLEX_STANDARD positions.
// This enables correct multi-level traversal where parent positions vary.
// In Bey subdivision, children fill the parent completely using edge midpoints.
//
// IMPORTANT: mortonIdx is the child index in MORTON order (as stored in ESVT tree).
// We must convert it to BEY order using INDEX_TO_BEY_NUMBER[parentType] to get
// the correct geometric position.
void getChildVerticesFromParent(float3 pv0, float3 pv1, float3 pv2, float3 pv3,
                                int mortonIdx, int parentType,
                                float3* cv0, float3* cv1, float3* cv2, float3* cv3) {
    // The cube root: child slot k is the type-k root tetrahedron; the parent's vertices are not read
    if (parentType == CUBE_ROOT_TYPE) {
        *cv0 = CUBE_ROOT_SIMPLEX[mortonIdx * 4 + 0];
        *cv1 = CUBE_ROOT_SIMPLEX[mortonIdx * 4 + 1];
        *cv2 = CUBE_ROOT_SIMPLEX[mortonIdx * 4 + 2];
        *cv3 = CUBE_ROOT_SIMPLEX[mortonIdx * 4 + 3];
        return;
    }

    // Convert Morton index to Bey index
    int beyIdx = INDEX_TO_BEY_NUMBER[parentType * 8 + mortonIdx];

    // Edge midpoints of the ACTUAL parent tetrahedron
    float3 m01 = (pv0 + pv1) * 0.5f;
    float3 m02 = (pv0 + pv2) * 0.5f;
    float3 m03 = (pv0 + pv3) * 0.5f;
    float3 m12 = (pv1 + pv2) * 0.5f;
    float3 m13 = (pv1 + pv3) * 0.5f;
    float3 m23 = (pv2 + pv3) * 0.5f;

    // Corner children (Bey 0-3): one parent vertex + three edge midpoints from that vertex
    // Interior children (Bey 4-7): four edge midpoints (octahedral region subdivided)
    // The vertex ORDER is the Bey order of ESVTChildGeometry.childVertices (corner children 1-3 put the midpoint
    // first), because a child's own children take their order from it.
    switch (beyIdx) {
        case 0: *cv0 = pv0; *cv1 = m01; *cv2 = m02; *cv3 = m03; break;
        case 1: *cv0 = m01; *cv1 = pv1; *cv2 = m12; *cv3 = m13; break;
        case 2: *cv0 = m02; *cv1 = m12; *cv2 = pv2; *cv3 = m23; break;
        case 3: *cv0 = m03; *cv1 = m13; *cv2 = m23; *cv3 = pv3; break;
        case 4: *cv0 = m01; *cv1 = m02; *cv2 = m03; *cv3 = m13; break;
        case 5: *cv0 = m01; *cv1 = m02; *cv2 = m12; *cv3 = m13; break;
        case 6: *cv0 = m02; *cv1 = m03; *cv2 = m13; *cv3 = m23; break;
        case 7: *cv0 = m02; *cv1 = m12; *cv2 = m13; *cv3 = m23; break;
    }
}

// Legacy wrapper for root level (uses SIMPLEX_STANDARD)
void getChildVertices(int parentType, int childIdx, float scale,
                      float3* cv0, float3* cv1, float3* cv2, float3* cv3) {
    float3 pv0 = SIMPLEX_STANDARD[parentType * 4 + 0];
    float3 pv1 = SIMPLEX_STANDARD[parentType * 4 + 1];
    float3 pv2 = SIMPLEX_STANDARD[parentType * 4 + 2];
    float3 pv3 = SIMPLEX_STANDARD[parentType * 4 + 3];
    getChildVerticesFromParent(pv0, pv1, pv2, pv3, childIdx, parentType, cv0, cv1, cv2, cv3);
}

// ============================================================================
// MAIN TRAVERSAL KERNEL
// ============================================================================

__kernel void traverseESVT(
    __global const float* rays,       // Raw float buffer, 8 floats per ray (arg 0)
    __global const ESVTNode* nodes,   // Node array (arg 1)
    __global const int* farPointers,  // Far-pointer indirection table (arg 2; may be a 4-byte stub)
    __global const int* contours,     // Contour data (arg 3)
    __global float4* hitResults,      // xyz = hit point, w = distance (arg 4)
    __global float4* hitNormals,      // xyz = normal, w = 1 if hit (arg 5)
    const uint maxDepth,              // (arg 6)
    const uint contourCount,          // Number of ints in the contour buffer; a larger index is no contour (arg 7)
    const uint rayCount)              // Rays in rays[] and entries in hitResults[] and hitNormals[] (arg 8)
    // Note: sceneMin/sceneMax removed - root tetrahedron uses SIMPLEX_STANDARD
{
    int gid = get_global_id(0);
    // The global size is rounded up to the work group size: a work item past the last ray has nothing to read or write
    if ((uint) gid >= rayCount) {
        return;
    }

    // Extract ray data from raw float buffer (avoids ALL struct alignment issues)
    float3 rayOrigin = getRayOriginFromBuffer(rays, gid);
    float3 rayDir = getRayDirectionFromBuffer(rays, gid);

    // EARLY DIAGNOSTIC: Show ray origin as color to verify data transfer
    // This outputs BEFORE any intersection logic
    // Set to 1 to enable early ray data diagnostic
    #if 0
    hitResults[gid] = (float4)(rayOrigin.x, rayOrigin.y, rayOrigin.z, 1.0f);
    hitNormals[gid] = (float4)(fabs(rayDir.x), fabs(rayDir.y), fabs(rayDir.z), 1.0f);
    return;
    #endif

    // Initialize results - DIAGNOSTIC: Start with dark blue background
    hitResults[gid] = (float4)(0.0f, 0.0f, 0.0f, -1.0f);
    hitNormals[gid] = (float4)(0.0f, 0.0f, 0.0f, 0.0f);  // No hit initially

    // DEBUG: Output cyan to verify kernel reaches this point
    // Set to 1 to enable
    #if 0
    hitResults[gid] = (float4)(0.0f, 1.0f, 1.0f, 1.0f);  // Cyan
    hitNormals[gid] = (float4)(0.0f, 0.0f, 1.0f, 1.0f);
    return;
    #endif

    // The direction is taken as given, zero components and all, as in ESVTTraversal: only the unit cube test divides by
    // one, and it treats a zero exactly (slab)

    // Local stack
    StackEntry stack[CAST_STACK_DEPTH];
    for (int i = 0; i < CAST_STACK_DEPTH; i++) {
        stack[i].nodeIdx = 0xFFFFFFFFu;
        stack[i].siblingPos = 0;
        stack[i].sortedOrder = 0;
    }

    // Get root node
    ESVTNode rootNode = nodes[0];
    if (!isValid(rootNode)) {
        // DIAGNOSTIC: Magenta = invalid root node
        hitResults[gid] = (float4)(1.0f, 0.0f, 1.0f, 0.1f);
        hitNormals[gid] = (float4)(0.0f, 1.0f, 0.0f, 1.0f);
        return;
    }

    int rootType = getTetType(rootNode);

    // DEBUG: Yellow = passed root validity check
    // Set to 1 to enable
    #if 0
    hitResults[gid] = (float4)(1.0f, 1.0f, 0.0f, 1.0f);  // Yellow
    hitNormals[gid] = (float4)(0.5f, 0.5f, 0.0f, 1.0f);
    return;
    #endif

    // Get root tetrahedron vertices from canonical positions (for Bey child subdivision)
    // NOTE: These are used for CHILD vertex computation, NOT for root bounds testing.
    // The Tetree uses CUBIC subdivision internally, so root bounds are the full [0,1]^3 cube.
    // A cube root (type 6) has no vertices of its own: its child slots are the six root tetrahedra, taken from
    // CUBE_ROOT_SIMPLEX by getChildVerticesFromParent. A single-root tree starts from its simplex.
    float3 pv0 = (float3)(0.0f);
    float3 pv1 = (float3)(0.0f);
    float3 pv2 = (float3)(0.0f);
    float3 pv3 = (float3)(0.0f);
    if (rootType != CUBE_ROOT_TYPE) {
        pv0 = SIMPLEX_STANDARD[rootType * 4 + 0];
        pv1 = SIMPLEX_STANDARD[rootType * 4 + 1];
        pv2 = SIMPLEX_STANDARD[rootType * 4 + 2];
        pv3 = SIMPLEX_STANDARD[rootType * 4 + 3];
    }

    // =========================================================================
    // ROOT INTERSECTION: the unit cube
    // =========================================================================
    // This test admits any ray that crosses the unit cube. A cube root covers all of it with its six children; a
    // single-root tree draws only the part inside its root simplex (one sixth of the cube).

    // Test ray-root intersection using CUBE bounds [0,1]^3
    float rootHit_tEntry = 1e30f;
    float rootHit_tExit = -1e30f;
    int rootHit_entryFace = -1;
    bool rootCubeHit = false;

    intersectUnitCubeInplace(rayOrigin, rayDir,
                              &rootCubeHit, &rootHit_tEntry, &rootHit_tExit,
                              &rootHit_entryFace);

    // Re-origin (ESVTTraversal.castRay): move a far ray to start 0.25 before the cube, with one rounding (fma), and take
    // the cube's entry and exit again from there; tShift is added back to the distance reported.
    float tShift = 0.0f;
    if (rootCubeHit) {
        float givenLength = length(rayDir);
        if (rootHit_tEntry * givenLength > REORIGIN_DISTANCE) {
            tShift = rootHit_tEntry - REORIGIN_MARGIN / givenLength;
            rayOrigin = fma((float3)(tShift), rayDir, rayOrigin);
            intersectUnitCubeInplace(rayOrigin, rayDir,
                                      &rootCubeHit, &rootHit_tEntry, &rootHit_tExit,
                                      &rootHit_entryFace);
        }
    }

    // Map cube entry face (0-5: +X,-X,+Y,-Y,+Z,-Z) to tetrahedral entry face (0-3)
    // For the S0 tree, we use entry face 0 (opposite v0) as default for cube entries
    // The actual child ordering will be determined by ray direction, not entry face
    int tetEntryFace = 0;  // Start with face 0, traversal will check all children

    // If cube was hit, proceed with traversal
    if (rootCubeHit) {
        // Initialize traversal state
        // CRITICAL: Track actual parent vertices for correct multi-level traversal
        uint parentIdx = 0u;
        int parentType = rootType;
        int entryFace = tetEntryFace;  // Use tet entry face, not cube face
        float tMinLocal = rootHit_tEntry;
        float tMaxLocal = rootHit_tExit;
        int scale = CAST_STACK_DEPTH - 1;
        float scaleExp2 = 1.0f;
        // front-to-back: sorted position (index into the sorted visit order per level)
        int sortedPos = 0;
        // The packed visit order of the level sortedPos is a position in. Read it from the stack at a pop, with the rest
        // of the state. Most of the builds tried that read it later, in the RESUME branch or at the top of the loop,
        // answered some rays wrongly on an Apple M5 Pro (macOS 27.0.1), clustered in blocks of 32 consecutive work items.
        // Why is not known (Luciferase-8znoq.73).
        int packedOrder = 0;
        int iter = 0;

        // Track best hit (using float flag to avoid conditional crash)
        float bestT = 1e30f;
        float3 bestHitPoint = (float3)(0.0f);
        float3 bestHitNormal = (float3)(0.0f, 1.0f, 0.0f);
        float foundLeafFlag = 0.0f;  // 0.0 = no leaf, 1.0 = found leaf

        // Main traversal loop
        while (scale < CAST_STACK_DEPTH && iter < MAX_RAYCAST_ITERATIONS) {
            iter++;

            ESVTNode node = nodes[parentIdx];
            if (!isValid(node)) {
                scale++;
                if (scale >= CAST_STACK_DEPTH || stack[scale].nodeIdx == 0xFFFFFFFFu) {
                    break;
                }
                // Restore state including parent vertices
                parentIdx = stack[scale].nodeIdx;
                tMaxLocal = stack[scale].tMax;
                parentType = stack[scale].parentType;
                entryFace = stack[scale].entryFace;
                sortedPos = stack[scale].siblingPos;  // Resume from saved sorted position
                packedOrder = stack[scale].sortedOrder;
                pv0 = stack[scale].v0;
                pv1 = stack[scale].v1;
                pv2 = stack[scale].v2;
                pv3 = stack[scale].v3;
                scaleExp2 *= 2.0f;
                continue;
            }

            // -----------------------------------------------------------------------
            // Front-to-back: collect intersecting children, insertion-sort by tEntry,
            // visit in sorted order, prune when next tEntry >= bestT.
            //
            // On first entry to this node: sortedPos == 0, collect all candidates.
            // On resume (after pop): sortedPos > 0, use the stored packed order.
            // Mirrors ESVTTraversal.java castRay exactly: same loop, same comparator.
            // -----------------------------------------------------------------------
            bool descended = false;

            if (sortedPos == 0) {
                // ----- COLLECT: scan all 8 Morton children, compute intersections -----
                float candidateTEntry[8];
                int candidateIdx[8];
                int nCandidates = 0;
                for (int childIdx = 0; childIdx < 8; childIdx++) {
                    if (!hasChild(node, childIdx)) {
                        continue;
                    }
                    // childIdx is in Morton order; getChildVerticesFromParent converts to Bey order
                    float3 sv0, sv1, sv2, sv3;
                    getChildVerticesFromParent(pv0, pv1, pv2, pv3, childIdx, parentType, &sv0, &sv1, &sv2, &sv3);
                    bool scanHit_hit;
                    float scanHit_tEntry, scanHit_tExit;
                    int scanHit_entryFace, scanHit_exitFace;
                    intersectTetrahedronInplace(rayOrigin, rayDir, sv0, sv1, sv2, sv3,
                                                &scanHit_hit, &scanHit_tEntry, &scanHit_tExit,
                                                &scanHit_entryFace, &scanHit_exitFace);
                    if (!scanHit_hit) {
                        continue;
                    }
                    candidateTEntry[nCandidates] = scanHit_tEntry;
                    candidateIdx[nCandidates] = childIdx;
                    nCandidates++;
                }

                // ----- INSERTION SORT ascending by tEntry, tiebreak childIdx ascending -----
                // Direct tandem sort of the two parallel arrays; max 8 elements.
                for (int i = 1; i < nCandidates; i++) {
                    float ti = candidateTEntry[i];
                    int ci = candidateIdx[i];
                    int j = i - 1;
                    while (j >= 0 && (candidateTEntry[j] > ti
                                      || (candidateTEntry[j] == ti && candidateIdx[j] > ci))) {
                        candidateTEntry[j + 1] = candidateTEntry[j];
                        candidateIdx[j + 1] = candidateIdx[j];
                        j--;
                    }
                    candidateTEntry[j + 1] = ti;
                    candidateIdx[j + 1] = ci;
                }

                int childCount = nCandidates;
                // Pack sorted childIdx order: count in bits 27-24, 3-bit slots at bits 23-0
                packedOrder = (childCount & 0xF) << 24;
                for (int i = 0; i < childCount; i++) {
                    packedOrder |= (candidateIdx[i] & 0x7) << (21 - i * 3);
                }

                // ----- VISIT in sorted order, PRUNE when tEntry >= bestT -----
                for (int si = 0; si < childCount; si++) {
                    int childIdx = candidateIdx[si];

                    // front-to-back: prune — next ordered child's tEntry >= bestT → BREAK
                    // (sorted ⇒ all remaining also >= bestT, cannot improve result)
                    if (candidateTEntry[si] >= bestT) {
                        break; // prune: next tEntry >= bestT, break
                    }

                    // Re-derive vertices and full intersection result for this child
                    float3 cv0, cv1, cv2, cv3;
                    getChildVerticesFromParent(pv0, pv1, pv2, pv3, childIdx, parentType, &cv0, &cv1, &cv2, &cv3);
                    bool childHit_hit;
                    float childHit_tEntry, childHit_tExit;
                    int childHit_entryFace, childHit_exitFace;
                    intersectTetrahedronInplace(rayOrigin, rayDir, cv0, cv1, cv2, cv3,
                                                &childHit_hit, &childHit_tEntry, &childHit_tExit,
                                                &childHit_entryFace, &childHit_exitFace);
                    if (!childHit_hit) {
                        continue;
                    }

                    // Check if leaf
                    if (isChildLeaf(node, childIdx)) {
                        uint childNodeIdx = getChildIndex(farPointers, node, childIdx, parentIdx);
                        ESVTNode childNode = nodes[childNodeIdx];
                        float childScale = tetSize(cv0, cv1, cv2, cv3);

                        // Use inplace version to avoid struct return
                        float contourT;
                        float3 contourNormal;
                        int contourMiss;
                        refineHitWithContoursInplace(
                            childNode, childHit_entryFace, childHit_tEntry, childHit_tExit,
                            rayOrigin - tetAnchor(cv0, cv1, cv2, cv3), rayDir, childScale, contours, contourCount,
                            &contourT, &contourNormal, &contourMiss);
                        if (contourMiss != 0) {
                            continue; // the slab misses the ray inside this leaf
                        }

                        // Found valid leaf hit - check if it's closer
                        if (contourT < bestT) {
                            bestT = contourT;
                            bestHitPoint = rayOrigin + rayDir * contourT;

                            // Calculate normal
                            float normalLen = length(contourNormal);
                            if (normalLen > 0.5f) {
                                bestHitNormal = contourNormal;
                            } else {
                                // Compute face normal based on entry face
                                float3 fv0, fv1, fv2;
                                int ef = childHit_entryFace;
                                // Use safe indexing to select face vertices
                                if (ef == 0) { fv0 = cv1; fv1 = cv2; fv2 = cv3; }
                                else if (ef == 1) { fv0 = cv0; fv1 = cv2; fv2 = cv3; }
                                else if (ef == 2) { fv0 = cv0; fv1 = cv1; fv2 = cv3; }
                                else { fv0 = cv0; fv1 = cv1; fv2 = cv2; }

                                bestHitNormal = normalize(cross(fv1 - fv0, fv2 - fv0));
                                if (dot(bestHitNormal, rayDir) > 0) {
                                    bestHitNormal = -bestHitNormal;
                                }
                            }
                            foundLeafFlag = 1.0f;
                        }
                        // Continue to check other children at same level (may find closer hit)
                        continue;
                    }

                    // Non-leaf - push and descend
                    // Save current state including parent vertices + packed sorted order
                    stack[scale].nodeIdx = parentIdx;
                    stack[scale].tMax = tMaxLocal;
                    stack[scale].parentType = parentType;
                    stack[scale].entryFace = entryFace;
                    stack[scale].siblingPos = si + 1;  // Resume at next slot in sorted order
                    stack[scale].sortedOrder = packedOrder;
                    stack[scale].v0 = pv0;
                    stack[scale].v1 = pv1;
                    stack[scale].v2 = pv2;
                    stack[scale].v3 = pv3;

                    // Update state for child - child vertices become new parent vertices
                    parentIdx = getChildIndex(farPointers, node, childIdx, parentIdx);
                    // The child's type is stored in its node (the CPU reader reads it the same way); under the
                    // cube root it is the slot index, which the builder writes
                    parentType = getTetType(nodes[parentIdx]);
                    entryFace = (childHit_entryFace >= 0) ? childHit_entryFace : 0;
                    tMinLocal = childHit_tEntry;
                    tMaxLocal = childHit_tExit;
                    pv0 = cv0;
                    pv1 = cv1;
                    pv2 = cv2;
                    pv3 = cv3;
                    scale--;
                    scaleExp2 *= 0.5f;
                    sortedPos = 0;
                    descended = true;
                    break;
                }

            } else {
                // ----- RESUME: popped back to this node; continue sorted-order visit -----
                int childCount = (packedOrder >> 24) & 0xF;

                for (int si = sortedPos; si < childCount; si++) {
                    int childIdx = (packedOrder >> (21 - si * 3)) & 0x7;

                    // Re-derive vertices + re-intersect (resume re-intersects, no stored tEntry)
                    float3 cv0, cv1, cv2, cv3;
                    getChildVerticesFromParent(pv0, pv1, pv2, pv3, childIdx, parentType, &cv0, &cv1, &cv2, &cv3);
                    bool childHit_hit;
                    float childHit_tEntry, childHit_tExit;
                    int childHit_entryFace, childHit_exitFace;
                    intersectTetrahedronInplace(rayOrigin, rayDir, cv0, cv1, cv2, cv3,
                                                &childHit_hit, &childHit_tEntry, &childHit_tExit,
                                                &childHit_entryFace, &childHit_exitFace);
                    if (!childHit_hit) {
                        continue;
                    }

                    // front-to-back: prune — next ordered child's tEntry >= bestT → BREAK
                    if (childHit_tEntry >= bestT) {
                        break; // prune: next tEntry >= bestT, break
                    }

                    // Check if leaf
                    if (isChildLeaf(node, childIdx)) {
                        uint childNodeIdx = getChildIndex(farPointers, node, childIdx, parentIdx);
                        ESVTNode childNode = nodes[childNodeIdx];
                        float childScale = tetSize(cv0, cv1, cv2, cv3);

                        // Use inplace version to avoid struct return
                        float contourT;
                        float3 contourNormal;
                        int contourMiss;
                        refineHitWithContoursInplace(
                            childNode, childHit_entryFace, childHit_tEntry, childHit_tExit,
                            rayOrigin - tetAnchor(cv0, cv1, cv2, cv3), rayDir, childScale, contours, contourCount,
                            &contourT, &contourNormal, &contourMiss);
                        if (contourMiss != 0) {
                            continue; // the slab misses the ray inside this leaf
                        }

                        // Found valid leaf hit - check if it's closer
                        if (contourT < bestT) {
                            bestT = contourT;
                            bestHitPoint = rayOrigin + rayDir * contourT;

                            // Calculate normal
                            float normalLen = length(contourNormal);
                            if (normalLen > 0.5f) {
                                bestHitNormal = contourNormal;
                            } else {
                                // Compute face normal based on entry face
                                float3 fv0, fv1, fv2;
                                int ef = childHit_entryFace;
                                // Use safe indexing to select face vertices
                                if (ef == 0) { fv0 = cv1; fv1 = cv2; fv2 = cv3; }
                                else if (ef == 1) { fv0 = cv0; fv1 = cv2; fv2 = cv3; }
                                else if (ef == 2) { fv0 = cv0; fv1 = cv1; fv2 = cv3; }
                                else { fv0 = cv0; fv1 = cv1; fv2 = cv2; }

                                bestHitNormal = normalize(cross(fv1 - fv0, fv2 - fv0));
                                if (dot(bestHitNormal, rayDir) > 0) {
                                    bestHitNormal = -bestHitNormal;
                                }
                            }
                            foundLeafFlag = 1.0f;
                        }
                        // Continue to check other children at same level (may find closer hit)
                        continue;
                    }

                    // Non-leaf - push and descend
                    // Save current state including parent vertices + packed sorted order
                    stack[scale].nodeIdx = parentIdx;
                    stack[scale].tMax = tMaxLocal;
                    stack[scale].parentType = parentType;
                    stack[scale].entryFace = entryFace;
                    stack[scale].siblingPos = si + 1;  // Resume at next slot in sorted order
                    stack[scale].sortedOrder = packedOrder;
                    stack[scale].v0 = pv0;
                    stack[scale].v1 = pv1;
                    stack[scale].v2 = pv2;
                    stack[scale].v3 = pv3;

                    // Update state for child - child vertices become new parent vertices
                    parentIdx = getChildIndex(farPointers, node, childIdx, parentIdx);
                    // The child's type is stored in its node (the CPU reader reads it the same way); under the
                    // cube root it is the slot index, which the builder writes
                    parentType = getTetType(nodes[parentIdx]);
                    entryFace = (childHit_entryFace >= 0) ? childHit_entryFace : 0;
                    tMinLocal = childHit_tEntry;
                    tMaxLocal = childHit_tExit;
                    pv0 = cv0;
                    pv1 = cv1;
                    pv2 = cv2;
                    pv3 = cv3;
                    scale--;
                    scaleExp2 *= 0.5f;
                    sortedPos = 0;
                    descended = true;
                    break;
                }
            }

            if (!descended) {
                if (scale >= CAST_STACK_DEPTH - 1) {
                    break;
                }

                scale++;
                scaleExp2 *= 2.0f;

                if (stack[scale].nodeIdx == 0xFFFFFFFFu) {
                    break;
                }

                // Restore state including parent vertices
                parentIdx = stack[scale].nodeIdx;
                tMaxLocal = stack[scale].tMax;
                parentType = stack[scale].parentType;
                entryFace = stack[scale].entryFace;
                sortedPos = stack[scale].siblingPos;  // Resume from saved sorted position
                packedOrder = stack[scale].sortedOrder;
                pv0 = stack[scale].v0;
                pv1 = stack[scale].v1;
                pv2 = stack[scale].v2;
                pv3 = stack[scale].v3;
            }
        }

        // Output: leaf hit wins; root-without-leaf is a MISS (w=0, not a hit)
        if (foundLeafFlag > 0.5f) {
            // Leaf hit: output hit point, distance, and the real geometric normal
            hitResults[gid] = (float4)(bestHitPoint.x, bestHitPoint.y, bestHitPoint.z, bestT + tShift);
            hitNormals[gid] = (float4)(bestHitNormal.x, bestHitNormal.y, bestHitNormal.z, 1.0f);
        } else {
            // root-without-leaf is a MISS — same shape as the root-miss branch below
            hitResults[gid] = (float4)(0.0f, 0.0f, 0.0f, -1.0f);
            hitNormals[gid] = (float4)(0.0f, 0.0f, 0.0f, 0.0f); // w=0: no hit
        }
    } else {
        // Root miss case - output background using arithmetic
        float absRayDirX = (rayDir.x >= 0.0f) ? rayDir.x : -rayDir.x;
        float absRayDirY = (rayDir.y >= 0.0f) ? rayDir.y : -rayDir.y;
        float absRayDirZ = (rayDir.z >= 0.0f) ? rayDir.z : -rayDir.z;
        hitResults[gid] = (float4)(absRayDirX, absRayDirY, absRayDirZ, 0.1f);
        hitNormals[gid] = (float4)(1.0f, 0.0f, 0.0f, 0.0f);  // Red tint, no hit
    }
}

// ============================================================================
// BEAM OPTIMIZATION KERNEL
// ============================================================================

__kernel void traverseESVTBeam(
    __global const float* rays,     // Raw float buffer, 8 floats per ray
    __global const ESVTNode* nodes,
    __global const int* contours,
    __global float4* hitResults,
    __global float4* hitNormals,
    const uint raysPerBeam,
    const uint maxDepth)
    // Note: sceneMin/sceneMax removed - root tetrahedron uses SIMPLEX_STANDARD
{
    int beamId = get_global_id(0);
    int firstRay = beamId * raysPerBeam;

    // Compute beam frustum
    float3 frustumMin = (float3)(INFINITY);
    float3 frustumMax = (float3)(-INFINITY);

    for (uint i = 0; i < raysPerBeam; i++) {
        int rayIdx = firstRay + i;
        float3 rayO = getRayOriginFromBuffer(rays, rayIdx);
        float3 rayD = getRayDirectionFromBuffer(rays, rayIdx);
        float rayTmin = getRayTminFromBuffer(rays, rayIdx);
        float rayTmax = getRayTmaxFromBuffer(rays, rayIdx);
        float3 nearPoint = rayO + rayD * rayTmin;
        float3 farPoint = rayO + rayD * rayTmax;

        frustumMin = min(frustumMin, min(nearPoint, farPoint));
        frustumMax = max(frustumMax, max(nearPoint, farPoint));
    }

    // Process each ray in the beam
    for (uint i = 0; i < raysPerBeam; i++) {
        int rayIdx = firstRay + i;

        // Initialize results
        hitResults[rayIdx] = (float4)(0.0f, 0.0f, 0.0f, -1.0f);
        hitNormals[rayIdx] = (float4)(0.0f, 1.0f, 0.0f, 0.0f);

        // ... similar traversal logic as above ...
        // (Simplified for beam - would share stack processing across beam)
    }
}
