/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/**
 * Runs the ES modules of the demo page ({@code simulation/src/main/resources/web}) under GraalJS, to test the page's
 * logic without a browser. There is no DOM, no {@code window}, no {@code fetch} and no Three.js: a module that touches
 * them at its top level cannot be loaded here, so what the tests run is the modules that import nothing, with their
 * collaborators passed in as fakes (see {@code predator-prey-grid-boxes.js}).
 * <p>
 * One instance owns one context and closes it; open it in try-with-resources, one per test, so no engine outlives a test.
 * <p>
 * The engine runs interpreter-only, on every JDK. A GraalVM JDK whose patch level differs from the GraalJS artifacts
 * ({@code 25.0.3}) refuses to start the optimizing runtime; a JDK that is not GraalVM has none. So the class sets, before
 * any Truffle class loads, {@code truffle.TruffleRuntime} to {@code DefaultTruffleRuntime} (the fallback runtime, which
 * compiles nothing and checks no compiler version), and the engine option {@code engine.WarnInterpreterOnly=false}
 * (the fallback runtime would otherwise log a warning on every engine). {@code js.esm-eval-returns-exports=true} makes
 * evaluating a module give back its exports.
 */
final class PageScript implements AutoCloseable {

    static {
        System.setProperty("truffle.TruffleRuntime", "com.oracle.truffle.api.impl.DefaultTruffleRuntime");
    }

    private final Context context = Context.newBuilder("js")
                                           .option("engine.WarnInterpreterOnly", "false")
                                           .option("js.esm-eval-returns-exports", "true")
                                           .build();

    /** Evaluates the ES module {@code web/<fileName>} from the classpath and returns its exports. */
    Value module(String fileName) {
        try (var in = PageScript.class.getResourceAsStream("/web/" + fileName)) {
            if (in == null) {
                throw new IllegalArgumentException("no web resource " + fileName);
            }
            var text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return context.eval(Source.newBuilder("js", text, fileName).mimeType("application/javascript+module").build());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Evaluates a script, for the small fakes a test passes to a module. */
    Value eval(String script) {
        return context.eval("js", script);
    }

    @Override
    public void close() {
        context.close();
    }
}
