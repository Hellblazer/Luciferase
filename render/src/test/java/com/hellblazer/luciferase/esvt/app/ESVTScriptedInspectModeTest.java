// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.app;

import com.hellblazer.luciferase.esvt.inspect.FakeParityDevice;
import com.hellblazer.luciferase.esvt.inspect.InspectionJson;
import com.hellblazer.luciferase.esvt.inspect.InspectionResult;
import com.hellblazer.luciferase.esvt.inspect.OpenCLParityDevice;
import com.hellblazer.luciferase.esvt.inspect.ParityDevice;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ESVTScriptedInspectModeTest {

    private static final String SCENE  = """
        {"action":"scene","type":"spheres","seed":11,"grid":32,"depth":5,"count":4}""";
    private static final String CAMERA = """
        {"action":"camera","position":[1.7,1.5,1.9],"lookAt":[0.5,0.5,0.5],"fovDegrees":45,"width":24,"height":16}""";

    @TempDir
    Path dir;

    private int run(String png, String... actions) throws IOException {
        var spec = Files.writeString(dir.resolve("spec.json"), "{\"actions\":[" + String.join(",", actions) + "]}");
        var config = ESVTCommandLine.parse(png == null
                                           ? new String[] { "inspect", "--spec", spec.toString(), "--out", report() }
                                           : new String[] { "inspect", "--spec", spec.toString(), "--out", report(),
                                                            "--png", png });
        assertTrue(ESVTCommandLine.validate(config, new PrintStream(new ByteArrayOutputStream())));
        return new ESVTScriptedInspectMode(config, new PrintStream(new ByteArrayOutputStream()),
                                           FakeParityDevice.agreeing()).execute();
    }

    private String report() {
        return dir.resolve("out/report.json").toString();
    }

    /** The exit code {@code main} would end with, with a fake for the device. */
    private int launch(ParityDevice device, String... args) {
        return ESVTCommandLine.launch(args, () -> device);
    }

    private int launch(String... args) {
        return launch(FakeParityDevice.agreeing(), args);
    }

    private Path spec(String... actions) throws IOException {
        return Files.writeString(dir.resolve("spec.json"), "{\"actions\":[" + String.join(",", actions) + "]}");
    }

    /** A report and a frame left by an earlier run. */
    private Path[] stale() throws IOException {
        var out = Path.of(report());
        Files.createDirectories(out.getParent());
        return new Path[] { Files.writeString(out, "{\"verdict\":\"pass\"}"),
                            Files.writeString(dir.resolve("frame.png"), "old") };
    }

    @Test
    void thePassingRunExitsZeroAndWritesTheReportAndTheFrame() throws IOException {
        var png = dir.resolve("frame.png");
        assertEquals(0, run(png.toString(), SCENE, CAMERA, "{\"action\":\"render\",\"id\":\"f\"}"));
        var report = new InspectionJson().readReport(Files.readAllBytes(Path.of(report())));
        assertEquals("pass", report.verdict());
        var image = ImageIO.read(png.toFile());
        assertEquals(24, image.getWidth());
        assertEquals(16, image.getHeight());
        int background = image.getRGB(0, 0);
        int drawn = 0;
        for (int x = 0; x < 24; x++) {
            for (int y = 0; y < 16; y++) {
                drawn += image.getRGB(x, y) == background ? 0 : 1;
            }
        }
        var rendered = (InspectionResult.Render) report.actions().get(2).result();
        assertTrue(rendered.hitPixels() > 0, "the frame is empty");
        assertEquals(rendered.hitPixels(), drawn, "the pixels drawn are the pixels that hit");
    }

    @Test
    void aFailedAssertionExitsOneWithTheReport() throws IOException {
        assertEquals(1, run(null, SCENE, """
            {"action":"raycast","id":"away","origin":[2,2,2],"direction":[1,1,1]}""", """
            {"action":"assert","check":"hit","of":"away","expected":true}"""));
        var report = new InspectionJson().readReport(Files.readAllBytes(Path.of(report())));
        assertEquals("fail", report.verdict());
    }

    @Test
    void aSpecThatCannotRunExitsTwoWithoutAReport() throws IOException {
        assertEquals(2, run(null, "{\"action\":\"teleport\"}"));
        assertEquals(2, run(dir.resolve("frame.png").toString(), SCENE));
        assertFalse(Files.exists(Path.of(report())));
    }

    @Test
    void theCommandLineRunsASpec() throws IOException {
        // no parity action, so the real device the command line supplies is never touched
        var spec = spec(SCENE);
        assertEquals(0, ESVTCommandLine.launch(new String[] { "inspect", "--spec", spec.toString(), "--out", report() },
                                               OpenCLParityDevice::new));
        assertTrue(Files.exists(Path.of(report())));
    }

    @Test
    void theSpecOptionReplacesTheInputFileForInspectOnly() {
        var scripted = ESVTCommandLine.parse(new String[] { "inspect", "--spec", "s.json", "--out", "r.json", "--png",
                                                            "f.png" });
        assertEquals("s.json", scripted.specFile);
        assertEquals("r.json", scripted.specReport);
        assertEquals("f.png", scripted.framePng);
        assertTrue(scripted.isValid());
        assertFalse(ESVTCommandLine.parse(new String[] { "inspect", "--spec", "s.json" }).isValid());
        assertFalse(ESVTCommandLine.parse(new String[] { "inspect" }).isValid());
        assertFalse(ESVTCommandLine.parse(new String[] { "benchmark", "--spec", "s.json", "--out", "r.json" }).isValid());
    }

    @Test
    void anInjectedFaultExitsOneWithAReportAndNoAssertion() throws IOException {
        var spec = spec(SCENE, "{\"action\":\"parity\",\"seed\":3,\"rays\":256}");
        assertEquals(0, launch("inspect", "--spec", spec.toString(), "--out", report()));
        ParityDevice faulty = new FakeParityDevice(cast -> {
            for (int i = 0; i < cast.hit().length; i++) {
                cast.distance()[i] += 0.01f;
            }
        });
        assertEquals(1, launch(faulty, "inspect", "--spec", spec.toString(), "--out", report()));
        var report = new InspectionJson().readReport(Files.readAllBytes(Path.of(report())));
        assertEquals("fail", report.verdict());
        assertEquals("fail", report.actions().get(1).status());
    }

    @Test
    void everyRunThatWritesNoReportExitsTwoAndLeavesNoneBehind() throws IOException {
        var good = spec(SCENE, CAMERA);
        var frame = dir.resolve("frame.png").toString();
        var notJson = Files.writeString(dir.resolve("bad.json"), "{");
        var nothing = Files.writeString(dir.resolve("null.json"), "null");
        var refusals = new String[][] {
        { "--spec", dir.resolve("missing.json").toString(), "--out", report(), "--png", frame },
        { "--spec", nothing.toString(), "--out", report(), "--png", frame },
        { "--spec", notJson.toString(), "--out", report(), "--png", frame },
        { "--spec", dir.toString(), "--out", report(), "--png", frame },
        { "--out", report(), "--png", frame, "--spec" } };
        for (var refusal : refusals) {
            var left = stale();
            var args = new String[refusal.length + 1];
            args[0] = "inspect";
            System.arraycopy(refusal, 0, args, 1, refusal.length);
            assertEquals(2, launch(args), String.join(" ", refusal));
            assertFalse(Files.exists(left[0]), "the old report is still there: " + String.join(" ", refusal));
            assertFalse(Files.exists(left[1]), "the old frame is still there: " + String.join(" ", refusal));
        }
        assertEquals(2, launch("inspect", "--spec", good.toString()), "no --out");
        assertEquals(2, launch("inspect", "--spec", good.toString(), "--png", frame), "no --out");
    }

    @Test
    void thePngMayNotBeTheReportNorADirectoryNorWithoutASceneAndACamera() throws IOException {
        var spec = spec(SCENE, CAMERA);
        var left = stale();
        assertEquals(2, launch("inspect", "--spec", spec.toString(), "--out", report(), "--png", report()));
        assertFalse(Files.exists(left[0]));
        var same = dir.resolve("out/../out/report.json").toString();
        assertEquals(2, launch("inspect", "--spec", spec.toString(), "--out", report(), "--png", same));
        var directory = Files.createDirectories(dir.resolve("empty"));
        assertEquals(2, launch("inspect", "--spec", spec.toString(), "--out", report(), "--png",
                               directory.toString()));
        assertTrue(Files.isDirectory(directory), "a directory given as --png is not deleted");
        assertEquals(2, launch("inspect", "--spec", spec.toString(), "--out", directory.toString()));
        assertTrue(Files.isDirectory(directory), "a directory given as --out is not deleted");
        var frame = dir.resolve("frame.png").toString();
        for (var actions : new String[] { SCENE, CAMERA }) {
            assertEquals(2, launch("inspect", "--spec", spec(actions).toString(), "--out", report(), "--png", frame));
            assertFalse(Files.exists(Path.of(report())));
        }
    }

    @Test
    void theSpecIsNeverDeletedAsAnOutput() throws IOException {
        var spec = spec(SCENE, CAMERA);
        var text = Files.readString(spec);
        assertEquals(2, launch("inspect", "--spec", spec.toString(), "--out", spec.toString()));
        assertEquals(2, launch("inspect", "--spec", spec.toString(), "--out", report(), "--png", spec.toString()));
        assertEquals(text, Files.readString(spec));
    }

    @Test
    void theFramesDirectoriesAreCreatedAndAFailedWriteLeavesNoReport() throws IOException {
        var spec = spec(SCENE, CAMERA);
        var png = dir.resolve("frames/deeper/frame.png");
        assertEquals(0, launch("inspect", "--spec", spec.toString(), "--out", report(), "--png", png.toString()));
        assertTrue(Files.size(png) > 0);
        var file = Files.writeString(dir.resolve("a-file"), "x");
        assertEquals(2, launch("inspect", "--spec", spec.toString(), "--out", report(), "--png",
                               file.resolve("frame.png").toString()), "the frame cannot be written");
        assertFalse(Files.exists(Path.of(report())), "exit 2 means there is no report");
        assertEquals(2, launch("inspect", "--spec", spec.toString(), "--out", file.resolve("r.json").toString(),
                               "--png", png.toString()), "the report cannot be written");
        assertFalse(Files.exists(png), "exit 2 leaves no frame either");
    }

    @Test
    void anErrorThatEscapesAnActionExitsTwo() throws IOException {
        var spec = spec(SCENE, "{\"action\":\"parity\",\"seed\":3,\"rays\":64}");
        ParityDevice exhausted = (data, rays) -> {
            throw new StackOverflowError("injected");
        };
        assertEquals(2, launch(exhausted, "inspect", "--spec", spec.toString(), "--out", report()));
        assertFalse(Files.exists(Path.of(report())));
    }

    @Test
    void theMissingPiecesAreNamed() {
        var noOut = ESVTCommandLine.parse(new String[] { "inspect", "--spec", dir.resolve("none.json").toString() });
        assertEquals(List.of("inspect --spec requires --out file",
                             "Spec file does not exist: " + dir.resolve("none.json")), noOut.getValidationErrors());
    }

    @Test
    void aCommandLineThatDoesNotParseExitsTwoAndLeavesNoEarlierReport() throws IOException {
        var spec = spec(SCENE, CAMERA).toString();
        var png = dir.resolve("frame.png").toString();
        // a bad number after the outputs are named, and before
        for (var args : new String[][] {
        { "inspect", "--spec", spec, "--out", report(), "--png", png, "--grid", "abc" },
        { "inspect", "--grid", "abc", "--spec", spec, "--out", report(), "--png", png },
        { "inspect", "--out", report(), "--png", png, "--grid", "abc", "--spec" } }) {
            var left = stale();
            assertEquals(2, launch(args), String.join(" ", args));
            assertFalse(Files.exists(left[0]), String.join(" ", args));
            assertFalse(Files.exists(left[1]), String.join(" ", args));
        }
        // --png with nothing after it: refused, not run without a frame
        var left = stale();
        var trailing = new String[] { "inspect", "--spec", spec, "--out", report(), "--png" };
        assertEquals(2, launch(trailing));
        assertFalse(Files.exists(left[0]));
        assertTrue(ESVTCommandLine.parse(trailing).getValidationErrors().contains("--png requires a file"));
    }

    @Test
    void theOtherModesStillExitOneOnAUsageError() {
        assertEquals(1, launch("inspect"));
        assertEquals(1, launch("benchmark"));
        assertThrows(NumberFormatException.class, () -> launch("benchmark", "--iterations", "abc"));
        assertEquals(0, launch("help"));
    }
}
