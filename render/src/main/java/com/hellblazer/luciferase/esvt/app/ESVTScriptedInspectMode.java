// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.app;

import com.hellblazer.luciferase.esvt.inspect.InspectionAction;
import com.hellblazer.luciferase.esvt.inspect.InspectionJson;
import com.hellblazer.luciferase.esvt.inspect.InspectionReport;
import com.hellblazer.luciferase.esvt.inspect.InspectionRunner;
import com.hellblazer.luciferase.esvt.inspect.InspectionSpec;
import com.hellblazer.luciferase.esvt.inspect.OpenCLParityDevice;
import com.hellblazer.luciferase.esvt.inspect.ParityDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;

/**
 * {@code esvt inspect --spec file.json --out report.json [--png frame.png]}: run an inspection spec headless.
 * <p>
 * Exit codes: {@value #PASSED} every action passed, {@value #FAILED} a report was written and says which action or
 * assertion failed, {@value #UNUSABLE} there is no report: the command was refused, the spec could not be read or run,
 * or a file could not be written. The {@code --out} and {@code --png} files of an earlier run are deleted first.
 */
public final class ESVTScriptedInspectMode {

    static final int PASSED   = 0;
    static final int FAILED   = 1;
    static final int UNUSABLE = 2;

    private static final Logger log = LoggerFactory.getLogger(ESVTScriptedInspectMode.class);

    private final ESVTCommandLine.Config config;
    private final PrintStream            out;
    private final ParityDevice           device;

    public ESVTScriptedInspectMode(ESVTCommandLine.Config config, PrintStream out, ParityDevice device) {
        this.config = Objects.requireNonNull(config, "config cannot be null");
        this.out = Objects.requireNonNull(out, "out cannot be null");
        this.device = Objects.requireNonNull(device, "device cannot be null");
    }

    public static int run(ESVTCommandLine.Config config) {
        return new ESVTScriptedInspectMode(config, System.out, new OpenCLParityDevice()).execute();
    }

    public int execute() {
        var refusal = discardOutputs(config);
        if (refusal.isPresent()) {
            out.println(refusal.get());
            return UNUSABLE;
        }
        try {
            return inspect();
        } catch (RuntimeException | Error e) {
            // what escaped the actions, an exhausted heap included, must not look like a failed action: no report
            log.error("Inspection of {} stopped", config.specFile, e);
            out.println("Inspection stopped: " + e);
            return UNUSABLE;
        }
    }

    private int inspect() {
        var json = new InspectionJson();
        InspectionSpec spec;
        try {
            spec = json.readSpec(Files.readAllBytes(Path.of(config.specFile)));
            InspectionRunner.validate(spec);
            if (config.framePng != null && !(has(spec, InspectionAction.Scene.class)
                                             && has(spec, InspectionAction.Camera.class))) {
                throw new IllegalArgumentException("--png needs a scene action and a camera action");
            }
        } catch (IOException | IllegalArgumentException e) {
            out.println("Cannot run " + config.specFile + ": " + e.getMessage());
            return UNUSABLE;
        }
        if (config.specReport == null) {
            out.println("inspect --spec requires --out file");
            return UNUSABLE;
        }
        var runner = new InspectionRunner(device);
        var report = runner.run(spec);
        // the frame first: the report is written only when everything else was, so that exit 2 means there is none
        Path png = config.framePng == null ? null : Path.of(config.framePng);
        try {
            // no frame means the scene or the camera failed, which the report says
            var frame = png == null ? Optional.<BufferedImage>empty() : runner.frame();
            if (frame.isPresent()) {
                var encoded = new ByteArrayOutputStream();
                if (!ImageIO.write(frame.get(), "png", encoded)) {
                    throw new IOException("no PNG writer");
                }
                write(png, encoded.toByteArray());
            }
            write(Path.of(config.specReport), json.write(report));
        } catch (IOException e) {
            out.println("Cannot write the result: " + e);
            discardOutputs(config).ifPresent(out::println);
            return UNUSABLE;
        }
        out.println("Inspection " + report.verdict() + ": " + report.actions().size() + " actions, report "
                    + config.specReport);
        return InspectionReport.PASS.equals(report.verdict()) ? PASSED : FAILED;
    }

    private static boolean has(InspectionSpec spec, Class<? extends InspectionAction> action) {
        return spec.actions().stream().anyMatch(action::isInstance);
    }

    /**
     * Delete the report and the frame of an earlier run, and say why this run may not write them: one of them is the
     * spec, the frame is the report, one is a directory or one cannot be deleted. The spec is never deleted, and nor is
     * a directory.
     */
    static Optional<String> discardOutputs(ESVTCommandLine.Config config) {
        try {
            var spec = config.specFile == null || config.specFile.isEmpty() ? null : Path.of(config.specFile);
            var report = config.specReport == null ? null : Path.of(config.specReport);
            var png = config.framePng == null || config.framePng.isEmpty() ? null : Path.of(config.framePng);
            String refusal = null;
            if (same(report, png)) {
                refusal = "--png and --out are the same file: " + png;
            }
            var names = new String[] { "--out", "--png" };
            var outputs = new Path[] { report, png };
            for (int i = 0; i < outputs.length; i++) {
                var output = outputs[i];
                if (output == null) {
                    continue;
                }
                if (same(spec, output)) {
                    refusal = names[i] + " is the spec: " + output;
                } else if (Files.isDirectory(output)) {
                    refusal = names[i] + " is a directory: " + output;
                } else if (Files.exists(output)) {
                    Files.delete(output);
                }
            }
            return Optional.ofNullable(refusal);
        } catch (IOException | InvalidPathException e) {
            return Optional.of("Cannot clear the outputs: " + e);
        }
    }

    private static boolean same(Path one, Path other) throws IOException {
        if (one == null || other == null) {
            return false;
        }
        return one.toAbsolutePath().normalize().equals(other.toAbsolutePath().normalize())
               || Files.exists(one) && Files.exists(other) && Files.isSameFile(one, other);
    }

    private static void write(Path path, byte[] bytes) throws IOException {
        var parent = path.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.write(path, bytes);
    }
}
