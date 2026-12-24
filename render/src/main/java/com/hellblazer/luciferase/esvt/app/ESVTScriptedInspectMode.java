// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.app;

import com.hellblazer.luciferase.esvt.inspect.InspectionAction;
import com.hellblazer.luciferase.esvt.inspect.InspectionJson;
import com.hellblazer.luciferase.esvt.inspect.InspectionReport;
import com.hellblazer.luciferase.esvt.inspect.InspectionRunner;
import com.hellblazer.luciferase.esvt.inspect.InspectionSpec;
import com.hellblazer.luciferase.esvt.inspect.OpenCLParityDevice;
import com.hellblazer.luciferase.esvt.inspect.ParityDevice;

import javax.imageio.ImageIO;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * {@code esvt inspect --spec file.json --out report.json [--png frame.png]}: run an inspection spec headless.
 * <p>
 * Exit codes: {@value #PASSED} every action passed, {@value #FAILED} an action or assertion failed (the report says
 * which), {@value #UNUSABLE} there is no report: the spec could not be read or run, or a file could not be written.
 */
public final class ESVTScriptedInspectMode {

    static final int PASSED   = 0;
    static final int FAILED   = 1;
    static final int UNUSABLE = 2;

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
        var json = new InspectionJson();
        InspectionSpec spec;
        try {
            spec = json.readSpec(Files.readAllBytes(Path.of(config.specFile)));
            InspectionRunner.validate(spec);
            if (config.framePng != null && spec.actions().stream().noneMatch(a -> a instanceof InspectionAction.Camera)) {
                throw new IllegalArgumentException("--png needs a camera action");
            }
        } catch (IOException | IllegalArgumentException e) {
            out.println("Cannot run " + config.specFile + ": " + e.getMessage());
            return UNUSABLE;
        }
        var runner = new InspectionRunner(device);
        var report = runner.run(spec);
        try {
            write(Path.of(config.specReport), json.write(report));
            if (config.framePng != null) {
                var frame = runner.frame();
                var png = Path.of(config.framePng);
                Files.deleteIfExists(png);
                // no frame means the scene or the camera failed, which the report already says
                if (frame.isPresent() && !ImageIO.write(frame.get(), "png", png.toFile())) {
                    throw new IOException("no PNG writer");
                }
            }
        } catch (IOException e) {
            out.println("Cannot write the result: " + e.getMessage());
            return UNUSABLE;
        }
        out.println("Inspection " + report.verdict() + ": " + report.actions().size() + " actions, report "
                    + config.specReport);
        return InspectionReport.PASS.equals(report.verdict()) ? PASSED : FAILED;
    }

    private static void write(Path path, byte[] bytes) throws IOException {
        var parent = path.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.write(path, bytes);
    }
}
