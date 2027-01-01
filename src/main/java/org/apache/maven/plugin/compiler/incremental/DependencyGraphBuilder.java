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

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.constant.ClassDesc;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;

import org.apache.maven.plugin.compiler.SourceFile;

/**
 * Parses bytecodes for building a dependency graph.
 * This class is used before to write the cache file.
 * This is the converse of {@link DependencyGraphResolver}.
 */
final class DependencyGraphBuilder {
    /**
     * The value of {@link #constantsHash()} for a source which declares no constant, no annotation type and no class with a parent.
     */
    static final byte[] NO_CONSTANTS = new byte[0];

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
     * Descriptions of the classes, constants and annotation types declared by the {@linkplain #current} source file.
     * Sorted for making the hash code independent of the order in which the compiler wrote the classes.
     *
     * @see #constantsHash()
     */
    private final SortedSet<String> declarations;

    /**
     * Whether {@link #declarations} contains at least one constant, annotation type or class that may inherit constants.
     */
    private boolean hasConstants;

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
        declarations = new TreeSet<>();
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
        hasConstants = false;
        declarations.clear();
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
     * Returns a hash of the constants (including the parents from which they may be inherited)
     * and annotation types declared by the source given
     * in the last call to {@link #dependencies(SourceFile)}. The usages of those elements
     * cannot all be found by bytecode analysis.
     *
     * @return hash of the constants and annotation types, or {@link #NO_CONSTANTS} if none
     * @throws IOException if an error occurred while computing the hash
     */
    byte[] constantsHash() throws IOException {
        if (!hasConstants) {
            return NO_CONSTANTS;
        }
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e); // Should never happen, because all Java platforms must support SHA-256.
        }
        try (var out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
            for (String declaration : declarations) {
                out.writeInt(declaration.length());
                out.writeChars(declaration); // Lossless, contrarily to UTF-8 which replaces unpaired surrogates.
            }
        }
        return digest.digest();
    }

    /**
     * Records the description of a class, constant or annotation type declared by the {@linkplain #current} source.
     * This is a callback invoked by {@link BytecodeAnalyzer}.
     *
     * @param declaration description which changes if the usages need to be recompiled
     * @param isConstant  {@code true} for a constant, an annotation type or a class that may inherit constants
     */
    void addDeclaration(final String declaration, final boolean isConstant) {
        declarations.add(declaration);
        hasConstants |= isConstant;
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
