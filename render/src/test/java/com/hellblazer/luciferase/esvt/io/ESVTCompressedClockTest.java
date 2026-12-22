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
package com.hellblazer.luciferase.esvt.io;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import com.hellblazer.luciferase.render.SteppingClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The compressed (de)serializers log how long they took, read from the injected clock (Luciferase-c79fg).
 */
@Timeout(60)
class ESVTCompressedClockTest {

    private static final long STEP_NS = 7_000_000L;

    @TempDir
    Path dir;

    private static ESVTData sample() {
        var nodes = new ESVTNodeUnified[2];
        nodes[0] = new ESVTNodeUnified(ESVTNodeUnified.CUBE_ROOT_TYPE);
        nodes[0].setChildMask((byte) 0x01);
        nodes[0].setChildPtr(1);
        nodes[1] = new ESVTNodeUnified((byte) 1);
        nodes[1].setLeafMask((byte) 0xFF);
        return new ESVTData(nodes, new int[0], new int[0], ESVTNodeUnified.CUBE_ROOT_TYPE, 1, 1, 1, 8, null);
    }

    private static ListAppender<ILoggingEvent> attach(Class<?> type) {
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        ((Logger) LoggerFactory.getLogger(type)).addAppender(appender);
        return appender;
    }

    private static void detach(Class<?> type, ListAppender<ILoggingEvent> appender) {
        ((Logger) LoggerFactory.getLogger(type)).detachAppender(appender);
    }

    @Test
    void serializerLogsTheElapsedMillisecondsOfTheClock() throws Exception {
        var appender = attach(ESVTCompressedSerializer.class);
        try (var serializer = new ESVTCompressedSerializer(SteppingClock.nanos(STEP_NS))) {
            serializer.serialize(sample(), dir.resolve("a.esvtz"));
        } finally {
            detach(ESVTCompressedSerializer.class, appender);
        }

        assertEquals(1, appender.list.size());
        assertTrue(appender.list.get(0).getFormattedMessage().endsWith(", 7ms)"),
                   appender.list.get(0).getFormattedMessage());
    }

    @Test
    void deserializerLogsTheElapsedMillisecondsOfTheClock() throws Exception {
        var file = dir.resolve("b.esvtz");
        try (var serializer = new ESVTCompressedSerializer()) {
            serializer.serialize(sample(), file);
        }
        var appender = attach(ESVTCompressedDeserializer.class);
        try (var deserializer = new ESVTCompressedDeserializer(SteppingClock.nanos(STEP_NS))) {
            deserializer.deserialize(file);
        } finally {
            detach(ESVTCompressedDeserializer.class, appender);
        }

        assertEquals(1, appender.list.size());
        assertTrue(appender.list.get(0).getFormattedMessage().endsWith(", 7ms"),
                   appender.list.get(0).getFormattedMessage());
    }
}
