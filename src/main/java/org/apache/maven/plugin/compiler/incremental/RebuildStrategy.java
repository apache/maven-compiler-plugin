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

import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

import org.apache.maven.api.plugin.MojoException;
import org.apache.maven.plugin.compiler.AbstractCompilerMojo;

/**
 * Elements to take in consideration when deciding whether to recompile a file.
 *
 * @see AbstractCompilerMojo#rebuildStrategy
 */
public enum RebuildStrategy {
    /**
     * Recompile all source files if the compiler options changed.
     * Changes are detected on a <i>best-effort</i> basis only.
     */
    OPTIONS(Set.of(), true),

    /**
     * Recompile all source files if at least one dependency (JAR file or directory) changed since the last build.
     * This check is based on the paths, sizes and last modification times of the dependencies.
     * When compiling tests, the main classes are included in the dependencies.
     *
     * <p>On Java 24 or later, a change in a directory of class files is ignored if the API of those classes
     * did not change, for example when only method bodies or private members changed. This comparison is not
     * done if an annotation processor or a compiler plugin may be present. JAR files are not compared that way.</p>
     *
     * <p><b>Implementation note:</b>
     * the checks use information about the previous build saved in {@code target/…/*.cache} files.
     * Deleting those files cause a recompilation of all sources.</p>
     */
    DEPENDENCIES(Set.of(), true),

    /**
     * Recompile source files modified since the last build, or using a modified source file.
     * This check is based on the last modification times of source files,
     * not on the existence or modification times of the {@code *.class} files.
     *
     * <p>It is usually not needed to specify both {@code SOURCES} and {@link #CLASSES}.
     * But doing so is not forbidden.</p>
     *
     * <p><b>Implementation note:</b>
     * the checks use information about the previous build saved in {@code target/…/*.cache} files.
     * Deleting those files cause a recompilation of all sources.</p>
     */
    SOURCES(Set.of(), true),

    /**
     * Recompile source files ({@code *.java}) associated to no output file ({@code *.class})
     * or associated to an output file older than the source. This algorithm does not check
     * if a source file has been removed, potentially leaving non-recompiled classes with
     * references to classes that no longer exist. It also does not check for unmodified
     * source files to be recompiled transitively, because they depend on modified classes.
     *
     * <p>It is usually not needed to specify both {@link #SOURCES} and {@code CLASSES}.
     * But doing so is not forbidden.</p>
     *
     * <p><b>Implementation note:</b>
     * this check does not use or generate any {@code *.cache} file.</p>
     */
    CLASSES(Set.of(), false),

    /**
     * Recompile modules and let the compiler decides which individual files to recompile.
     * The compiler plugin does not enumerate the source files to recompile (actually, it does not scan at all the
     * source directories). Instead, it only specifies the module to recompile using the {@code --module} option.
     * The Java compiler will scan the source directories itself and compile only those source files that are newer
     * than the corresponding files in the output directory.
     *
     * <p>This option is available only at the following conditions:</p>
     * <ul>
     *   <li>All sources of the project to compile are modules in the Java sense.</li>
     *   <li>{@link #SOURCES}, {@link #CLASSES}, {@link #REBUILD_ON_ADD} and {@link #REBUILD_ON_CHANGE}
     *       strategies are not used.</li>
     *   <li>There is no include/exclude filter.</li>
     * </ul>
     */
    MODULES(Set.of(SOURCES, CLASSES), false),

    /**
     * Modifier for recompiling all source files when the addition of a new file is detected.
     * This flag is effective only when used together with {@link #SOURCES} or {@link #CLASSES}.
     * When used with {@link #CLASSES}, it provides a way to detect class renaming
     * (this is not needed with {@link #SOURCES} for detecting renaming).
     */
    REBUILD_ON_ADD(Set.of(MODULES), false),

    /**
     * Modifier for recompiling all source files when the removal of a file is detected.
     * This flag is effective only when used together with {@link #SOURCES}
     * (this is not supported by {@link #CLASSES}).
     */
    REBUILD_ON_REMOVE(Set.of(MODULES, CLASSES), true),

    /**
     * Modifier for recompiling all source files when a change is detected in at least one source file.
     * This flag is effective only when used together with {@link #SOURCES} or {@link #CLASSES}.
     * It does not rebuild when a new source file is added without change in other files,
     * unless {@link #REBUILD_ON_ADD} is also specified.
     */
    REBUILD_ON_CHANGE(REBUILD_ON_ADD.excludes, true),

    /**
     * The compiler plugin unconditionally specifies all sources to the Java compiler.
     * This strategy is mutually exclusive with all other strategies.
     */
    NONE(
            Set.of(
                    OPTIONS,
                    DEPENDENCIES,
                    SOURCES,
                    CLASSES,
                    REBUILD_ON_ADD,
                    REBUILD_ON_REMOVE,
                    REBUILD_ON_CHANGE,
                    MODULES),
            false);

    /**
     * If this strategy is mutually exclusive with other strategies, the excluded strategies.
     */
    private final Set<RebuildStrategy> excludes;

    /**
     * Whether the strategy requires the use of the cache file.
     */
    final boolean useCache;

    /**
     * Creates a new enumeration value.
     *
     * @param excludes the strategies that are mutually exclusive with this strategy
     * @param useCache whether the strategy requires the use of the cache file
     */
    RebuildStrategy(Set<RebuildStrategy> excludes, boolean useCache) {
        this.excludes = excludes;
        this.useCache = useCache;
    }

    /**
     * Returns the name in lower-case, for producing error message.
     */
    @Override
    public String toString() {
        return name().toLowerCase(Locale.US);
    }

    /**
     * Parses a comma-separated list of strategies.
     *
     * @param values the plugin parameter to parse as a comma-separated list
     * @return the strategies which, when modified, should cause a partial or full rebuild
     * @throws MojoException if a value is not recognized, or if mutually exclusive values are specified
     */
    public static EnumSet<RebuildStrategy> parse(final String values) {
        var strategies = EnumSet.noneOf(RebuildStrategy.class);
        for (String value : values.split(",")) {
            value = value.trim();
            try {
                strategies.add(valueOf(value.toUpperCase(Locale.US).replace('-', '_')));
            } catch (IllegalArgumentException e) {
                var sb = new StringBuilder(256)
                        .append("Illegal incremental build setting: \"")
                        .append(value);
                String s = "\". Valid values are ";
                for (RebuildStrategy strategy : values()) {
                    sb.append(s).append(strategy);
                    s = ", ";
                }
                throw new IncrementalBuildException(sb.append('.').toString(), e);
            }
        }
        for (RebuildStrategy strategy : strategies) {
            for (RebuildStrategy exclude : strategy.excludes) {
                if (strategies.contains(exclude)) {
                    throw new IncrementalBuildException("Illegal incremental build setting: \"" + strategy + "\" and \""
                            + exclude + "\" are mutually exclusive.");
                }
            }
        }
        if (strategies.isEmpty()) {
            throw new IncrementalBuildException("Incremental build setting cannot be empty.");
        }
        return strategies;
    }
}
