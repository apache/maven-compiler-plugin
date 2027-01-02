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
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collection;

/**
 * State of a dependency at the time of a build, for detecting changes in the next build.
 *
 * @param type  identifier of the path type (class-path, module-path, <i>etc.</i>)
 * @param path  path to the JAR file or directory
 * @param stamp value computed from the size and modification time of the file, or of all files in the directory
 * @param api fingerprint of the API of the classes in the directory, or an empty string if not computed
 */
record DependencyState(String type, String path, long stamp, String api) {
    /**
     * Returns whether the compiler may discover and execute a service from this directory.
     * Such a service can call methods in any other dependency of the same compilation.
     */
    static boolean hasCompilerService(final Path root) {
        if (!Files.isDirectory(root)) {
            return false;
        }
        final Path services = root.resolve("META-INF").resolve("services");
        return Files.exists(services.resolve("javax.annotation.processing.Processor"))
                || Files.exists(services.resolve("com.sun.source.util.Plugin"));
    }

    /**
     * Returns this state with the given fingerprint.
     *
     * @param value fingerprint of the API, or an empty string if none
     * @return the state with the given fingerprint
     */
    DependencyState withApi(final String value) {
        return new DependencyState(type, path, stamp, value);
    }

    /**
     * Returns whether the compilation of classes using this dependency would produce the same result
     * as with the given previous state. This is the case if the files did not change,
     * or if they changed but their API did not.
     *
     * @param previous the state of the dependency during the previous build
     * @return whether there is no need to recompile because of this dependency
     */
    boolean isCompatibleWith(final DependencyState previous) {
        return type.equals(previous.type)
                && path.equals(previous.path)
                && (stamp == previous.stamp || (!api.isEmpty() && api.equals(previous.api)));
    }

    /**
     * Computes the current state of the given dependency.
     * A dependency which does not exist is accepted, because the compiler ignores it.
     * For example, there is no directory of main classes when a project contains only tests.
     *
     * @param type identifier of the path type
     * @param root path to the JAR file or directory
     * @param ignored sub-directory to ignore, or {@code null} if none
     * @param fileExtensions extensions of the files to check (usually "jar" and "class")
     * @return current state of the dependency
     * @throws IOException if an error occurred while reading file attributes
     */
    static DependencyState of(
            final String type, final Path root, final Path ignored, final Collection<String> fileExtensions)
            throws IOException {
        final long[] stamp = new long[1];
        if (Files.isDirectory(root)) {
            final Path directory = root.toRealPath(); // Because `walkFileTree` does not follow symbolic links.
            final Path skip = (ignored == null) ? null : directory.resolve(root.relativize(ignored));
            Files.walkFileTree(directory, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attributes) {
                    return path.equals(skip) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    // Use a sum because the iteration order of files in a directory is unspecified.
                    stamp[0] += stamp(file, directory.relativize(file).toString(), fileExtensions);
                    return FileVisitResult.CONTINUE;
                }
            });
        } else {
            stamp[0] = stamp(root, "", fileExtensions);
        }
        return new DependencyState(type, root.toString(), stamp[0], "");
    }

    /**
     * Computes a value which changes when the given file is modified.
     *
     * @param file the file to check
     * @param name name to include in the computation
     * @param fileExtensions extensions of the files to check
     * @return value computed from the file attributes, or 0 if the file does not exist or shall be ignored
     * @throws IOException if an error occurred while reading file attributes
     */
    private static long stamp(final Path file, final String name, final Collection<String> fileExtensions)
            throws IOException {
        final String filename = file.getFileName().toString();
        final int s = filename.lastIndexOf('.');
        if (s < 0 || !fileExtensions.contains(filename.substring(s + 1)) || !Files.isRegularFile(file)) {
            return 0;
        }
        final BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
        long hash = mix(name.hashCode()) + attributes.size();
        hash = mix(hash) + attributes.lastModifiedTime().toMillis();
        return mix(hash);
    }

    /**
     * Distributes the bits of the given value, so that similar values do not cancel each other when added.
     * This is the finalizer of the SplitMix64 algorithm.
     */
    private static long mix(long value) {
        value = (value ^ (value >>> 30)) * 0xBF58476D1CE4E5B9L;
        value = (value ^ (value >>> 27)) * 0x94D049BB133111EBL;
        return value ^ (value >>> 31);
    }
}
