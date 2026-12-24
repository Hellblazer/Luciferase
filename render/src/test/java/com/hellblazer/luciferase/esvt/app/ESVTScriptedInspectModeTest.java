// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.app;

import com.hellblazer.luciferase.esvt.inspect.FakeParityDevice;
import com.hellblazer.luciferase.esvt.inspect.InspectionJson;
import com.hellblazer.luciferase.esvt.inspect.InspectionResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
    void theCommandLineRunsASpec() throws Exception {
        // no parity action, so the device the command line supplies is never touched
        var spec = Files.writeString(dir.resolve("spec.json"), "{\"actions\":[" + SCENE + "]}");
        var config = ESVTCommandLine.parse(
        new String[] { "inspect", "--spec", spec.toString(), "--out", report() });
        assertEquals(0, ESVTCommandLine.dispatch(config));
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
}
