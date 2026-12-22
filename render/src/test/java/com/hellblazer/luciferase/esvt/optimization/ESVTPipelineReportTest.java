/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.esvt.optimization;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import com.hellblazer.luciferase.sparse.optimization.Optimizer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the pipeline reports about its stages (Luciferase-r8jrw): no improvement factor that nothing measured, a plain
 * statement of whether each stage changed the layout and why it did not, and a stage that throws logged and named.
 */
class ESVTPipelineReportTest {

    private static ESVTData sphere;

    @BeforeAll
    static void build() {
        sphere = new ESVTBuilder().buildFromVoxels(ContourFixtures.sphere(32, 32, 32, 14f), 5, 64);
    }

    /** A stage that throws, with a message or without one. */
    static final class Failing implements Optimizer<ESVTData> {
        private final RuntimeException failure;

        Failing(RuntimeException failure) {
            this.failure = failure;
        }

        @Override
        public ESVTData optimize(ESVTData input) {
            throw failure;
        }
    }

    private ListAppender<ILoggingEvent> logged;
    private Logger pipelineLogger;

    @BeforeEach
    void captureLog() {
        pipelineLogger = (Logger) LoggerFactory.getLogger(
            com.hellblazer.luciferase.sparse.optimization.AbstractOptimizationPipeline.class);
        logged = new ListAppender<>();
        logged.start();
        pipelineLogger.addAppender(logged);
    }

    @AfterEach
    void releaseLog() {
        pipelineLogger.detachAppender(logged);
    }

    @Test
    void noStageReportsAnImprovementItDidNotMeasure() {
        var result = ESVTOptimizationPipeline.createDefaultPipeline().optimize(sphere);
        var report = result.report();
        assertEquals(4, report.steps().size());
        for (var step : report.steps()) {
            assertEquals(1.0f, step.improvementFactor(), step.optimizerName());
            for (var key : step.details().keySet()) {
                var k = key.toLowerCase();
                assertFalse(k.contains("efficiency") || k.contains("locality") || k.contains("reduction")
                            || k.contains("improvement"), step.optimizerName() + " reports " + key);
            }
        }
        assertEquals(1.0f, report.overallImprovement());
        var summary = report.summary();
        assertFalse(summary.containsKey("cumulativeImprovement") || summary.containsKey("stepImprovements")
                    || summary.containsKey("mostEffectiveOptimizer") || summary.containsKey("averageImprovementPerStep"),
                    "summary: " + summary);
        assertEquals(4, summary.get("totalSteps"));
        assertEquals(2L, summary.get("stepsThatChangedLayout"));
        assertEquals(0L, summary.get("stepsThatFailed"));
        assertTrue(result.performanceMetrics().isEmpty(), "metrics: " + result.performanceMetrics());
    }

    @Test
    void eachStageSaysWhetherItChangedTheLayout() {
        var steps = ESVTOptimizationPipeline.createDefaultPipeline().optimize(sphere).report().steps();
        // The default pipeline ends depth first: coalescing, bandwidth, memory, traversal
        var coalescing = steps.get(0).details();
        var bandwidth = steps.get(1).details();
        var memory = steps.get(2).details();
        var traversal = steps.get(3).details();
        assertEquals(true, memory.get("layoutChanged"));
        assertEquals(true, coalescing.get("layoutChanged"));
        // The measured counts: the builder's layout has 793 of 1,003 blocks across a line, the coalescing stage, which
        // lays out from the structure, leaves 124, and the memory stage after it 164
        assertEquals(793, coalescing.get("blocksAcrossCacheLinesBefore"));
        assertEquals(124, coalescing.get("blocksAcrossCacheLinesAfter"));
        assertEquals(124, memory.get("blocksAcrossCacheLinesBefore"));
        assertEquals(164, memory.get("blocksAcrossCacheLinesAfter"));
        for (var details : new java.util.Map[] { bandwidth, traversal }) {
            assertEquals(false, details.get("layoutChanged"));
            assertEquals("this stage does not reorder nodes", details.get("layoutLeftAsIs"));
            assertFalse(details.containsKey("blocksAcrossCacheLinesBefore"));
        }
    }

    @Test
    void aTreeThatIsNotATreeIsReportedAsLeftAsItIs() {
        var nodes = new ESVTNodeUnified[10];
        for (int i = 0; i < nodes.length; i++) {
            nodes[i] = new ESVTNodeUnified((byte) (i % 6));
            nodes[i].setChildMask(0xFF);
            nodes[i].setChildPtr(1);
        }
        var data = new ESVTData(nodes, new int[0], new int[0], 0, 4, 5, 5, 0, null);
        var result = ESVTOptimizationPipeline.createDefaultPipeline().optimize(data);
        assertSame(data, result.optimizedData());
        var steps = result.report().steps();
        for (var i : new int[] { 0, 2 }) {
            assertEquals(false, steps.get(i).details().get("layoutChanged"), steps.get(i).optimizerName());
            assertEquals("the pointers do not form a tree", steps.get(i).details().get("layoutLeftAsIs"));
        }
        assertEquals(0L, result.report().summary().get("stepsThatChangedLayout"));
        assertEquals("fewer than two nodes", ESVTLayout.whyUnchanged(
            new ESVTData(new ESVTNodeUnified[] { new ESVTNodeUnified((byte) 0) }, 0, 1, 1, 0)));
    }

    @Test
    void aStageThatThrowsIsLoggedNamedAndTheDataGoesOn() {
        var pipeline = new ESVTOptimizationPipeline();
        pipeline.addOptimizer(new Failing(new IllegalStateException("boom")));
        pipeline.addOptimizer(new ESVTMemoryOptimizer());

        var result = pipeline.optimize(sphere);

        var steps = result.report().steps();
        assertEquals(2, steps.size());
        assertTrue(steps.get(0).hasError());
        assertEquals("Failing", steps.get(0).optimizerName());
        assertTrue(steps.get(0).getErrorMessage().contains("IllegalStateException")
                   && steps.get(0).getErrorMessage().contains("boom"), steps.get(0).getErrorMessage());
        assertEquals(1.0f, steps.get(0).improvementFactor());
        assertEquals(false, steps.get(1).hasError());
        assertEquals(true, steps.get(1).details().get("layoutChanged"), "the next stage still ran on the input");
        assertNotNull(result.optimizedData());
        assertEquals(1L, result.report().summary().get("stepsThatFailed"));
        assertTrue(result.report().hasErrors());

        var warnings = logged.list.stream().filter(e -> e.getLevel() == Level.WARN).toList();
        assertEquals(1, warnings.size(), "one warning: " + warnings);
        var warning = warnings.get(0);
        assertTrue(warning.getFormattedMessage().contains("Failing"), warning.getFormattedMessage());
        assertNotNull(warning.getThrowableProxy(), "the exception is logged with its stack");
        assertEquals("boom", warning.getThrowableProxy().getMessage());
    }

    @Test
    void aStageThatThrowsWithoutAMessageIsReportedToo() {
        var pipeline = new ESVTOptimizationPipeline();
        pipeline.addOptimizer(new Failing(new UnsupportedOperationException()));

        var result = pipeline.optimize(sphere);

        assertSame(sphere, result.optimizedData());
        var step = result.report().steps().get(0);
        assertTrue(step.hasError());
        assertEquals("UnsupportedOperationException", step.getErrorMessage());
    }
}
