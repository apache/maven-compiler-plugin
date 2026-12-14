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

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;

import org.apache.maven.plugin.compiler.SourceFile;

/**
 * Recreates dependency graph as references between {@link SourceFile} instances.
 * This class is used after the cache file has been read.
 * This is the converse of {@link DependencyGraphBuilder}.
 */
final class DependencyGraphResolver {
    /**
     * An empty array of integers used when a source has no dependency.
     */
    private static final int[] NO_DEPENDENCY = new int[0];

    /**
     * Source files at the same indexes as the {@link CachedSourceInfo} entries.
     */
    private final SourceFile[] sourcesByIndex;

    /**
     * Dependencies of each source files as indexes in the {@link #sourcesByIndex} array.
     * May contain empty arrays but no {@code null} element.
     */
    private final int[][] dependencyIndexes;

    /**
     * Creates a new resolver of dependency graph.
     *
     * @param previousBuild the result of loading the cache file.
     */
    DependencyGraphResolver(final Map<Path, CachedSourceInfo> previousBuild) {
        sourcesByIndex = new SourceFile[previousBuild.size()];
        dependencyIndexes = new int[sourcesByIndex.length][];
        Arrays.fill(dependencyIndexes, NO_DEPENDENCY);
    }

    /**
     * Associates a {@code CachedSourceInfo} from the cache to the {@code SourceFile} of the current build.
     *
     * @param previous information about a source file from the cache (coming from the previous build)
     * @param current information about a source file in the current build
     */
    void associate(final CachedSourceInfo previous, final SourceFile current) {
        current.indexInCacheFile = previous.indexInCacheFile;
        sourcesByIndex[previous.indexInCacheFile] = current;
        if (previous.dependencies != null) {
            dependencyIndexes[previous.indexInCacheFile] = previous.dependencies;
        }
    }

    /**
     * For each modified {@code SourceFile}, cascade the {@code isNewOrModified} flag to dependents.
     */
    void propagateModificationFlags() {
        final int[][] indexes = dependencyIndexes.clone();
        for (final SourceFile source : sourcesByIndex) {
            if (source != null) {
                isModifiedTransitive(source);
            }
        }
        // For cyclic references leftover by above recursive algorithm.
        boolean changed;
        do {
            changed = false;
            for (int i = 0; i < sourcesByIndex.length; i++) {
                final SourceFile source = sourcesByIndex[i];
                if (source != null && !source.isNewOrModified) {
                    for (int index : indexes[i]) {
                        final SourceFile dependency = sourcesByIndex[index];
                        if (dependency == null || dependency.isNewOrModified) {
                            source.isNewOrModified = true;
                            changed = true;
                            break;
                        }
                    }
                }
            }
        } while (changed);
    }

    /**
     * Returns {@code true} if the given source, or one of its dependencies, is new or modified.
     * This method follows dependencies recursively, visiting each node at most once to avoid
     * infinite recursion on cycles. Any remaining undetected cycles are handled by the iterative
     * phase in {@link #propagateModificationFlags()}.
     *
     * @param source the source for which to check the modification status transitively
     * @return whether the given source or one of its dependencies is new or modified.
     */
    private boolean isModifiedTransitive(final SourceFile source) {
        if (source.isNewOrModified) {
            return true;
        }
        final int indexInCacheFile = source.indexInCacheFile;
        final int[] dependencies = dependencyIndexes[indexInCacheFile];
        dependencyIndexes[indexInCacheFile] = NO_DEPENDENCY; // For avoiding recursion on already visited items.
        for (int index : dependencies) {
            final SourceFile dependency = sourcesByIndex[index];
            if (dependency == null || isModifiedTransitive(dependency)) {
                source.isNewOrModified = true;
                return true;
            }
        }
        return false;
    }
}
