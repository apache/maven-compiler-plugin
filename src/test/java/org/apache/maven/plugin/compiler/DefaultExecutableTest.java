/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.maven.plugin.compiler;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Tests the compiler executable that a forked compilation uses by default.
 */
class DefaultExecutableTest {
    /**
     * The default must be the {@code javac} of the JDK running the build, not a {@code javac} looked up on the
     * {@code PATH}, which can belong to another JDK.
     */
    @Test
    void usesTheJavacOfTheRunningJdk() {
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        assumeTrue(
                Files.isRegularFile(bin.resolve("javac")) || Files.isRegularFile(bin.resolve("javac.exe")),
                "needs a JDK, not a JRE");
        Path executable = Path.of(AbstractCompilerMojo.defaultExecutable());
        assertTrue(executable.isAbsolute(), "expected an absolute path, got " + executable);
        assertEquals(bin, executable.getParent());
    }

    /**
     * A path with a space, such as {@code C:\\Program Files\\...}, stays one element in the debug script.
     */
    @Test
    void quotesPathsWithSpacesInTheDebugScript() {
        assertEquals(
                "\"C:\\Program Files\\Java\\bin\\javac.exe\"",
                ForkedTool.quote("C:\\Program Files\\Java\\bin\\javac.exe"));
        assertEquals("-d", ForkedTool.quote("-d"));
    }
}
