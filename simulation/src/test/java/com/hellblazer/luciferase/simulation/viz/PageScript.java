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
 * One instance owns one context and closes it; open it in a test and close it there, so no engine outlives a test.
 * <p>
 * The engine runs on Truffle's interpreter runtime, so the tests do not depend on the Graal version of the JDK they run
 * on. The class sets, before any Truffle class loads, {@code truffle.TruffleRuntime} to {@code DefaultTruffleRuntime},
 * and the engine option {@code engine.WarnInterpreterOnly=false} (the interpreter runtime would otherwise log a warning
 * on every engine). {@code js.esm-eval-returns-exports=true} makes evaluating a module give back its exports. Run with
 * GraalVM 25.0.1, 25.0.2 and 25.0.3 (the GraalJS artifacts are 25.0.3) on the test classpath; no non-Graal JDK was
 * available to try. The constructor fails if the engine reports a runtime other than {@code Interpreted}, which happens
 * when another test in the same JVM started Truffle before this class set the property: that fails loudly instead of
 * running on the other runtime.
 */
final class PageScript implements AutoCloseable {

    static {
        System.setProperty("truffle.TruffleRuntime", "com.oracle.truffle.api.impl.DefaultTruffleRuntime");
    }

    /** What {@code Engine.getImplementationName()} reads on the interpreter runtime. */
    static final String INTERPRETER_RUNTIME = "Interpreted";

    private final Context context;

    PageScript() {
        var started = Context.newBuilder("js")
                             .option("engine.WarnInterpreterOnly", "false")
                             .option("js.esm-eval-returns-exports", "true")
                             .build();
        var runtime = started.getEngine().getImplementationName();
        if (!INTERPRETER_RUNTIME.equals(runtime)) {
            started.close();
            throw new IllegalStateException("The page tests need the interpreter runtime but the engine runs '" + runtime
                                            + "': Truffle was initialised in this JVM before PageScript set truffle.TruffleRuntime");
        }
        context = started;
    }

    /** The name of the runtime the engine runs on. */
    String runtime() {
        return context.getEngine().getImplementationName();
    }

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
