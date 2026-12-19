/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import org.junit.jupiter.api.Test;

/**
 * JUnit launcher for the predator/prey web demo. The demo itself is {@link PredatorPreyGridDemo}
 * (simulation in {@link PredatorPreyGridSimulation}); this class only starts it from the IDE or Maven.
 * <p>
 * Usage:
 * <pre>
 * mvn test -pl simulation -Dtest=PredatorPreyGridWebDemo [-Dpredatorprey.port=7081] [-Dpredatorprey.runSeconds=90]
 * </pre>
 * Then open http://localhost:7081/predator-prey-grid.html. Without {@code predatorprey.runSeconds} it runs
 * until the JVM is stopped. The name does not end in {@code Test}, so no CI batch runs it.
 */
public class PredatorPreyGridWebDemo {

    @Test
    void runWebDemo() throws Exception {
        PredatorPreyGridDemo.main(new String[0]);
    }
}
