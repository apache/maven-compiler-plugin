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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.stream.Stream;

/**
 * A single source file, associated with the root directory from which it belong.
 * This class contains also the output file, because this information is needed
 * for determining whether a source file need to be recompiled.
 *
 * @author Martin Desruisseaux
 */
@SuppressWarnings("checkstyle:VisibilityModifier")
public final class SourceFile {
    /**
     * File suffix of Java source code.
     */
    public static final String JAVA_FILE_SUFFIX = ".java";

    /**
     * File suffix of Java compiled classes.
     */
    public static final String CLASS_FILE_SUFFIX = ".class";

    /**
     * The root directory which was walked for obtaining this file.
     */
    public final SourceDirectory directory;

    /**
     * The source file found by walking under the directory.
     * This path is already resolved relative to {@link SourceDirectory#root}.
     */
    public final Path file;

    /**
     * The time this file object was last modified, in milliseconds since January 1, 1970.
     */
    public final long lastModified;

    /**
     * Whether this source file is empty.
     *
     * @see #isEmptyOrIgnorable()
     */
    private final boolean isEmpty;

    /**
     * Whether this source has been flagged as new or modified since the last build.
     * This flag is read and written by {@link org.apache.maven.plugin.compiler.incremental.IncrementalBuild}.
     * It controls whether to recompile this source file and can be set to {@code true} even if this file was
     * not modified directly. For example, the modification may be in a dependency.
     */
    public boolean isNewOrModified;

    /**
     * Whether to ignore this file for incremental build calculation.
     * This flag is set to {@code true} if this file matches a filter
     * specified by {@link AbstractCompilerMojo#getIncrementalExcludes()}.
     *
     * <p>Note that a value of {@code true} should not prevent the {@link #isNewOrModified} flag to be
     * set to {@code true} if a modification is detected, because we want this file to be included in
     * compilation unit if a compilation is decided for another reason than a change of this file.</p>
     *
     * @see AbstractCompilerMojo#getIncrementalExcludes()
     */
    public final boolean ignoreModification;

    /**
     * The paths of the {@code .class} files, or {@code null} if not yet known.
     * When the information become known, the array length is usually 1.
     * Longer arrays may happen if the class contains inner classes.
     *
     * @see #getOutputFiles()
     */
    private Path[] outputFiles;

    /**
     * {@code true} if the output files were explicitly specified during the current build.
     * If {@code false}, the output files, if non-null, were determined by heuristic rules
     * or were {@linkplain #setPreviousOutputFiles copied from the previous build}.
     * In the latter cases, the first call to {@link #addOutputFile(Path)} discards those files.
     *
     * @see #getOutputFiles()
     * @see #addOutputFile(Path)
     */
    private boolean explicitOutputFiles;

    /**
     * Creates a new source file.
     *
     * @param directory the root directory where the file come from
     * @param file a source file found by walking under the directory
     * @param attrs the source file attributes
     * @param ignoreModification whether to ignore this file for incremental build calculation
     */
    SourceFile(SourceDirectory directory, Path file, BasicFileAttributes attrs, boolean ignoreModification) {
        this.directory = directory;
        this.file = file;
        this.lastModified = attrs.lastModifiedTime().toMillis();
        this.isEmpty = attrs.size() == 0;
        this.ignoreModification = ignoreModification;
        directory.visit(file);
    }

    /**
     * {@return whether the source is a {@code *.java} file and the outputs are {@code *.class} files}
     */
    private boolean isJava() {
        return JAVA_FILE_SUFFIX.equals(directory.fileKind.extension)
                && CLASS_FILE_SUFFIX.equals(directory.outputFileKind.extension);
    }

    /**
     * Infers the path to the output file for a Java source file using heuristic rules.
     * If the extension of the file {@code ".java"}, then it is replaced by {@code ".class"}.
     * Then, the path is relocated in the output directory.
     *
     * <p>This method should be used only as a fallback when this information was not provided by the compiler
     * or was not found by scanning the {@code *.class} files in the output directory.</p>
     *
     * @param sourceDirectory root directory of the source file
     * @param outputDirectory output directory of the compiled file
     * @param file path to the source file
     * @return path to the target file
     */
    public static Path toJavaOutputFile(Path sourceDirectory, Path outputDirectory, Path file) {
        return toOutputFile(sourceDirectory, outputDirectory, file, JAVA_FILE_SUFFIX, CLASS_FILE_SUFFIX);
    }

    /**
     * {@return whether the output file is the same as the one that we would infer from heuristic rules}
     * The heuristic rules are implemented in {@link #toJavaOutputFile(Path, Path, Path)}.
     * This is used for omitting redundant information when writing the cache for incremental build.
     */
    public boolean hasSimpleJavaOutputFile() {
        if (isJava()) {
            if (outputFiles == null) {
                return true;
            }
            if (outputFiles.length == 1) {
                Path output = directory.getOutputDirectory().resolve(outputFiles[0]);
                return output.equals(getStandardOutputFile());
            }
        }
        return false;
    }

    /**
     * {@return the output file expected when a Java source is compiled in the most common way}
     * The output file has the same name as the source file except for its extension.
     * This rule is enforced for Java public classes, but is not necessarily true for
     * package-private classes or when there are inner classes.
     */
    private Path getStandardOutputFile() {
        return toOutputFile(
                directory.root,
                directory.getOutputDirectory(),
                file,
                directory.fileKind.extension,
                directory.outputFileKind.extension);
    }

    /**
     * {@return whether changes in this source file should not cause a recompilation}
     * A source file is ignorable if its modification is explicitly ignored,
     * or if the source file is empty and no corresponding output file exists.
     */
    boolean isEmptyOrIgnorable() {
        return ignoreModification || (isEmpty && outputFilesNotExist());
    }

