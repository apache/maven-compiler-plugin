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

import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.OptionChecker;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.maven.api.plugin.Log;
import org.apache.maven.plugin.compiler.incremental.IncrementalBuild;
import org.apache.maven.plugin.compiler.incremental.OutputFileRecorder;
import org.apache.maven.plugin.compiler.incremental.RebuildStrategy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the recording of output files provided by the compiler, and their use in the incremental build cache.
 * The test project contains source files where the class names do not match the source file names:
 *
 * <ul>
 *   <li>{@code Foo.java} declares {@code Foo}, a nested class, an anonymous class and the non-public {@code Bar}.</li>
 *   <li>{@code Other.java} declares only the non-public {@code NotOther} class.</li>
 *   <li>{@code Simple.java} declares only {@code Simple}, which is the case handled by heuristic rules.</li>
 * </ul>
 */
public class OutputFileRecorderTest implements OptionChecker {
    /**
     * Temporary directory containing the {@code src} and {@code classes} sub-directories.
     * Must be a real path. On MacOS, {@code /var} is a link to {@code /private/var} and
     * the former needs to be replaced by the latter.
     */
    @TempDir
    Path root;

    /**
     * Root directory of the source files.
     */
    private Path sourceDirectory;

    /**
     * Directory of the compiled files.
     */
    private Path outputDirectory;

    /**
     * Directory of the compiled files in the {@code p} package.
     */
    private Path outputPackage;

    /**
     * File where the incremental build stores information about the previous build.
     */
    private Path cacheFile;

    /**
     * Creates the source files of the test project.
     *
     * @throws IOException if an error occurred while writing the source files
     */
    @BeforeEach
    void createSources() throws IOException {
        root = root.toRealPath(); // See "Symbolic links" comment in `OutputFileRecorder`.
        sourceDirectory = root.resolve("src");
        outputDirectory = root.resolve("classes");
        outputPackage = outputDirectory.resolve("p");
        cacheFile = root.resolve("status").resolve("sources.cache");
        Path pkg = Files.createDirectories(sourceDirectory.resolve("p"));
        Files.createDirectories(outputDirectory);
        Files.writeString(pkg.resolve("Foo.java"), """
                package p;
                public class Foo {
                    class Inner {}
                    Runnable r = new Runnable() {
                        public void run() {}
                    };
                }
                class Bar {}
                """);
        Files.writeString(pkg.resolve("Other.java"), "package p; class NotOther {}");
        Files.writeString(pkg.resolve("Simple.java"), "package p; public class Simple {}");
    }

    /**
     * Not used by this test.
     */
    @Override
    public int isSupportedOption(String option) {
        return -1;
    }

    /**
     * Creates the source files from the files in the source directory.
     * New instances are created on each invocation for simulating a new Maven execution.
     */
    private List<SourceFile> walk() throws IOException {
        return walk(null);
    }

    /**
     * Creates the source files of the given module, or of a project without module if the name is null.
     */
    private List<SourceFile> walk(final String moduleName) throws IOException {
        final SourceDirectory directory = SourceDirectory.fromPluginConfiguration(
                        List.of(sourceDirectory.toString()), moduleName, null, outputDirectory)
                .get(0);
        final var files = new ArrayList<SourceFile>();
        try (var stream = Files.walk(sourceDirectory)) {
            for (Path file : stream.filter((f) -> f.toString().endsWith(".java"))
                    .sorted()
                    .toList()) {
                var attributes = Files.readAttributes(file, BasicFileAttributes.class);
                files.add(new SourceFile(directory, file, attributes, false));
            }
        }
        return files;
    }

    /**
     * Compiles the given source files using the recorder provided by the given incremental build helper.
     */
    private void compile(final List<SourceFile> sources) throws IOException {
        compile(sources, List.of());
    }

