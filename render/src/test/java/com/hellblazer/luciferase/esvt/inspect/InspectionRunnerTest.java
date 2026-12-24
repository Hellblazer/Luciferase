// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.inspect;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InspectionRunnerTest {

    private static final String SCENE  = """
        {"action":"scene","type":"spheres","seed":11,"grid":32,"depth":5,"count":4}""";
    private static final String CAMERA = """
        {"action":"camera","position":[1.7,1.5,1.9],"lookAt":[0.5,0.5,0.5],"fovDegrees":45,"width":24,"height":16}""";

    private final InspectionJson json = new InspectionJson();

    private InspectionSpec spec(String... actions) throws IOException {
        var text = "{\"schema\":1,\"actions\":[" + String.join(",", actions) + "]}";
        return json.readSpec(text.getBytes(StandardCharsets.UTF_8));
    }

    private InspectionReport run(ParityDevice device, String... actions) throws IOException {
        return new InspectionRunner(device).run(spec(actions));
    }

    private String[] everything() {
        return new String[] { SCENE, CAMERA, """
            {"action":"raycast","id":"r","origin":[2,2,2],"direction":[-1,-1,-1]}""", """
            {"action":"explain","id":"e","pixel":[12,8]}""", """
            {"action":"render","id":"f"}""", """
            {"action":"parity","id":"p","seed":3,"rays":256}""", """
            {"action":"parity","id":"q","source":"camera"}""", """
            {"action":"assert","check":"parityMismatches","of":"p","max":0}""", """
            {"action":"assert","check":"frameNonEmpty","of":"f","min":10}""" };
    }

    @Test
    void theSameSpecTwiceGivesTheSameBytes() throws IOException {
        var first = json.write(run(FakeParityDevice.agreeing(), everything()));
        var second = json.write(run(FakeParityDevice.agreeing(), everything()));
        assertArrayEquals(first, second);
    }

    @Test
    void aReportReadsBackAsItWasWritten() throws IOException {
        var report = run(FakeParityDevice.agreeing(), everything());
        assertEquals(InspectionReport.PASS, report.verdict(), report.toString());
        var bytes = json.write(report);
        assertEquals(report, json.readReport(bytes));
        assertTrue(new String(bytes, StandardCharsets.UTF_8).startsWith("{\n  \"schema\" : 1,"));
        var camera = (InspectionResult.Parity) report.actions().get(6).result();
        assertEquals(24 * 16, camera.rays());
        assertTrue(camera.cpuHits() > 0);
    }

    @Test
    void theExplainedRayIsTheCastRayAndItsHitIsAsserted() throws IOException {
        var ray = "\"origin\":[1.7,1.5,1.9],\"direction\":[-1.2,-1.0,-1.4]";
        var report = run(FakeParityDevice.agreeing(), SCENE, "{\"action\":\"raycast\",\"id\":\"r\"," + ray + "}",
                         "{\"action\":\"explain\",\"id\":\"e\"," + ray + "}",
                         "{\"action\":\"assert\",\"check\":\"hit\",\"of\":\"e\",\"expected\":true}");
        var cast = (InspectionResult.Raycast) report.actions().get(1).result();
        var explained = (InspectionResult.Explain) report.actions().get(2).result();
        assertEquals(InspectionReport.PASS, report.verdict(), report.toString());
        assertEquals(cast.hit(), explained.hit());
        assertNotNull(cast.hit().node());
        assertTrue(explained.steps().size() > 8);

        var distance = cast.hit().distance();
        var near = run(FakeParityDevice.agreeing(), SCENE, "{\"action\":\"raycast\",\"id\":\"r\"," + ray + "}",
                       "{\"action\":\"assert\",\"check\":\"distance\",\"of\":\"r\",\"value\":" + distance + "}");
        assertEquals(InspectionReport.PASS, near.verdict());
        var far = run(FakeParityDevice.agreeing(), SCENE, "{\"action\":\"raycast\",\"id\":\"r\"," + ray + "}",
                      "{\"action\":\"assert\",\"check\":\"distance\",\"of\":\"r\",\"value\":" + (distance + 0.01f) + "}");
        assertEquals(InspectionReport.FAIL, far.verdict());
        assertEquals(InspectionReport.FAIL, far.actions().get(2).status());
        assertEquals(InspectionReport.PASS, far.actions().get(1).status());
    }

    @Test
    void anAssertionThatDoesNotHoldFailsTheRun() throws IOException {
        var report = run(FakeParityDevice.agreeing(), SCENE, """
            {"action":"raycast","id":"away","origin":[2,2,2],"direction":[1,1,1]}""", """
            {"action":"assert","check":"hit","of":"away","expected":true}""");
        assertEquals(InspectionReport.FAIL, report.verdict());
        var assertion = (InspectionResult.Assertion) report.actions().get(2).result();
        assertEquals("true", assertion.expected());
        assertEquals("false", assertion.actual());
    }

    @Test
    void parityCountsEachKindOfMismatchAndExplainsTheFirstOnes() throws IOException {
        var changed = new ArrayList<Integer>();
        var device = new FakeParityDevice(cast -> {
            for (int i = 0; i < cast.hit().length && changed.size() < 3; i++) {
                if (cast.hit()[i]) {
                    switch (changed.size()) {
                        case 0 -> cast.hit()[i] = false;
                        case 1 -> cast.distance()[i] += 0.001f;
                        default -> cast.points()[3 * i] += 0.002f;
                    }
                    changed.add(i);
                }
            }
        });
        var report = run(device, SCENE, """
            {"action":"parity","id":"p","seed":3,"rays":256,"maxMismatches":2}""", """
            {"action":"assert","check":"parityMismatches","of":"p","max":2}""");
        var parity = (InspectionResult.Parity) report.actions().get(1).result();
        assertEquals(1, parity.hitMissMismatches());
        assertEquals(1, parity.distanceMismatches());
        assertEquals(1, parity.pointMismatches());
        assertEquals(3, parity.mismatches());
        assertEquals(parity.cpuHits() - 1, parity.deviceHits());
        assertEquals(0.001f, parity.worstDistanceDifference(), 1e-6f);
        assertEquals(changed.get(1), parity.worstDistanceRay());
        assertEquals(0.002f, parity.worstPointDifference(), 1e-6f);
        assertEquals(changed.get(2), parity.worstPointRay());
        assertEquals(List.of("hitMiss", "distance"),
                     parity.firstMismatches().stream().map(InspectionResult.Mismatch::kind).toList());
        for (var mismatch : parity.firstMismatches()) {
            assertTrue(!mismatch.cpuSteps().isEmpty(), "a mismatch without the CPU reader's account");
        }
        assertEquals(InspectionReport.FAIL, report.verdict());
    }

    @Test
    void aParityRunThatHitNothingCannotPassItsAssertion() throws IOException {
        // a camera that looks past the cube
        var report = run(FakeParityDevice.agreeing(), SCENE, """
            {"action":"camera","position":[3,3,3],"lookAt":[4,4,4],"width":8,"height":8}""", """
            {"action":"parity","id":"p","source":"camera"}""", """
            {"action":"assert","check":"parityMismatches","of":"p","max":0}""");
        assertEquals(InspectionReport.FAIL, report.actions().get(3).status());
        assertTrue(report.actions().get(3).error().contains("compared nothing"));
    }

    @Test
    void anActionThatCannotRunFailsAndTheRestStillRun() throws IOException {
        ParityDevice none = (data, rays) -> {
            throw new IllegalStateException("no OpenCL device");
        };
        var report = run(none, SCENE, """
            {"action":"parity","id":"p","seed":3,"rays":64}""", """
            {"action":"raycast","id":"r","origin":[2,2,2],"direction":[-1,-1,-1]}""");
        assertEquals(InspectionReport.FAIL, report.verdict());
        assertEquals("no OpenCL device", report.actions().get(1).error());
        assertEquals(InspectionReport.PASS, report.actions().get(2).status());
    }

    @Test
    void aSpecThatCannotRunIsRefused() {
        assertThrows(IOException.class, () -> spec("{\"action\":\"teleport\"}"));
        assertThrows(IOException.class, () -> spec("{\"action\":\"render\",\"widht\":3}"));
        assertThrows(IllegalArgumentException.class, () -> run(FakeParityDevice.agreeing()));
        assertThrows(IllegalArgumentException.class,
                     () -> run(FakeParityDevice.agreeing(), "{\"action\":\"render\",\"id\":\"a\"}",
                               "{\"action\":\"render\",\"id\":\"a\"}"));
    }

    @Test
    void aFrameOfNothingFailsItsAssertion() throws IOException {
        var report = run(FakeParityDevice.agreeing(), SCENE, """
            {"action":"camera","position":[3,3,3],"lookAt":[4,4,4],"width":8,"height":8}""", """
            {"action":"render","id":"f"}""", """
            {"action":"assert","check":"frameNonEmpty","of":"f"}""");
        assertEquals("fail", report.actions().get(3).status());
        assertEquals("0", ((InspectionResult.Assertion) report.actions().get(3).result()).actual());
        assertEquals("fail", report.verdict());
    }

    @Test
    void aFailedSceneLeavesNoSceneForTheActionsAfterIt() throws IOException {
        var report = run(FakeParityDevice.agreeing(), SCENE, CAMERA, """
            {"action":"scene","type":"spheres","seed":11,"grid":2}""", """
            {"action":"raycast","origin":[2,2,2],"direction":[-1,-1,-1]}""", """
            {"action":"render"}""");
        for (int i = 3; i < 5; i++) {
            assertEquals("fail", report.actions().get(i).status());
            assertTrue(report.actions().get(i).error().startsWith("no scene"), report.actions().get(i).error());
        }
    }

    @Test
    void aRunnerRunsOnce() throws IOException {
        var runner = new InspectionRunner(FakeParityDevice.agreeing());
        var spec = spec(SCENE);
        runner.run(spec);
        assertThrows(IllegalStateException.class, () -> runner.run(spec));
    }
}
