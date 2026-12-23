/*
 * Copyright (c) 2026 Hal Hildebrand. All rights reserved.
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

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * When {@code @RequiresJavaFX} skips a test. The environment is given to the condition, so this runs anywhere.
 *
 * @author hal.hildebrand
 */
class JavaFXTestConditionTest {

    private static final String MAC   = "Mac OS X";
    private static final String LINUX = "Linux";

    private static boolean skips(Map<String, String> environment, String os) {
        return JavaFXTestCondition.reasonToSkip(environment::get, os, true, false).isPresent();
    }

    @Test
    void skipsWhenCiIsTrue() {
        assertTrue(skips(Map.of("CI", "true", "DISPLAY", ":0"), LINUX));
        assertTrue(skips(Map.of("CI", "true"), MAC));
    }

    @Test
    void runsInTheWeeklyJobWhereCiIsFalseAndGitHubActionsIsSet() {
        assertFalse(skips(Map.of("CI", "false", "GITHUB_ACTIONS", "true"), MAC));
    }

    @Test
    void readsNoOtherCiVariable() {
        assertFalse(skips(Map.of("GITHUB_ACTIONS", "true", "CONTINUOUS_INTEGRATION", "true", "JENKINS_URL", "x",
                                 "BUILDKITE", "true", "TF_BUILD", "True"), MAC));
        assertFalse(skips(Map.of("CI", "", "DISPLAY", ":0"), LINUX), "only CI=true counts");
    }

    @Test
    void skipsOnLinuxWithNoDisplayAndNotOnAMac() {
        assertTrue(skips(Map.of(), LINUX));
        assertFalse(skips(Map.of("DISPLAY", ":99"), LINUX));
        assertFalse(skips(Map.of(), MAC), "a Mac has no DISPLAY variable");
    }

    @Test
    void skipsWhenTheSystemPropertyAsks() {
        assertTrue(JavaFXTestCondition.reasonToSkip(name -> null, MAC, false, true).isPresent());
    }
}
