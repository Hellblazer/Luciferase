/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.portal.esvo.renderer;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.portal.mesh.octree.OctreeNodeMeshRenderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OctreeRenderer times a render with its injected clock and logs the figure (Luciferase-c79fg).
 */
@Timeout(60)
class OctreeRendererClockTest {

    @Test
    void rejectsANullClock() {
        assertThrows(NullPointerException.class,
                     () -> new OctreeRenderer(4, OctreeNodeMeshRenderer.Strategy.BATCHED,
                                              OctreeRenderer.ColorScheme.DEPTH_GRADIENT, true, null));
    }

    @Test
    void renderLogsTheElapsedTimeOfTheInjectedClock() {
        var nanos = new AtomicLong(1_000_000_000L);
        Clock stepping = new Clock() {
            @Override
            public long currentTimeMillis() {
                return 0;
            }

            @Override
            public long nanoTime() {
                return nanos.addAndGet(12_500_000L);
            }
        };
        var root = new ESVONodeUnified();
        root.setValid(true);
        var data = ESVOOctreeData.fromNodes(new ESVONodeUnified[] {root});
        var renderer = new OctreeRenderer(4, OctreeNodeMeshRenderer.Strategy.BATCHED,
                                          OctreeRenderer.ColorScheme.DEPTH_GRADIENT, true, stepping);

        var logger = (Logger) LoggerFactory.getLogger(OctreeRenderer.class);
        var previousLevel = logger.getLevel();
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.DEBUG);
        try {
            renderer.render(data, 0, 4);
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
        }

        assertTrue(appender.list.stream().anyMatch(e -> e.getFormattedMessage().endsWith("nodes in 12.50 ms")),
                   appender.list.toString());
    }
}
