// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.inspect;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hellblazer.luciferase.esvt.traversal.ESVTTraversalSink;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the names of schema 1: within it names are added, never renamed or removed. {@code golden-report.json} is a
 * report as it was written, its explain steps replaced by one of each event and its mismatch steps cut to two; a name
 * added to the schema is added to the file (the run's report is left in target/).
 */
class InspectionReportShapeTest {

    /** Every action, an assertion, a failure, and a parity mismatch. */
    private static final String SPEC = """
        {"schema":1,"actions":[
         {"action":"scene","id":"s","type":"spheres","seed":11,"grid":32,"depth":5,"count":4,"contours":true},
         {"action":"camera","id":"c","position":[1.7,1.5,1.9],"lookAt":[0.5,0.5,0.5],"fovDegrees":45,"width":8,"height":8},
         {"action":"raycast","id":"r","origin":[1.7,1.5,1.9],"direction":[-1.2,-1.0,-1.4]},
         {"action":"explain","id":"e","pixel":[4,4]},
         {"action":"render","id":"f"},
         {"action":"parity","id":"p","source":"rays","maxMismatches":1,"toleratedMismatches":0,"minHits":1,
          "pairs":[{"origin":[1.7,1.5,1.9],"direction":[-1.2,-1.0,-1.4]}]},
         {"action":"parity","id":"q","seed":3,"rays":16,"minHits":1},
         {"action":"assert","id":"a","check":"distance","of":"r","value":1.0,"tolerance":10.0},
         {"action":"assert","check":"hit","of":"r","expected":true},
         {"action":"assert","check":"parityMismatches","of":"q","max":0},
         {"action":"assert","check":"frameNonEmpty","of":"f","min":1},
         {"action":"raycast","origin":[2,2,2],"direction":[0,0,0]}]}""";

    private final InspectionJson json = new InspectionJson();

    private InspectionReport produce() throws IOException {
        var device = new FakeParityDevice(cast -> {
            if (cast.hit().length == 1) {
                cast.distance()[0] += 1f;
            }
        });
        return new InspectionRunner(device).run(json.readSpec(SPEC.getBytes(StandardCharsets.UTF_8)));
    }

    private byte[] golden() throws IOException {
        try (var in = getClass().getResourceAsStream("/esvt/inspect/golden-report.json")) {
            return Objects.requireNonNull(in, "golden-report.json").readAllBytes();
        }
    }

    /** Every field path, with the values that say what a thing is. */
    private static Set<String> names(byte[] report) throws IOException {
        var names = new TreeSet<String>();
        collect("", new ObjectMapper().readTree(report), names);
        return names;
    }

    private static void collect(String path, JsonNode node, Set<String> names) {
        if (node.isArray()) {
            node.forEach(element -> collect(path + "[]", element, names));
        }
        node.fields().forEachRemaining(field -> {
            var at = path + "." + field.getKey();
            names.add(at);
            if (Set.of("action", "type", "kind", "status", "verdict", "check").contains(field.getKey())) {
                names.add(at + "=" + field.getValue().asText());
            }
            collect(at, field.getValue(), names);
        });
    }

    @Test
    void theReportHasTheNamesOfTheGoldenReport() throws IOException {
        var bytes = json.write(produce());
        Files.write(Path.of("target", "inspection-report-shape.json"), bytes);
        assertEquals(names(golden()), names(bytes));
    }

    @Test
    void theGoldenReportStillReadsWithEveryEventByName() throws IOException {
        var report = json.readReport(golden());
        assertEquals(produce().actions().size(), report.actions().size());
        var explain = (InspectionResult.Explain) report.actions().get(3).result();
        assertEquals(List.of(ESVTTraversalSink.Event.values()),
                     explain.steps().stream().map(ESVTTraversalSink.Step::event).toList());
        for (var entry : report.actions()) {
            assertNotNull(entry.input(), "an action type of the golden report no longer reads");
            assertTrue(entry.result() != null || entry.error() != null, "a result type no longer reads");
        }
    }

    @Test
    void theEventNamesAreTheseFifteen() {
        assertEquals("""
                     TREE_EMPTY ROOT_INVALID RAY_MISSED_CUBE RAY_REORIGINED NODE_ENTERED NODE_RESUMED \
                     NODE_SKIPPED_NO_CHILDREN CHILD_ENTERED CHILD_HIT CHILD_SKIPPED_EMPTY \
                     CHILD_SKIPPED_TETRAHEDRON_MISS CHILD_SKIPPED_CONTOUR_MISS CHILD_SKIPPED_PRUNED \
                     CHILD_SKIPPED_NOT_CLOSER ITERATION_LIMIT""",
                     String.join(" ", Arrays.stream(ESVTTraversalSink.Event.values()).map(Enum::name).toList()));
    }

    @Test
    void aReportFromALaterVersionOfTheSchemaStillReads() throws IOException {
        var later = """
            {"schema":1,"verdict":"pass","added":{"x":1},"actions":[
             {"index":0,"status":"pass","added":2,"input":{"action":"render","id":"f","added":3},
              "result":{"type":"explain","added":4,"ray":{"origin":[0,0,0],"direction":[1,0,0],"added":5},
                        "hit":{"hit":false,"added":6},
                        "steps":[{"event":"SOMETHING_NEW","nodeIndex":0,"added":7}]}},
             {"index":1,"status":"pass","input":{"action":"teleport"},"result":{"type":"teleport","where":1}}]}""";
        var report = json.readReport(later.getBytes(StandardCharsets.UTF_8));
        var explain = (InspectionResult.Explain) report.actions().getFirst().result();
        assertNull(explain.steps().getFirst().event());
        assertNull(report.actions().get(1).input());
        assertNull(report.actions().get(1).result());
    }
}
