// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.inspect;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** When a parity action fails, and what counts as a mismatch. */
class InspectionParityRuleTest {

    private static final String SCENE = """
        {"action":"scene","type":"spheres","seed":11,"grid":32,"depth":5,"count":4}""";
    /** A ray into the spheres, with a contour normal at its hit. */
    private static final String HIT   = """
        {"origin":[1.7,1.5,1.9],"direction":[-1.2,-1.0,-1.4]}""";
    private static final String MISS  = """
        {"origin":[2,2,2],"direction":[1,1,1]}""";

    private final InspectionJson json = new InspectionJson();

    private InspectionReport run(ParityDevice device, String... actions) throws IOException {
        var text = "{\"actions\":[" + String.join(",", actions) + "]}";
        return new InspectionRunner(device).run(json.readSpec(text.getBytes(StandardCharsets.UTF_8)));
    }

    private static String pairs(int hits, int misses, String more) {
        var rays = new ArrayList<String>();
        for (int i = 0; i < hits; i++) {
            rays.add(HIT);
        }
        for (int i = 0; i < misses; i++) {
            rays.add(MISS);
        }
        return "{\"action\":\"parity\",\"id\":\"p\",\"source\":\"rays\",\"pairs\":[" + String.join(",", rays) + "]"
               + more + "}";
    }

    private InspectionResult.Parity parity(InspectionReport report) {
        var entry = report.actions().get(1);
        assertTrue(entry.result() != null, entry.error());
        return (InspectionResult.Parity) entry.result();
    }

    private static FakeParityDevice first(Consumer<ParityDevice.Cast> change) {
        return new FakeParityDevice(change);
    }

    private void verdict(String expected, InspectionReport report) {
        assertEquals(expected, report.verdict(), report.toString());
        assertEquals(expected, report.actions().get(1).status());
    }

    @Test
    void aMismatchFailsTheActionWithoutAnAssertion() throws IOException {
        var device = first(cast -> cast.hit()[0] = false);
        var report = run(device, SCENE, pairs(3, 0, ""));
        verdict("fail", report);
        assertEquals(1, parity(report).mismatches());
        assertEquals(0, parity(report).toleratedMismatches());
        verdict("pass", run(device, SCENE, pairs(3, 0, ",\"toleratedMismatches\":1")));
    }

    @Test
    void tooFewHitsFailTheActionWithoutAnAssertion() throws IOException {
        var device = FakeParityDevice.agreeing();
        var none = run(device, SCENE, pairs(0, 3, ""));
        verdict("fail", none);
        assertEquals(1, parity(none).minHits());
        var one = run(device, SCENE, pairs(1, 4095, ""));
        verdict("fail", one);
        assertEquals(1, parity(one).cpuHits());
        assertEquals(41, parity(one).minHits(), "one ray in a hundred");
        verdict("pass", run(device, SCENE, pairs(41, 4055, "")));
        verdict("fail", run(device, SCENE, pairs(40, 4056, "")));
        verdict("pass", run(device, SCENE, pairs(1, 4095, ",\"minHits\":1")));
    }

    @Test
    void distancesAndPointsMatchAtFiveMillionthsAndNotAtTwoHundredThousandths() throws IOException {
        record Case(String name, Consumer<ParityDevice.Cast> change, String kind) {
        }
        var cases = List.of(new Case("distance 5e-6", c -> c.distance()[0] += 5e-6f, null),
                            new Case("distance 2e-5", c -> c.distance()[0] += 2e-5f, "distance"),
                            new Case("distance NaN", c -> c.distance()[0] = Float.NaN, "distance"),
                            new Case("point 5e-6", c -> c.points()[0] += 5e-6f, null),
                            new Case("point 2e-5", c -> c.points()[0] += 2e-5f, "point"),
                            new Case("point NaN", c -> c.points()[0] = Float.NaN, "point"),
                            new Case("normal 5e-6", c -> c.normals()[0] += 5e-6f, null),
                            new Case("normal 2e-5", c -> c.normals()[0] += 2e-5f, "normal"),
                            new Case("normal NaN", c -> c.normals()[0] = Float.NaN, "normal"));
        for (var one : cases) {
            var result = parity(run(first(one.change()), SCENE, pairs(1, 0, "")));
            assertEquals(1, result.normalsCompared(), "the ray must have a contour normal to test normals with");
            assertEquals(one.kind() == null ? List.of() : List.of(one.kind()),
                         result.firstMismatches().stream().map(InspectionResult.Mismatch::kind).toList(), one.name());
            assertEquals(one.kind() == null ? 0 : 1, result.mismatches(), one.name());
            assertEquals("normal".equals(one.kind()) ? 1 : 0, result.normalMismatches(), one.name());
        }
    }

    @Test
    void negatedNormalsAreMismatches() throws IOException {
        var device = first(cast -> {
            for (int i = 0; i < cast.normals().length; i++) {
                cast.normals()[i] = -cast.normals()[i];
            }
        });
        var report = run(device, SCENE, "{\"action\":\"parity\",\"seed\":3,\"rays\":512}");
        verdict("fail", report);
        var result = parity(report);
        assertTrue(result.normalsCompared() > 10, "normals compared: " + result.normalsCompared());
        assertEquals(result.normalsCompared(), result.normalMismatches());
        assertEquals(2f, result.worstNormalDifference(), 1e-5f);
        assertTrue(result.worstNormalRay() >= 0);
    }

