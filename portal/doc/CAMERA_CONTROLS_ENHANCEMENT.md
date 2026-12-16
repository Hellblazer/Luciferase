# CameraView Controls

**Last Updated**: 2026-12-16
**Status**: Current

This describes the input handling of `com.hellblazer.luciferase.portal.CameraView` at HEAD. Behaviour and method names were checked against `portal/src/main/java/com/hellblazer/luciferase/portal/CameraView.java` on 2026-12-16.

## What CameraView is

`CameraView` is a `final class` that extends `ImageView`. It renders a `SubScene` through a `PerspectiveCamera` into a snapshot and shows that snapshot. The constructor takes the `SubScene`. `startViewing()` starts the timer that redraws the snapshot. `getCamera()`, `getRx()`, `getRy()`, `getRz()` and `getT()` expose the camera and its transform.

Input is only handled after `setFirstPersonNavigationEnabled(true)`. Setting it to `false` removes the mouse and key handlers.

## Keyboard

| Key | Action |
|-----|--------|
| W, S | Move the camera along Z (forward, back) |
| A, D | Move along X (strafe left, right) |
| Q, E | Move along Y (down, up) |
| R | Call `resetCamera()` |
| Space | Toggle pan mode (`isPanning()`, `setPanning(boolean)`) |

Shift multiplies the movement step by 5 (step 50 instead of 10). Ctrl sets the step to 2 for fine movement.

## Mouse

| Input | Default action | Pan mode |
|-------|----------------|----------|
| Primary button drag | Rotate the view (yaw and pitch) | Pan in X and Y |
| Secondary button drag | Zoom (Z translation, from vertical drag) | Zoom |
| Middle button drag | Pan in X and Y | Pan in X and Y |
| Wheel | Multiply or divide the camera Z by 1.05 per event | Same |

For drags, Ctrl sets the step modifier to 0.1 and Shift to 50. The default modifier is 10.

## Speeds

Defaults: pan 1.0, rotate 1.0, zoom 10.0. `setNavigationSpeeds(double pan, double rotate, double zoom)` changes them. The speeds scale mouse drags only. Key steps are fixed at 10, 50 with Shift, and 2 with Ctrl.

## Reset

`resetCamera()` sets the camera translation to (0, 0, -1500), sets the rotation angles to rx = -10 and ry = -45 degrees, and rz to 0.

## Saving and restoring state

`saveCameraState()` returns a `CameraView.CameraState` with the translation and rotation values. `restoreCameraState(CameraState)` applies one.

## Example

```java
var cameraView = new CameraView(subScene);
cameraView.setFirstPersonNavigationEnabled(true);
cameraView.setNavigationSpeeds(1.5, 1.0, 15.0);
cameraView.setPanning(true);
cameraView.startViewing();
```
