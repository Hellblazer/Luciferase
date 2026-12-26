# Physics Response System

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

## Overview

The physics response system resolves collisions between rigid bodies with impulses, and it solves joint and contact
constraints. It lives in `lucien/src/main/java/com/hellblazer/luciferase/lucien/collision/physics/`. Collision
detection produces the input: a `CollisionShape.CollisionResult` for each contact.

## Components

### PhysicsMaterial

`PhysicsMaterial` is a record with three components:

- `friction`: coefficient of friction, zero or greater
- `restitution`: bounciness, from 0 (inelastic) to 1 (elastic)
- `density`: mass per unit volume

Presets: `STEEL`, `RUBBER`, `WOOD`, `ICE`, `CONCRETE`, `GLASS` and `DEFAULT`.

`PhysicsMaterial.combine(a, b)` sets the contact material for a pair of bodies:

- friction is the geometric mean, `sqrt(a.friction * b.friction)`
- restitution is the minimum, `min(a.restitution, b.restitution)`
- density is the average, `(a.density + b.density) / 2`

### RigidBody

`RigidBody(float mass, Matrix3f inertiaTensor)` creates a dynamic body. `RigidBody.createStatic()` creates a body with
mass zero and kinematic set to true.

State:

- position (`Point3f`) and orientation (`Quat4f`, a quaternion)
- linear and angular velocity
- mass, inverse mass, inertia tensor and inverse inertia tensor
- force and torque accumulators
- linear and angular damping
- a kinematic flag and a material

Methods that change the state:

- `applyForce(Vector3f)`: adds a force at the center of mass
- `applyForceAtPoint(Vector3f, Point3f)`: adds a force at a world point, which also produces torque
- `applyImpulse(Vector3f, Point3f)`: changes velocity immediately by an impulse at a world point
- `integrate(float deltaTime)`: updates velocity from the accumulators, applies linear damping, then updates position and
  angular velocity. Kinematic and zero-inverse-mass bodies are not integrated.

`getVelocityAtPoint(Point3f)` returns the velocity of the material point at a world position.

### ImpulseResolver

`ImpulseResolver.resolveCollision(RigidBody bodyA, RigidBody bodyB, CollisionShape.CollisionResult collision)` resolves one
contact. It does the following:

1. Returns at once if `collision.collides` is false.
2. Returns at once if both bodies are kinematic or have zero inverse mass.
3. Combines the two materials with `PhysicsMaterial.combine`.
4. Skips a contact point whose bodies are already separating: the velocity of A against B at that point, measured along
   `collision.normalFromFirst()`, is negative. A separating contact gets no impulse. A result built by hand must name
   its normal from A toward B.
5. Applies the normal impulse for the combined restitution. The impulse is applied in sequence over the contact manifold,
   and the velocity is read again for each point.
6. Applies Coulomb friction. The tangential impulse is clamped to the friction limit of the normal impulse.
7. Corrects positions when the penetration depth exceeds the slop of 0.01. The correction is 0.8 of the excess depth,
   split by inverse mass. Body A moves backward along `collision.normalFromFirst()` and body B moves forward along it.
   That is the normal from A to B, which the impulse uses too: some pairs of shapes give `contactNormal` from the second
   shape to the first.

### InertiaTensor

Static helpers that return a `Matrix3f`:

- `sphere(float mass, float radius)`: `0.4 * mass * radius^2` on the diagonal, which is 2/5 of `m r^2`
- `box(float mass, Vector3f halfExtents)`
- `cylinder(float mass, float radius, float height)`
- `capsule(float mass, float radius, float cylinderHeight)`
- `scale(Matrix3f tensor, float scale)`
- `transform(Matrix3f localTensor, Matrix3f rotation)`: converts a local tensor to world space

### Constraints

Package `collision/physics/constraints`. `Constraint` is an interface with these methods:

- `prepare(float deltaTime)`: computes the per-step quantities
- `solve()`: applies one iteration of the correction
- `getBodies()`, `isValid()`, `getError()`

Implementations:

- `ContactConstraint(RigidBody, RigidBody, ...)` keeps bodies apart. It uses Baumgarte stabilization with a factor of 0.2
  and warm starting from the previous step.
- `DistanceConstraint(RigidBody, RigidBody, ...)` holds a fixed distance. `setCompliance(float)` makes it soft, and it also
  uses warm starting.

The caller drives the solver: call `prepare(deltaTime)` once per step, then `solve()` as many times as the caller chooses.

## Collision response pipeline

1. Detect the contact. The detector returns a `CollisionShape.CollisionResult` with `collides`, `contactPoint`,
   `contactNormal`, `penetrationDepth` and `contactManifold`.
2. Call `ImpulseResolver.resolveCollision(bodyA, bodyB, result)`.
3. Call `integrate(deltaTime)` on each body.

The resolver handles impulses and position correction. Joints and contacts that persist across steps go through the
`Constraint` classes.

## Usage example

```java
var sphereInertia = InertiaTensor.sphere(10.0f, 1.0f);
var bodyA = new RigidBody(10.0f, sphereInertia);
var bodyB = new RigidBody(10.0f, InertiaTensor.sphere(10.0f, 1.0f));
bodyA.setMaterial(PhysicsMaterial.RUBBER);

bodyA.applyForce(new Vector3f(100, 0, 0));

float deltaTime = 1.0f / 60.0f;
bodyA.integrate(deltaTime);
bodyB.integrate(deltaTime);

// result is a CollisionShape.CollisionResult from the collision detector
ImpulseResolver.resolveCollision(bodyA, bodyB, result);
```

## Tests

Tests are in `lucien/src/test/java/com/hellblazer/luciferase/lucien/collision/physics/`:

- `PhysicsMaterialTest`: presets and the combination rules
- `RigidBodyTest` and `BasicPhysicsTest`: forces, impulses and integration
- `ImpulseResolverTest`: collision response and position correction
- `InertiaTensorTest`: inertia tensors for each shape
- `constraints/ContactConstraintTest` and `constraints/DistanceConstraintOrientationTest`: constraint solving

No benchmark for the physics package is in the tree, so this document gives no timings.

## Future work

- Continuous collision handling for fast bodies. The `ccd` package exists, but the resolver does not use it.
- Hinge, ball-and-socket and slider joints.
- Soft bodies.
- Fluid forces such as buoyancy and drag.
