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

import org.apache.maven.api.Toolchain;
import org.apache.maven.api.plugin.Log;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Tests how the compiler executable is taken from a selected toolchain.
 */
class ToolchainExecutableTest {
    @Test
    void usesTheToolOfTheToolchain() {
        Toolchain tc = mock(Toolchain.class);
        when(tc.findTool("javac")).thenReturn("/jdk-11/bin/javac");
        Log log = mock(Log.class);

        assertEquals("/jdk-11/bin/javac", ToolchainExecutable.find(tc, "javac", log));
        verify(log, never()).warn(any(CharSequence.class));
    }

    /**
     * A toolchain without the tool, such as one that points at a JRE, must not be ignored silently:
     * the compilation would use another JDK than the toolchain names.
     */
    @Test
    void warnsWhenTheToolchainHasNoCompiler() {
        Toolchain tc = mock(Toolchain.class);
        when(tc.toString()).thenReturn("JDK[/jre-11]");
        Log log = mock(Log.class);

        assertNull(ToolchainExecutable.find(tc, "javac", log));
        verify(log)
                .warn(argThat(
                        (CharSequence m) -> m.toString().contains("Toolchain JDK[/jre-11] has no 'javac' executable")));
    }

    /**
     * Other compilers are not tools of a JDK toolchain, so their absence is not worth a warning.
     */
    @Test
    void doesNotWarnForOtherCompilers() {
        Toolchain tc = mock(Toolchain.class);
        Log log = mock(Log.class);

        assertNull(ToolchainExecutable.find(tc, "eclipse", log));
        verifyNoInteractions(log);
    }
}