    /**
     * {@return {@code true} if no output file exists}
     * Returns {@code false} if at least one file exists or in case of doubt.
     */
    public boolean outputFilesNotExist() {
        if (outputFiles == null) {
            return Files.notExists(getStandardOutputFile());
        }
        for (Path output : outputFiles) {
            if (!Files.notExists(output)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns the files resulting from the compilation of this source file. If the output files have been
     * {@linkplain javax.tools.StandardJavaFileManager#getJavaFileForOutput obtained from the compiler} or
     * if they were explicitly declared by calls to {@link #addOutputFile(Path)}, they are returned as-is.
     * Otherwise, output files are inferred using heuristic rules.
     *
     * @return paths to the output files, potentially as a direct reference to the internal array — do not modify
     * @throws IOException if it was necessary to scan the output directory and that operation failed
     */
    @SuppressWarnings("ReturnOfCollectionOrArrayField")
    public Path[] getOutputFiles() throws IOException {
        if (outputFiles == null) {
            // Heuristic rules, used only if we could not get this information from the compiler.
            final Path output = getStandardOutputFile();
            if (isJava()) {
                final String filename = output.getFileName().toString();
                if (filename.endsWith(CLASS_FILE_SUFFIX)) {
                    final Path parent = output.getParent();
                    if (Files.isDirectory(parent)) {
                        Path[] files;
                        final String prefix = filename.substring(0, filename.length() - CLASS_FILE_SUFFIX.length());
                        try (Stream<Path> stream = Files.walk(parent, 1)) {
                            files = stream.filter((f) -> {
                                        String name = f.getFileName().toString();
                                        return name.startsWith(prefix)
                                                && name.endsWith(CLASS_FILE_SUFFIX)
                                                && (name.equals(filename) || name.charAt(prefix.length()) == '$');
                                    })
                                    .toArray(Path[]::new);
                        }
                        // Verify that the main file is present in the array.
                        final int n = files.length;
                        if (n != 0) {
                            for (Path found : files) {
                                if (output.equals(found)) {
                                    return files;
                                }
                            }
                            files = Arrays.copyOf(files, n + 1);
                            files[n] = output;
                            outputFiles = files;
                            return files;
                        }
                    }
                }
            }
            outputFiles = new Path[] {output};
        }
        return outputFiles;
    }

    /**
     * Declares an output file for this source file. This method is invoked when the output file become known,
     * either because the compiler provided this information or because a {@code .class} files has been scanned
     * after compilation. This method can be invoked many times for the same source, for each inner class inside
     * a main class. The order in which output files are declared is not significant: when the information comes
     * from the compiler, nested classes may be declared before their enclosing class. Duplicated values are ignored.
     *
     * @param output an output file of this source
     */
    public void addOutputFile(final Path output) {
        if (explicitOutputFiles) {
            Path[] files = outputFiles;
            final int n = files.length;
            for (int i = n; --i >= 0; ) {
                if (output.equals(files[i])) { // Inefficient O(N²) algorithm, but should be okay for short arrays.
                    return;
                }
            }
            files = Arrays.copyOf(files, n + 1);
            files[n] = output;
            outputFiles = files;
        } else {
            outputFiles = new Path[] {output}; // May replace heuristic rules.
            explicitOutputFiles = true;
        }
    }

    /**
     * Declares the output files that were generated for this source file during the previous build.
     * Those files are used, for example, for checking whether the output files still exist.
     * If this source file is recompiled, any call to {@link #addOutputFile(Path)} (before of after)
     * discards the files specified to this method. This is for making sure that the files of removed
     * classes (e.g., removed inner classes) are not kept.
     *
     * @param files the output files of the previous build, or {@code null} if unspecified
     */
    public void setPreviousOutputFiles(final Path[] files) {
        if (files != null && !explicitOutputFiles) {
            outputFiles = files.clone();
        }
    }

    /**
     * Infers the path to the output file using heuristic rules.
     * If the extension of the file is the one of {@linkplain SourceDirectory#fileKind source file kind}
     * (usually {@code ".java"}), then it is replaced by the extension specified in {@code outputFileKind}.
     * Otherwise the extension is left unmodified. Then, the path is relocated in the output directory.
     *
     * @param sourceDirectory root directory of the source file
     * @param outputDirectory output directory of the compiled file
     * @param file path to the source file
     * @param extension expected extension of the source file, leading dot included
     * @param outext extension of the output file, leading dot included
     * @return path to the target file
     *
     * @see #getStandardOutputFile()
     */
    private static Path toOutputFile(
            final Path sourceDirectory,
            final Path outputDirectory,
            final Path file,
            final String extension,
            final String outext) {
        Path output = sourceDirectory.relativize(file);
        String filename = file.getFileName().toString();
        if (filename.endsWith(extension)) {
            filename = filename.substring(0, filename.length() - extension.length());
            filename = filename.concat(outext);
            output = output.resolveSibling(filename);
        }
        return outputDirectory.resolve(output);
    }

    /**
     * Compares the given object with this source file for equality.
     * This method compares only the file path. Metadata such as last modification time are ignored.
     *
     * @param obj the object to compare
     * @return whether the two objects have the same path and attributes
     */
    @Override
    public boolean equals(Object obj) {
        if (obj instanceof SourceFile other) {
            return file.equals(other.file) && directory.equals(other.directory);
        }
        return false;
    }

    /**
     * {@return a hash code value for this file}
     */
    @Override
    public int hashCode() {
        return directory.hashCode() + 7 * file.hashCode();
    }

    /**
     * {@return a string representation of this source file for debugging purposes}
     * This string representation is shown in Maven output if debug logs are enabled.
     */
    @Override
    public String toString() {
        return file.toString();
    }
}
