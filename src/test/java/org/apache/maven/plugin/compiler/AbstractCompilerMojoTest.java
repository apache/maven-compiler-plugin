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
import java.util.Optional;

import org.apache.maven.api.Session;
import org.apache.maven.api.Toolchain;
import org.apache.maven.api.plugin.Log;
import org.apache.maven.api.services.ToolchainManager;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tests the compiler executable that a forked compilation uses by default.
 * Also tests how the compiler executable is taken from a selected toolchain.
 */
class AbstractCompilerMojoTest {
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

    /**
     * Creates a mojo which uses the given toolchain. Methods are the real ones, except abstract methods.
     *
     * @param tc the toolchain selected for the build
     * @return a mojo for testing the selection of the compiler
     */
    private static AbstractCompilerMojo newMojo(final Toolchain tc) {
        AbstractCompilerMojo mojo = mock(AbstractCompilerMojo.class, Mockito.CALLS_REAL_METHODS);
        mojo.logger = mock(Log.class);
        mojo.session = mock(Session.class);
        mojo.toolchainManager = mock(ToolchainManager.class);
        when(mojo.toolchainManager.getToolchainFromBuildContext(mojo.session, "jdk"))
                .thenReturn(Optional.of(tc));
        return mojo;
    }

    /**
     * The executable can report a newer version than the enumeration in the running JVM.
     * Older javac releases and launcher messages on stderr are also supported.
     */
    @Test
    void parsesForkedCompilerVersions() {
        assertEquals(8, ForkedTool.parseFeatureVersion("javac 1.8.0_472"));
        assertEquals(17, ForkedTool.parseFeatureVersion("javac 17.0.21.1"));
        assertEquals(29, ForkedTool.parseFeatureVersion("Picked up JAVA_TOOL_OPTIONS: -Xmx128m\njavac 29-ea\r\n"));
        assertEquals(0, ForkedTool.parseFeatureVersion("Eclipse Compiler for Java 3.42"));
        assertEquals(0, ForkedTool.parseFeatureVersion("javac 12345678901234567890"));
    }

    /**
     * The version is obtained by invoking the compiler selected by the toolchain.
     */
    @Test
    void readsVersionOfToolchainCompiler() {
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        assumeTrue(
                Files.isRegularFile(bin.resolve("javac")) || Files.isRegularFile(bin.resolve("javac.exe")),
                "needs a JDK, not a JRE");
        Toolchain tc = mock(Toolchain.class);
        when(tc.findTool("javac")).thenReturn(AbstractCompilerMojo.defaultExecutable());
        AbstractCompilerMojo mojo = newMojo(tc);
        ForkedCompiler compiler = assertInstanceOf(ForkedCompiler.class, mojo.compiler());
        assertEquals(Runtime.version().feature(), compiler.getFeatureVersion());
    }

    /**
     * The compiler executable of the toolchain must be forked.
     */
    @Test
    void usesTheToolOfTheToolchain() {
        Toolchain tc = mock(Toolchain.class);
        when(tc.findTool("javac")).thenReturn("/jdk-11/bin/javac");
        AbstractCompilerMojo mojo = newMojo(tc);
        assertInstanceOf(ForkedCompiler.class, mojo.compiler());
        assertTrue(mojo.fork);
        assertEquals("/jdk-11/bin/javac", mojo.executable);
        verify(mojo.logger, never()).warn(any(CharSequence.class));
    }

    /**
     * A toolchain without the tool, such as one that points at a JRE, must not be ignored silently:
     * the compilation would use another JDK than the toolchain names.
     */
    @Test
    void warnsWhenTheToolchainHasNoCompiler() {
        Toolchain tc = mock(Toolchain.class);
        when(tc.toString()).thenReturn("JDK[/jre-11]");
        AbstractCompilerMojo mojo = newMojo(tc);
        assertInstanceOf(ForkedCompiler.class, mojo.compiler());
        assertEquals(AbstractCompilerMojo.defaultExecutable(), mojo.executable);
        verify(mojo.logger)
                .warn(argThat(
                        (CharSequence m) -> m.toString().contains("Toolchain JDK[/jre-11] has no 'javac' executable")));
    }

    /**
     * Other compilers are not tools of a JDK toolchain, so their absence is not worth a warning.
     */
    @Test
    void doesNotWarnForOtherCompilers() {
        Toolchain tc = mock(Toolchain.class);
        AbstractCompilerMojo mojo = newMojo(tc);
        mojo.compilerId = "eclipse";
        assertInstanceOf(ForkedCompiler.class, mojo.compiler());
        verify(mojo.logger, never()).warn(any(CharSequence.class));
    }
}
