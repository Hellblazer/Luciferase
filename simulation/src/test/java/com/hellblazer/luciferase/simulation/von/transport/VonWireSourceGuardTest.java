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

package com.hellblazer.luciferase.simulation.von.transport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Source-level guard for RDR-004 Direction B (Luciferase-irh): no Java serialization stream may appear
 * under {@code simulation/src/main/java/.../von}, which holds the VoN socket transport and the wire types.
 * A new {@code ObjectInputStream} or {@code ObjectOutputStream} there fails this test; so does a new
 * {@code ObjectInputFilter}, the half-measure that Direction A used.
 * <p>
 * Comments are stripped before matching, so text that explains why Java serialization is gone does not
 * trip it. The detector itself is tested on fixed snippets so the guard cannot pass by matching nothing.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class VonWireSourceGuardTest {

    private static final Pattern FORBIDDEN = Pattern.compile(
        "\\b(ObjectInputStream|ObjectOutputStream|ObjectInputFilter)\\b");

    /** The von source directory, whether surefire runs from the module or from the repository root. */
    static Path vonSourceDir() {
        var rel = Path.of("src/main/java/com/hellblazer/luciferase/simulation/von");
        for (var base : List.of(Path.of(""), Path.of("simulation"))) {
            var candidate = base.resolve(rel);
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        throw new AssertionError("cannot find " + rel + " from " + Path.of("").toAbsolutePath());
    }

    static String stripComments(String source) {
        return source.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("//[^\n]*", " ");
    }

    static boolean usesJavaSerializationStreams(String source) {
        return FORBIDDEN.matcher(stripComments(source)).find();
    }

    @Test
    void noJavaSerializationStreamUnderVon() throws IOException {
        var offenders = new ArrayList<String>();
        int examined = 0;
        try (Stream<Path> files = Files.walk(vonSourceDir())) {
            for (var file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                examined++;
                if (usesJavaSerializationStreams(Files.readString(file))) {
                    offenders.add(file.toString());
                }
            }
        }
        // Non-vacuity: the tree has dozens of files, including the transport package.
        assertTrue(examined >= 25, "expected to examine at least 25 source files under von; examined " + examined);
        assertEquals(List.of(), offenders, "Java serialization streams are not allowed on the VoN wire");
    }

    @Test
    void detectorFlagsCodeAndIgnoresComments() {
        assertTrue(usesJavaSerializationStreams("import java.io.ObjectInputStream;\nclass A {}"));
        assertTrue(usesJavaSerializationStreams("class A { void f(java.io.OutputStream o) throws Exception "
                                                + "{ new java.io.ObjectOutputStream(o); } }"));
        assertTrue(usesJavaSerializationStreams("class A { Object f(){ return ObjectInputFilter.Config.createFilter(\"!*\"); } }"));
        assertFalse(usesJavaSerializationStreams("/** was an ObjectInputStream */ class A {} // ObjectOutputStream"));
        assertFalse(usesJavaSerializationStreams("class A { String s = \"MyObjectInputStreamish\"; }"),
                    "a longer identifier is not the JDK class");
    }
}
