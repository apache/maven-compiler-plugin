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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.maven.plugin.compiler.SourceFile;

/**
 * Searches for simple class names in source files and in the class files generated from them.
 * The source file is needed because the usage of a constant leaves no trace in the class file.
 * The class file is needed because a source file can use a class without naming it,
 * for example by invoking a method on the value returned by another method.
 *
 * <p>The names are searched in the raw content of the files. A name found in a comment, for example,
 * is harmless as it can only cause the compilation of more files than needed.</p>
 */
final class ClassNameFinder {
    /**
     * The pattern to search, or {@code null} if all files shall be considered as using the classes.
     * It is the case if a name has non-ASCII characters, because their encoding in the source files is not known.
     */
    private final Pattern pattern;

    /**
     * Creates a new finder for the given names.
     *
     * @param classNames simple names of the classes to search
     */
    ClassNameFinder(final Collection<String> classNames) {
        if (classNames.stream()
                .allMatch((name) -> StandardCharsets.US_ASCII.newEncoder().canEncode(name))) {
            // In a class file, the name can also be preceded by the `L` of a descriptor.
            pattern = Pattern.compile(classNames.stream()
                    .map(Pattern::quote)
                    .collect(Collectors.joining("|", "(?<![A-KM-Za-z0-9_])(?:", ")(?![A-Za-z0-9_])")));
        } else {
            pattern = null;
        }
    }

    /**
     * Returns whether the given source file, or a class file generated from it, contains one of the names.
     *
     * @param source the source file to verify
     * @return whether the given source may use one of the classes
     * @throws IOException if an error occurred while reading a file
     */
    boolean isUsedBy(final SourceFile source) throws IOException {
        if (pattern == null || isFoundIn(source.file)) {
            return true;
        }
        for (Path output : source.getOutputFiles()) {
            if (Files.exists(output) && isFoundIn(output)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns whether the content of the given file contains one of the names.
     */
    private boolean isFoundIn(final Path file) throws IOException {
        return pattern.matcher(Files.readString(file, StandardCharsets.ISO_8859_1))
                .find();
    }
}
