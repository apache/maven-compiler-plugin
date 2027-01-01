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
import java.lang.constant.ClassDesc;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.maven.plugin.compiler.SourceFile;

/**
 * Parses bytecodes for building a dependency graph.
 * This class is used before to write the cache file.
 * This is the converse of {@link DependencyGraphResolver}.
 */
final class DependencyGraphBuilder {
    /**
     * Mapping from classes to source files where each class is defined.
     * Values are either {@link SourceFile} or {@code SourceFile[]}.
     * The latter may happen when the same class is defined for many Java releases.
     */
    private final Map<ClassDesc, Object> classesToSources;

    /**
     * The byte codes parser. The implementation depends on the Java version:
     * on JDK 24+, it uses {@code java.lang.classfile} API.
     */
    private final BytecodeAnalyzer analyzer;

    /**
     * The source file for which the outputs are analyzed.
     * This is updated during iteration over each source file.
     */
    private SourceFile current;

    /**
     * Dependencies of {@linkplain #current} source file.
     * This set is recycled for each new {@code .class} file to parse.
     */
    private final Set<SourceFile> dependencyClassnames;

    /**
     * Whether a modification of the {@linkplain #current} source file requires the recompilation of all files.
     *
     * @see CachedSourceInfo#rebuildAllIfModified
     */
    private boolean rebuildAllIfModified;

    /**
     * Creates a dependency graph builder. The {@link SourceFile#getOutputClasses() output classes}
     * must have been collected by {@link OutputFileRecorder} before this constructor is invoked.
     *
     * @param sourceFiles all source files in the order they will be saved in the cache file
     */
    DependencyGraphBuilder(final List<SourceFile> sourceFiles) throws IOException {
        final int count = sourceFiles.size();
        classesToSources = new HashMap<>(2 * count); // Take a larger size because of inner classes.
        for (int i = 0; i < count; i++) {
            final SourceFile source = sourceFiles.get(i);
            source.indexInCacheFile = i;
            for (final ClassDesc output : source.getOutputClasses()) {
                classesToSources.merge(output, source, (oldSource, newSource) -> {
                    if (oldSource instanceof SourceFile) {
                        return new SourceFile[] {(SourceFile) oldSource, (SourceFile) newSource};
                    } else {
                        SourceFile[] array = (SourceFile[]) oldSource;
                        final int n = array.length;
                        array = Arrays.copyOf(array, n + 1);
                        array[n] = (SourceFile) newSource;
                        return array;
                    }
                });
            }
        }
        dependencyClassnames = new LinkedHashSet<>();
        analyzer = new BytecodeAnalyzer(this);
    }

    /**
     * Returns the dependencies of the given source.
     *
     * @param source the source file for which to collect dependencies
     * @return dependencies of the given source file
     * @throws IOException if an error occurred while reading an output file
     */
    SourceFile[] dependencies(final SourceFile source) throws IOException {
        current = source;
        rebuildAllIfModified = false;
        try {
            for (Path outputFile : source.getOutputFiles()) {
                analyzer.analyze(outputFile);
            }
            return dependencyClassnames.toArray(SourceFile[]::new);
        } finally {
            current = null;
            dependencyClassnames.clear();
        }
    }

    /**
     * Returns whether a modification of the source given in the last call to {@link #dependencies(SourceFile)}
     * requires the recompilation of all files.
     *
     * @return whether the usages of the last source cannot all be found by bytecode analysis
     */
    boolean rebuildAllIfModified() {
        return rebuildAllIfModified;
    }

    /**
     * Declares that the usages of the {@linkplain #current} source cannot all be found by bytecode analysis.
     * This is a callback invoked by {@link BytecodeAnalyzer}.
     */
    void setRebuildAllIfModified() {
        rebuildAllIfModified = true;
    }

    /**
     * Records the analysis result for a single {@code ".class"} file.
     * This is a callback invoked by {@link BytecodeAnalyzer}.
     *
     * @param dependencies  all dependencies found in the constant pool
     */
    void addClassAnalysis(final ClassDesc[] dependencies) {
        for (ClassDesc dependency : dependencies) {
            ClassDesc component;
            while ((component = dependency.componentType()) != null) {
                dependency = component;
            }
            final Object sources = classesToSources.get(dependency);
            if (sources != null) {
                if (sources instanceof SourceFile) {
                    dependencyClassnames.add((SourceFile) sources);
                } else {
                    dependencyClassnames.addAll(Arrays.asList((SourceFile[]) sources));
                }
            }
        }
    }

    /**
     * Removes a class (but not its path) which has been identified as anonymous.
     *
     * @param classname fully qualified name of the anonymous class to remove
     */
    void removeAnonymousClass(ClassDesc className) {
        current.removeAnonymousClass(className);
    }
}