    /**
     * Compiles the given source files with the given options.
     */
    private void compile(final List<SourceFile> sources, final List<String> options) throws IOException {
        final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(null, null, null)) {
            fileManager.setLocationFromPaths(StandardLocation.CLASS_OUTPUT, List.of(outputDirectory));
            final Iterable<? extends JavaFileObject> units = fileManager.getJavaFileObjectsFromPaths(
                    sources.stream().map((s) -> s.file).toList());
            final OutputFileRecorder recorder = new OutputFileRecorder(fileManager, sources);
            final JavaCompiler.CompilationTask task = compiler.getTask(null, recorder, null, options, null, units);
            recorder.listen(task);
            assertTrue(task.call());
        }
    }

    /**
     * Executes a build in the same way as {@code ToolExecutor}: detect changes, compile, write the cache.
     *
     * @return the source files that were compiled, or an empty list if none
     */
    private List<SourceFile> build() throws IOException {
        final List<SourceFile> sources = walk();
        final var build = new IncrementalBuild(
                sources,
                true,
                cacheFile,
                0,
                new Options(this, Mockito.mock(Log.class)),
                EnumSet.of(RebuildStrategy.OPTIONS, RebuildStrategy.DEPENDENCIES, RebuildStrategy.SOURCES),
                false);

        List<SourceFile> toCompile = sources;
        if (build.inputFileTreeChanges() == null) {
            toCompile = build.getModifiedSources();
        }
        if (!toCompile.isEmpty()) {
            compile(toCompile);
        }
        build.writeCache();
        return toCompile;
    }

    /**
     * Returns the source file of the given name.
     */
    private static SourceFile find(final List<SourceFile> sources, final String filename) {
        for (SourceFile source : sources) {
            if (source.file.getFileName().toString().equals(filename)) {
                return source;
            }
        }
        throw new AssertionError(filename);
    }

    /**
     * Returns the filenames of the output files of the given source.
     */
    private static Set<String> outputFilenames(final SourceFile source) throws IOException {
        return source.getOutputFiles().stream()
                .map((f) -> f.getFileName().toString())
                .collect(Collectors.toSet());
    }

    /**
     * Sets the modification time of the given source file one minute in the future.
     */
    private void touch(final String filename) throws IOException {
        Path file = sourceDirectory.resolve("p").resolve(filename);
        Files.setLastModifiedTime(
                file, FileTime.fromMillis(Files.getLastModifiedTime(file).toMillis() + 60_000));
    }

    /**
     * Verifies that the output files are the ones declared by the compiler, including the classes
     * which do not have the same name as the source file and including nested classes.
     *
     * @throws IOException if an error occurred while compiling or writing the files
     */
    @Test
    public void testRecordFromCompiler() throws IOException {
        final List<SourceFile> sources = walk();
        compile(sources);

        SourceFile foo = find(sources, "Foo.java");
        SourceFile other = find(sources, "Other.java");
        SourceFile simple = find(sources, "Simple.java");
        assertEquals(Set.of("Foo.class", "Foo$Inner.class", "Foo$1.class", "Bar.class"), outputFilenames(foo));
        assertEquals(Set.of("NotOther.class"), outputFilenames(other));
        assertEquals(Set.of("Simple.class"), outputFilenames(simple));
        assertEquals(Set.of(outputPackage.resolve("NotOther.class")), other.getOutputFiles());

        assertFalse(foo.hasSimpleJavaOutputFile());
        assertFalse(other.hasSimpleJavaOutputFile());
        assertTrue(simple.hasSimpleJavaOutputFile());
        assertFalse(other.outputFilesNotExist());
    }

    /**
     * Verifies the output files of a module compiled with the {@code --release} option.
     * In this case, {@code javac} does not use the file manager for creating the class files.
     * The output files shall be correct also after a second compilation during the same build.
     *
     * @throws IOException if an error occurred while compiling or writing the files
     */
    @Test
    public void testRecordFromModuleWithRelease() throws IOException {
        Files.writeString(sourceDirectory.resolve("module-info.java"), "module m.b {}");
        final List<SourceFile> sources = walk("m.b");
        final Path module = outputDirectory.resolve("m.b");
        for (int i = 0; i < 2; i++) {
            compile(sources, List.of("--release", "17", "--module-source-path", "m.b=" + sourceDirectory));
            assertEquals(
                    Set.of(module.resolve("module-info.class")),
                    find(sources, "module-info.java").getOutputFiles());
            assertEquals(
                    Set.of("Foo.class", "Foo$Inner.class", "Foo$1.class", "Bar.class"),
                    outputFilenames(find(sources, "Foo.java")));
            for (SourceFile source : sources) {
                for (Path output : source.getOutputFiles()) {
                    assertTrue(Files.exists(output), output.toString());
                }
                source.markForRecompilation();
            }
        }
    }

    /**
     * Verifies that a source file whose output file does not follow the naming convention
     * is not recompiled when nothing changed, and that a modified file is recompiled alone.
     *
     * @throws IOException if an error occurred while compiling or writing the files
     */
    @Test
    public void testNoRecompilationOfUnchangedFiles() throws IOException {
        assertEquals(3, build().size()); // Initial build.
        assertEquals(List.of(), build(), "Nothing changed, nothing should be recompiled.");
        assertEquals(List.of(), build(), "Nothing changed, nothing should be recompiled.");

        touch("Simple.java");
        List<SourceFile> compiled = build();
        assertEquals(1, compiled.size());
        assertEquals("Simple.java", compiled.get(0).file.getFileName().toString());
        assertEquals(List.of(), build(), "Nothing changed, nothing should be recompiled.");
    }

    /**
     * Verifies that when a source file is deleted, all its output files are deleted, including the
     * {@code Bar.class} file which cannot be found by heuristic rules. The deletion is tested after
     * some builds where nothing changed, in order to verify that the information is not lost when
     * the cache is rewritten.
     *
     * @throws IOException if an error occurred while compiling or writing the files
     */
    @Test
    public void testDeleteAllOutputsOfRemovedSource() throws IOException {
        build();
        build(); // Nothing changed.
        touch("Simple.java");
        build(); // Partial build of a file other than `Foo.java`.
        assertTrue(Files.exists(outputPackage.resolve("Bar.class")));

        Files.delete(sourceDirectory.resolve("p").resolve("Foo.java"));
        build();
        assertFalse(Files.exists(outputPackage.resolve("Foo.class")));
        assertFalse(Files.exists(outputPackage.resolve("Foo$Inner.class")));
        assertFalse(Files.exists(outputPackage.resolve("Foo$1.class")));
        assertFalse(Files.exists(outputPackage.resolve("Bar.class")), "Stale class file of a deleted source.");
    }

    /**
     * Verifies that a nested class which has been removed from a source file is not retained
     * in the list of output files, which would cause the source to be recompiled on every build.
     *
     * @throws IOException if an error occurred while compiling or writing the files
     */
    @Test
    public void testRemovedNestedClass() throws IOException {
        build();
        Path foo = sourceDirectory.resolve("p").resolve("Foo.java");
        Files.writeString(foo, "package p; public class Foo {} class Bar {}");
        touch("Foo.java");
        assertEquals(1, build().size());
        Files.delete(outputPackage.resolve("Foo$Inner.class")); // Stale file, would be cleaned by `mvn clean`.
        Files.delete(outputPackage.resolve("Foo$1.class"));
        assertEquals(List.of(), build(), "Nothing changed, nothing should be recompiled.");
    }

    /**
     * Verifies that classes without source file sibling (for example, generated by an annotation processor
     * with {@code Filer.createClassFile}) are accepted. The Java compiler gives a null sibling in such case.
     *
     * @throws IOException if an error occurred while creating the file object
     */
    @Test
    public void testNullSibling() throws IOException {
        final List<SourceFile> sources = walk();
        final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(null, null, null)) {
            fileManager.setLocationFromPaths(StandardLocation.CLASS_OUTPUT, List.of(outputDirectory));
            final JavaFileManager recorder = new OutputFileRecorder(fileManager, sources);
            JavaFileObject output = assertDoesNotThrow(() -> recorder.getJavaFileForOutput(
                    StandardLocation.CLASS_OUTPUT, "p.Generated", JavaFileObject.Kind.CLASS, null));
            assertNotNull(output);
        }
        for (SourceFile source : sources) {
            assertNull(source.getOutputFiles().stream()
                    .filter((f) -> f.getFileName().toString().equals("Generated.class"))
                    .findAny()
                    .orElse(null));
        }
    }
}