    @Test
    void aFarDistanceIsAllowedFourUlps() throws IOException {
        // HIT from 200 farther back along itself: a float's last place at 200 is 1.5e-5
        var far = """
            {"action":"parity","source":"rays","pairs":[{"origin":[116.116,96.846,135.384],
             "direction":[-1.2,-1.0,-1.4]}]}""";
        float ulp = Math.ulp(200f);
        var near = parity(run(first(c -> c.distance()[0] += 2 * ulp), SCENE, far));
        assertEquals(1, near.cpuHits(), "the far ray must hit");
        assertEquals(0, near.mismatches(), "two ulps at 200 are more than 1e-5 and allowed");
        assertEquals(1, parity(run(first(c -> c.distance()[0] += 8 * ulp), SCENE, far)).distanceMismatches());
    }

    @Test
    void aReportedRayReplaysAsTheSameRay() throws IOException {
        var device = first(cast -> cast.hit()[3] = !cast.hit()[3]);
        var seeded = parity(run(device, SCENE, "{\"action\":\"parity\",\"seed\":3,\"rays\":256}"));
        var mismatch = seeded.firstMismatches().getFirst();
        var origin = mismatch.input().origin();
        var direction = mismatch.input().direction();
        var replay = run(FakeParityDevice.agreeing(), SCENE,
                         "{\"action\":\"raycast\",\"origin\":" + origin + ",\"direction\":" + direction + "}");
        assertEquals(mismatch.input(), ((InspectionResult.Raycast) replay.actions().get(1).result()).ray());
    }

    @Test
    void grazingIsASourceOfRaysDrawnFromASeed() throws IOException {
        var seen = new ArrayList<float[]>();
        ParityDevice device = (data, rays) -> {
            seen.add(rays);
            return FakeParityDevice.agreeing().cast(data, rays);
        };
        var report = run(device, SCENE, "{\"action\":\"parity\",\"source\":\"grazing\",\"seed\":9,\"rays\":500}");
        verdict("pass", report);
        assertEquals("grazing", parity(report).source());
        org.junit.jupiter.api.Assertions.assertArrayEquals(InspectionRays.grazing(9, 500), seen.getFirst());
    }

    @Test
    void theRangesOfAParityActionAreEnforced() throws IOException {
        var device = FakeParityDevice.agreeing();
        verdict("pass", run(device, SCENE, pairs(2, 0, ",\"maxMismatches\":100,\"minHits\":2")));
        for (var bad : List.of(pairs(2, 0, ",\"maxMismatches\":101"), pairs(2, 0, ",\"maxMismatches\":-1"),
                               pairs(2, 0, ",\"toleratedMismatches\":-1"), pairs(2, 0, ",\"toleratedMismatches\":3"),
                               pairs(2, 0, ",\"minHits\":0"), pairs(2, 0, ",\"minHits\":3"),
                               pairs(2, 0, ",\"seed\":1"), pairs(2, 0, ",\"rays\":2"), pairs(0, 10_001, ""),
                               "{\"action\":\"parity\",\"source\":\"rays\"}",
                               "{\"action\":\"parity\",\"source\":\"rays\",\"pairs\":[]}",
                               "{\"action\":\"parity\",\"source\":\"rays\",\"pairs\":[null]}",
                               "{\"action\":\"parity\",\"source\":\"rays\",\"pairs\":[{\"origin\":[1,1,1]}]}",
                               "{\"action\":\"parity\",\"seed\":1,\"pairs\":[" + HIT + "]}",
                               "{\"action\":\"parity\",\"source\":\"camera\",\"seed\":1}",
                               "{\"action\":\"parity\",\"seed\":1,\"rays\":0}",
                               "{\"action\":\"parity\",\"seed\":1,\"rays\":1000001}",
                               "{\"action\":\"parity\",\"source\":\"grazing\"}")) {
            var entry = run(device, SCENE, bad).actions().get(1);
            var shown = bad.length() > 200 ? bad.substring(0, 200) : bad;
            assertEquals("fail", entry.status(), shown);
            assertTrue(entry.error() != null && entry.result() == null, shown);
        }
    }

    @Test
    void theRangesOfASceneAreEnforced() throws IOException {
        var device = FakeParityDevice.agreeing();
        var scene = "{\"action\":\"scene\",\"type\":\"%s\",\"seed\":1,\"grid\":%d,\"depth\":%d,\"count\":%d}";
        for (var good : List.of(scene.formatted("spheres", 16, 4, 64), scene.formatted("scatter", 32, 5, 100_000),
                                scene.formatted("spheres", 4, 1, 64))) {
            var entry = run(device, good).actions().getFirst();
            assertEquals("pass", entry.status(), good + " " + entry.error());
        }
        for (var bad : List.of(scene.formatted("spheres", 16, 4, 65), scene.formatted("scatter", 32, 5, 100_001),
                               scene.formatted("spheres", 3, 4, 1), scene.formatted("spheres", 257, 4, 1),
                               scene.formatted("spheres", 16, 0, 1), scene.formatted("spheres", 16, 22, 1),
                               scene.formatted("spheres", 16, 4, 0))) {
            var entry = run(device, bad).actions().getFirst();
            assertEquals("fail", entry.status(), bad);
            assertTrue(entry.error().contains("-"), bad + ": the refusal states the range, not: " + entry.error());
        }
    }
}
