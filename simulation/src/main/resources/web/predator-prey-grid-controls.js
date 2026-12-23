/**
 * The state behind the page's switches and buttons (Luciferase-rfxk9). predator-prey-grid.js gives these the DOM and
 * Three.js; no import, so the tests run this module under GraalJS with fakes.
 */

/**
 * A switch for things in the scene that are made anew from time to time: the leaf outlines, the spheres and their labels,
 * the grid. They show when the switch is on and, when there is a `showToggle` checkbox, that is checked too. `objects()`
 * gives the things there are now, each with `visible`. `flip()` turns the switch over and returns it; `apply(object)` is
 * for one just made, so that a rebuild does not show what was hidden. `visible` is how the switch starts.
 */
export function createLayerSwitch({ objects, visible = true, showToggle }) {
    let on = visible;
    const apply = (object) => {
        object.visible = on && (!showToggle || showToggle.checked === true);
    };
    const applyAll = () => objects().forEach(apply);
    showToggle?.addEventListener('change', applyAll);
    return {
        apply,
        flip: () => {
            on = !on;
            applyAll();
            return on;
        }
    };
}

// The page's keys. A letter does not work a focused checkbox or button (space and Enter do, and are not used here), so
// no key can switch something twice over.
const KEYS = { s: 'spheres', b: 'boundaries', x: 'boxes' };

/**
 * What a keydown asks for: 'spheres', 'boundaries', 'boxes' or null. A key held down asks once, and one pressed with
 * Control, Command or Alt is the browser's (save, cut and the like).
 */
export function keyCommand(event) {
    if (event.repeat || event.ctrlKey || event.metaKey || event.altKey) {
        return null;
    }
    return KEYS[String(event.key).toLowerCase()] ?? null;
}

/**
 * Puts the camera back on `view` ({position, target} in world edges) for a world of edge `size`; nothing while the world
 * is unknown. Orbit controls with damping still hold what is left of the last drag and would carry the camera on past the
 * view, so that is spent first, in one undamped update.
 */
export function resetView(camera, controls, view, size) {
    if (!(size > 0)) {
        return;
    }
    const damping = controls.enableDamping;
    controls.enableDamping = false;
    controls.update();
    camera.position.fromArray(view.position).multiplyScalar(size);
    controls.target.fromArray(view.target).multiplyScalar(size);
    controls.update();
    controls.enableDamping = damping;
}

/**
 * What the two recorders' buttons, the REC badge and its clock show. A recorder is idle (its Record button is there),
 * starting (the button cannot be pressed again, while the browser asks what to capture) or recording (its Stop button is
 * there instead). The badge shows while either records, and its clock counts from when the first of them began.
 * <p>
 * `buttons` is {name: {record, stop}}, `status` the badge and `time` its clock; `now()` is in ms, and `setTimer` and
 * `clearTimer` are setInterval and clearInterval. `stopped(name)` may be called for a recorder that is not recording.
 */
export function createRecordingPanel({ buttons, status, time, now, setTimer, clearTimer }) {
    const running = new Set();
    let since = 0;
    let timer = null;
    const two = (n) => String(n).padStart(2, '0');
    const tick = () => {
        const seconds = Math.floor((now() - since) / 1000);
        time.textContent = `${two(Math.floor(seconds / 60))}:${two(seconds % 60)}`;
    };
    const show = (name, recording) => {
        const { record, stop } = buttons[name];
        record.disabled = false;
        record.style.display = recording ? 'none' : 'inline-block';
        stop.style.display = recording ? 'inline-block' : 'none';
    };
    return {
        starting: (name) => {
            buttons[name].record.disabled = true;
        },
        failed: (name) => show(name, false),
        started: (name) => {
            if (running.size === 0) {
                since = now();
                tick();
                timer = setTimer(tick, 1000);
                status.style.display = 'block';
            }
            running.add(name);
            show(name, true);
        },
        stopped: (name) => {
            show(name, false);
            if (running.delete(name) && running.size === 0) {
                clearTimer(timer);
                timer = null;
                status.style.display = 'none';
                time.textContent = '00:00';
            }
        }
    };
}
