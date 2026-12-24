// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.inspect;

import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.traversal.ESVTTraversalSink;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Runs the actions of an {@link InspectionSpec} in order. An action that cannot run fails with its reason and the rest
 * still run; the verdict is fail when any action failed. One run per instance: a second {@link #run} throws.
 */
public final class InspectionRunner {

    private static final int MAX_PIXELS  = 4096 * 4096;
    private static final int MAX_RAYS    = 1_000_000;
    private static final int MAX_PAIRS   = 10_000;
    private static final int MAX_LISTED  = 100;
    private static final int MAX_SPHERES = 64;
    private static final int MAX_VOXELS  = 100_000;
    private static final int MAX_DEPTH   = 21;

    private final RayParity                     parity;
    private final Map<String, InspectionResult> results = new HashMap<>();
    private ESVTData                            data;
    private InspectionAction.Camera             camera;
    private BufferedImage                       frame;
    private boolean                             ran;

    public InspectionRunner(ParityDevice device) {
        this.parity = new RayParity(Objects.requireNonNull(device, "device cannot be null"));
    }

    /** @throws IllegalArgumentException if the spec cannot be run at all: wrong version, no action, a repeated id */
    public static void validate(InspectionSpec spec) {
        if (spec == null) {
            throw new IllegalArgumentException("the spec is null");
        }
        if (spec.schema() != null && spec.schema() != InspectionReport.SCHEMA) {
            throw new IllegalArgumentException("spec schema " + spec.schema() + " is not " + InspectionReport.SCHEMA);
        }
        if (spec.actions() == null || spec.actions().isEmpty()) {
            throw new IllegalArgumentException("a spec needs at least one action");
        }
        var ids = new HashSet<String>();
        for (var action : spec.actions()) {
            if (action == null) {
                throw new IllegalArgumentException("an action is null");
            }
            if (action.id() != null && !ids.add(action.id())) {
                throw new IllegalArgumentException("two actions are named '" + action.id() + "'");
            }
        }
    }

    public InspectionReport run(InspectionSpec spec) {
        validate(spec);
        if (ran) {
            throw new IllegalStateException("this runner has run: its results and scene would leak into a second run");
        }
        ran = true;
        var entries = new ArrayList<InspectionReport.Entry>();
        var verdict = InspectionReport.PASS;
        for (int i = 0; i < spec.actions().size(); i++) {
            var action = spec.actions().get(i);
            InspectionReport.Entry entry;
            try {
                var result = perform(action);
                if (action.id() != null) {
                    results.put(action.id(), result);
                }
                var passed = switch (result) {
                    case InspectionResult.Assertion a -> passes(a, (InspectionAction.Assert) action);
                    case InspectionResult.Parity p -> p.passed();
                    default -> true;
                };
                entry = new InspectionReport.Entry(i, action, passed ? InspectionReport.PASS : InspectionReport.FAIL,
                                                   null, result);
            } catch (RuntimeException | LinkageError e) {
                entry = new InspectionReport.Entry(i, action, InspectionReport.FAIL,
                                                   e.getMessage() == null ? e.toString() : e.getMessage(), null);
            }
            if (InspectionReport.FAIL.equals(entry.status())) {
                verdict = InspectionReport.FAIL;
            }
            entries.add(entry);
        }
        return new InspectionReport(InspectionReport.SCHEMA, verdict, entries);
    }

    /** The frame of the last render action, drawing one from the camera if there was none. */
    public Optional<BufferedImage> frame() {
        if (frame == null && data != null && camera != null) {
            render();
        }
        return Optional.ofNullable(frame);
    }

    private InspectionResult perform(InspectionAction action) {
        return switch (action) {
            case InspectionAction.Scene scene -> scene(scene);
            case InspectionAction.Camera cam -> camera(cam);
            case InspectionAction.Raycast r -> {
                var ray = ray(r.origin(), r.direction(), r.pixel());
                yield new InspectionResult.Raycast(InspectionRays.ray(ray, 0), cpu().cast(ray, 0));
            }
            case InspectionAction.Explain e -> {
                var ray = ray(e.origin(), e.direction(), e.pixel());
                var steps = new ArrayList<ESVTTraversalSink.Step>();
                var hit = cpu().explain(ray, 0, steps);
                yield new InspectionResult.Explain(InspectionRays.ray(ray, 0), hit, steps);
            }
            case InspectionAction.Render ignored -> render();
            case InspectionAction.Parity p -> parity(p);
            case InspectionAction.Assert a -> check(a);
        };
    }

    private InspectionResult scene(InspectionAction.Scene scene) {
        // a failed scene leaves none, so that later actions do not report on the one before
        data = null;
        frame = null;
        var type = required(scene.type(), "type");
        long seed = required(scene.seed(), "seed");
        int grid = scene.grid() == null ? 32 : scene.grid();
        int depth = scene.depth() == null ? 5 : scene.depth();
        int count = scene.count() == null ? 4 : scene.count();
        int most = "spheres".equals(type) ? MAX_SPHERES : MAX_VOXELS;
        within("grid", grid, 4, 256);
        within("depth", depth, 1, MAX_DEPTH);
        within("count of " + type, count, 1, most);
        var voxels = SeededScene.voxels(type, seed, grid, count);
        var builder = scene.contours() == null || scene.contours() ? new ESVTBuilder()
                                                                   : new ESVTBuilder(ESVTBuilder.NO_CONTOURS);
        var built = builder.buildFromVoxels(voxels, depth, grid);
        if (built.nodeCount() == 0) {
            throw new IllegalStateException("the scene is empty");
        }
        data = built;
        return new InspectionResult.Scene(voxels.size(), built.nodeCount(), built.leafCount(), built.contourCount(),
                                          built.farPointerCount(), built.maxDepth());
    }

    private InspectionResult camera(InspectionAction.Camera cam) {
        camera = null;
        frame = null;
        var eye = point(cam.position(), "position");
        var lookAt = point(cam.lookAt(), "lookAt");
        if (eye.equals(lookAt)) {
            throw new IllegalArgumentException("position and lookAt are the same point");
        }
        var fov = cam.fovDegrees() == null ? 60f : cam.fovDegrees();
        int width = cam.width() == null ? 64 : cam.width();
        int height = cam.height() == null ? 64 : cam.height();
        if (!(fov > 0 && fov < 180) || width < 1 || height < 1 || (long) width * height > MAX_PIXELS) {
            throw new IllegalArgumentException("fovDegrees is between 0 and 180, and the frame at most 4096 x 4096");
        }
        camera = new InspectionAction.Camera(cam.id(), cam.position(), cam.lookAt(), fov, width, height);
        return new InspectionResult.Camera(width, height);
    }

    private InspectionResult.Render render() {
        var cam = requireCamera();
        var caster = cpu();
        var image = new BufferedImage(cam.width(), cam.height(), BufferedImage.TYPE_INT_RGB);
        int hits = 0;
        for (int y = 0; y < cam.height(); y++) {
            for (int x = 0; x < cam.width(); x++) {
                var ray = pixelRay(cam, x, y);
                var hit = caster.cast(ray, 0);
                if (hit.hit()) {
                    hits++;
                }
                image.setRGB(x, y, shade(hit, ray));
            }
        }
        frame = image;
        return new InspectionResult.Render(cam.width(), cam.height(), hits);
    }

    /** Grey by the angle of the contour normal; a hit without one is darker the farther it is. */
    private static int shade(RayHit hit, float[] ray) {
        if (!hit.hit()) {
            return 0x14141e;
        }
        float light;
        if (hit.normal() == null) {
            light = 1f / (1f + 0.3f * hit.distance());
        } else {
            var n = hit.normal();
            light = 0.2f + 0.8f * Math.abs(n.get(0) * ray[3] + n.get(1) * ray[4] + n.get(2) * ray[5]);
        }
        int grey = Math.round(255 * Math.max(0.15f, Math.min(1f, light)));
        return grey << 16 | grey << 8 | grey;
    }

    private InspectionResult parity(InspectionAction.Parity p) {
        var source = p.source() == null ? "seeded" : p.source();
        int listed = p.maxMismatches() == null ? 5 : p.maxMismatches();
        within("maxMismatches", listed, 0, MAX_LISTED);
        boolean drawn = "seeded".equals(source) || "grazing".equals(source);
        if (!drawn && (p.rays() != null || p.seed() != null)) {
            throw new IllegalArgumentException("rays and seed belong to the sources seeded and grazing");
        }
        if (!"rays".equals(source) && p.pairs() != null) {
            throw new IllegalArgumentException("pairs belongs to the source rays");
        }
        var rays = switch (source) {
            case "seeded", "grazing" -> {
                int count = p.rays() == null ? 4096 : p.rays();
                within("rays", count, 1, MAX_RAYS);
                long seed = required(p.seed(), "seed");
                yield "seeded".equals(source) ? InspectionRays.seeded(seed, count) : InspectionRays.grazing(seed, count);
            }
            case "camera" -> cameraRays();
            case "rays" -> givenRays(required(p.pairs(), "pairs"));
            default -> throw new IllegalArgumentException("source is seeded, grazing, camera or rays, not '" + source
                                                          + "'");
        };
        int count = rays.length / 6;
        int tolerated = p.toleratedMismatches() == null ? 0 : p.toleratedMismatches();
        // one ray in a hundred, rounded up: a run that barely hits the scene compares almost nothing
        int minHits = p.minHits() == null ? (count + 99) / 100 : p.minHits();
        within("toleratedMismatches", tolerated, 0, count);
        within("minHits", minHits, 1, count);
        return parity.compare(requireData(), rays, source, listed, tolerated, minHits);
    }

    private float[] cameraRays() {
        var cam = requireCamera();
        if ((long) cam.width() * cam.height() > MAX_RAYS) {
            throw new IllegalArgumentException("the camera has more than " + MAX_RAYS + " rays");
        }
        var rays = new float[cam.width() * cam.height() * 6];
        for (int y = 0; y < cam.height(); y++) {
            for (int x = 0; x < cam.width(); x++) {
                System.arraycopy(pixelRay(cam, x, y), 0, rays, (y * cam.width() + x) * 6, 6);
            }
        }
        return rays;
    }

    private float[] givenRays(List<InspectionRay> pairs) {
        within("pairs", pairs.size(), 1, MAX_PAIRS);
        var rays = new float[pairs.size() * 6];
        for (int i = 0; i < pairs.size(); i++) {
            var pair = required(pairs.get(i), "pairs[" + i + "]");
            System.arraycopy(ray(pair.origin(), pair.direction(), null), 0, rays, i * 6, 6);
        }
        return rays;
    }

    private static void within(String name, long value, long least, long most) {
        if (value < least || value > most) {
            throw new IllegalArgumentException(name + " is " + least + "-" + most + ", not " + value);
        }
    }

    private InspectionResult.Assertion check(InspectionAction.Assert a) {
        var check = required(a.check(), "check");
        var of = required(a.of(), "of");
        var result = results.get(of);
        if (result == null) {
            throw new IllegalArgumentException("no result is named '" + of + "'");
        }
        return switch (check) {
            case "hit" -> {
                var hit = hitOf(result, of);
                yield new InspectionResult.Assertion(check, of, String.valueOf(required(a.expected(), "expected")),
                                                     String.valueOf(hit.hit()));
            }
            case "distance" -> {
                var hit = hitOf(result, of);
                yield new InspectionResult.Assertion(check, of, required(a.value(), "value") + " +- " + tolerance(a),
                                                     hit.hit() ? String.valueOf(hit.distance()) : "miss");
            }
            case "parityMismatches" -> {
                if (!(result instanceof InspectionResult.Parity p)) {
                    throw new IllegalArgumentException("'" + of + "' is not a parity result");
                }
                if (p.cpuHits() == 0) {
                    throw new IllegalStateException("no ray of '" + of + "' hit, so it compared nothing");
                }
                yield new InspectionResult.Assertion(check, of, "<= " + required(a.max(), "max"),
                                                     String.valueOf(p.mismatches()));
            }
            case "frameNonEmpty" -> {
                if (!(result instanceof InspectionResult.Render r)) {
                    throw new IllegalArgumentException("'" + of + "' is not a render result");
                }
                yield new InspectionResult.Assertion(check, of, ">= " + minimum(a), String.valueOf(r.hitPixels()));
            }
            default -> throw new IllegalArgumentException(
            "check is hit, distance, parityMismatches or frameNonEmpty, not '" + check + "'");
        };
    }

    private boolean passes(InspectionResult.Assertion assertion, InspectionAction.Assert a) {
        var result = results.get(a.of());
        return switch (assertion.check()) {
            case "hit" -> hitOf(result, a.of()).hit() == a.expected();
            case "distance" -> {
                var hit = hitOf(result, a.of());
                yield hit.hit() && Math.abs(hit.distance() - a.value()) <= tolerance(a);
            }
            case "parityMismatches" -> ((InspectionResult.Parity) result).mismatches() <= a.max();
            case "frameNonEmpty" -> ((InspectionResult.Render) result).hitPixels() >= minimum(a);
            default -> false;
        };
    }

    private static float tolerance(InspectionAction.Assert a) {
        return a.tolerance() == null ? RayParity.TOLERANCE : a.tolerance();
    }

    private static int minimum(InspectionAction.Assert a) {
        var min = a.min() == null ? 1 : a.min();
        if (min < 1) {
            throw new IllegalArgumentException("min is at least 1");
        }
        return min;
    }

    private static RayHit hitOf(InspectionResult result, String of) {
        return switch (result) {
            case InspectionResult.Raycast r -> r.hit();
            case InspectionResult.Explain e -> e.hit();
            default -> throw new IllegalArgumentException("'" + of + "' is not a raycast or explain result");
        };
    }

    private float[] ray(List<Float> origin, List<Float> direction, List<Integer> pixel) {
        if (pixel != null) {
            var cam = requireCamera();
            if (origin != null || direction != null || pixel.size() != 2 || pixel.get(0) < 0
                || pixel.get(0) >= cam.width() || pixel.get(1) < 0 || pixel.get(1) >= cam.height()) {
                throw new IllegalArgumentException("pixel is [x, y] inside the frame, without origin or direction");
            }
            return pixelRay(cam, pixel.get(0), pixel.get(1));
        }
        var from = point(origin, "origin");
        return InspectionRays.of(from, new Vector3f(point(direction, "direction")));
    }

    private static float[] pixelRay(InspectionAction.Camera cam, int x, int y) {
        return InspectionRays.pixel(point(cam.position(), "position"), point(cam.lookAt(), "lookAt"), cam.fovDegrees(),
                                    cam.width(), cam.height(), x, y);
    }

    private static Point3f point(List<Float> values, String name) {
        if (values == null || values.size() != 3 || values.stream().anyMatch(v -> v == null || !Float.isFinite(v))) {
            throw new IllegalArgumentException(name + " is [x, y, z]");
        }
        return new Point3f(values.get(0), values.get(1), values.get(2));
    }

    private static <T> T required(T value, String name) {
        if (value == null) {
            throw new IllegalArgumentException("'" + name + "' is missing");
        }
        return value;
    }

    private CpuCaster cpu() {
        return new CpuCaster(requireData());
    }

    private ESVTData requireData() {
        if (data == null) {
            throw new IllegalStateException("no scene: a scene action comes first");
        }
        return data;
    }

    private InspectionAction.Camera requireCamera() {
        if (camera == null) {
            throw new IllegalStateException("no camera: a camera action comes first");
        }
        return camera;
    }
}
