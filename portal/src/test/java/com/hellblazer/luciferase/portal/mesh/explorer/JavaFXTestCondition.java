/*
 * Copyright (c) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.portal.mesh.explorer;

import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * Skips a {@code @RequiresJavaFX} test where the JavaFX toolkit is not to be started: when {@code CI} is
 * {@code "true"}, as the other CI gates read it; when {@code -Dskip.javafx.tests=true}; and on Linux or Unix with no
 * {@code DISPLAY} under {@code java.awt.headless=true}. {@code GITHUB_ACTIONS} and other CI variables are not read,
 * so a GitHub job that sets {@code CI=false} runs the test.
 * 
 * @author hal.hildebrand
 */
public class JavaFXTestCondition implements ExecutionCondition {
    
    private static final String SKIP_JAVAFX_TESTS = "skip.javafx.tests";
    
    @Override
    public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
        // spelled out, so the CI gate inventory counts this file's read of CI
        var ci = System.getenv("CI");
        UnaryOperator<String> environment = name -> name.equals("CI") ? ci : System.getenv(name);
        var reason = reasonToSkip(environment, System.getProperty("os.name"),
                                  Boolean.getBoolean("java.awt.headless"), Boolean.getBoolean(SKIP_JAVAFX_TESTS));
        if (reason.isPresent()) {
            return ConditionEvaluationResult.disabled(reason.get());
        }
        // Check if JavaFX runtime is available
        if (!isJavaFXAvailable()) {
            return ConditionEvaluationResult.disabled("JavaFX runtime not available");
        }
        return ConditionEvaluationResult.enabled("JavaFX tests can run");
    }

    /** Why a test is to be skipped in this environment, or empty. */
    static Optional<String> reasonToSkip(UnaryOperator<String> environment, String osName, boolean headless,
                                         boolean skipProperty) {
        if (skipProperty) {
            return Optional.of("JavaFX tests disabled by system property");
        }
        if ("true".equals(environment.apply("CI"))) {
            return Optional.of("JavaFX tests disabled in CI environment");
        }
        var os = osName.toLowerCase();
        if ((os.contains("nix") || os.contains("nux")) && environment.apply("DISPLAY") == null && headless) {
            return Optional.of("No display available for JavaFX");
        }
        return Optional.empty();
    }

    private boolean isJavaFXAvailable() {
        try {
            // Try to load a JavaFX class
            Class.forName("javafx.application.Platform");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }
}