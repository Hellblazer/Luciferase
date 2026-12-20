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
package com.hellblazer.luciferase.portal.web;

import com.hellblazer.luciferase.portal.web.service.EntityCapExceededException;
import com.hellblazer.luciferase.portal.web.service.NotFoundException;
import com.hellblazer.luciferase.portal.web.service.RenderBuildException;
import io.javalin.testtools.JavalinTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Only a request for a missing resource is a 404. A {@link NoSuchElementException} raised inside an index or a
 * builder is a defect: it answers 500 and is logged with its stack (Luciferase-c79fg).
 */
@Timeout(60)
class ErrorMappingTest {

    @Test
    void missingSessionIs404WithTheReason() {
        var server = new SpatialInspectorServer(0);
        JavalinTest.test(server.app(), (javalin, client) -> {
            var response = client.get("/api/spatial/info?sessionId=no-such-session");
            assertEquals(404, response.code());
            var body = response.body().string();
            assertTrue(body.contains("Session not found: no-such-session"), body);
            assertTrue(body.contains("\"type\":\"NotFound\""), body);
        });
    }

    @Test
    void notFoundExceptionFromAHandlerIs404() {
        var server = new SpatialInspectorServer(0);
        server.app().get("/test/missing", ctx -> {
            throw new NotFoundException("thing not found");
        });
        JavalinTest.test(server.app(), (javalin, client) -> {
            var response = client.get("/test/missing");
            assertEquals(404, response.code());
            assertTrue(response.body().string().contains("thing not found"));
        });
    }

    @Test
    void bareNoSuchElementExceptionIs500NotFound404() {
        var server = new SpatialInspectorServer(0);
        server.app().get("/test/empty", ctx -> {
            throw new NoSuchElementException("No value present");
        });
        JavalinTest.test(server.app(), (javalin, client) -> {
            var response = client.get("/test/empty");
            assertEquals(500, response.code());
            var body = response.body().string();
            assertTrue(body.contains("No value present"), body);
            assertTrue(body.contains("\"type\":\"NoSuchElementException\""), body);
        });
    }

    /** Throws {@code toThrow} from a route and checks the status and that the body names the exception class. */
    private static void assertMessagelessAnswers(RuntimeException toThrow, int status, String type, String className) {
        var server = new SpatialInspectorServer(0);
        server.app().get("/test/nomessage", ctx -> {
            throw toThrow;
        });
        JavalinTest.test(server.app(), (javalin, client) -> {
            var response = client.get("/test/nomessage");
            assertEquals(status, response.code());
            var body = response.body().string();
            assertTrue(body.contains("\"error\":\"" + className + "\""), body);
            assertTrue(body.contains("\"type\":\"" + type + "\""), body);
        });
    }

    @Test
    void messagelessNotFoundAnswers404() {
        assertMessagelessAnswers(new NotFoundException(null), 404, "NotFound", "NotFoundException");
    }

    @Test
    void messagelessIllegalArgumentAnswers400() {
        assertMessagelessAnswers(new IllegalArgumentException(), 400, "BadRequest", "IllegalArgumentException");
    }

    @Test
    void messagelessIllegalStateAnswers409() {
        assertMessagelessAnswers(new IllegalStateException(), 409, "Conflict", "IllegalStateException");
    }

    @Test
    void messagelessEntityCapAnswers413() {
        assertMessagelessAnswers(new EntityCapExceededException(null), 413, "PayloadTooLarge",
                                 "EntityCapExceededException");
    }

    @Test
    void messagelessRenderBuildFailureAnswers422() {
        assertMessagelessAnswers(new RenderBuildException(null), 422, "BuildFailed", "RenderBuildException");
    }

    @Test
    void exceptionWithoutAMessageStillAnswers500() {
        var server = new SpatialInspectorServer(0);
        server.app().get("/test/nomessage", ctx -> {
            throw new NoSuchElementException();
        });
        JavalinTest.test(server.app(), (javalin, client) -> {
            var response = client.get("/test/nomessage");
            assertEquals(500, response.code());
            assertTrue(response.body().string().contains("\"error\":\"NoSuchElementException\""));
        });
    }
}
