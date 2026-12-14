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
package org.apache.maven.plugin.compiler.incremental;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Analyzes compiled {@code *.class} files to extract type references.
 *
 * This class is part of a multi-release JAR.
 * The root implementation (loaded on JDK &lt; 24) always returns {@code null}.
 * The {@code META-INF/versions/24/} override (loaded automatically by the JVM on JDK 24+)
 * provides the real implementation backed by the standard {@code java.lang.classfile} API.
 */
final class BytecodeAnalyzer {
    /**
     * Creates a new analyzer.
     *
     * @param builder the dependency graph builder which needs to parse bytecodes
     */
    BytecodeAnalyzer(DependencyGraphBuilder builder) {}

    /**
     * Returns whether bytecode analysis is supported.
     *
     * @return {@code false} for this release
     */
    static boolean isSupported() {
        return false;
    }

    /**
     * Analyzes the given class file bytes. The analysis result is saved by a
     * {@linkplain DependencyGraphBuilder#addClassAnalysis callback method}.
     *
     * @param file raw {@code .class} file to parse
     * @throws IOException if an error occurred while reading bytes from the file
     */
    void analyze(Path file) throws IOException {}
}
