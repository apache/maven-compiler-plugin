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

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

import org.apache.maven.plugin.compiler.AbstractCompilerMojo;
import org.apache.maven.plugin.compiler.Options;
import org.apache.maven.plugin.compiler.SourceFile;

/**
 * Helper methods to support incremental builds.
 */
public final class IncrementalBuild {
    /**
     * The options for following links. An empty array means that links will be followed.
     */
    private static final LinkOption[] LINK_OPTIONS = new LinkOption[0];

    /**
     * Magic number, initially generated randomly, to store in the header of the binary file.
     * This number shall be incremented every times that the binary file format is modified.
     * The file format is described in {@link #writeCache()}.
     *
     * @see #writeCache()
     */
    private static final long MAGIC_NUMBER = -8163803035240576920L;

    /**
     * Flags in the binary output file telling whether the source and/or target directory changed.
     * Those flags are stored as a byte before each entry. They can be combined as bit mask.
     * Those flags are for compressing the binary file, not for detecting if something changed
     * since the last build.
     */
    private static final byte NEW_SOURCE_DIRECTORY = 1, NEW_TARGET_DIRECTORY = 2;

    /**
     * Flag in the binary output file indicating that the output file of a source is different
     * from the one inferred by heuristic rules. For performance reasons, we store the output
     * file explicitly only when it cannot be inferred.
     */
    private static final byte EXPLICIT_OUTPUT_FILE = 4;

    /**
     * Flag in the binary output file telling that the output file has been omitted.
     * This is the case of {@code package-info.class} files when the result is empty.
     */
    private static final byte OMITTED_OUTPUT_FILE = 8;

    /**
     * Bitmask of all flags that are allowed in a cache file.
     */
    private static final byte ALL_FLAGS =
            NEW_SOURCE_DIRECTORY | NEW_TARGET_DIRECTORY | EXPLICIT_OUTPUT_FILE | OMITTED_OUTPUT_FILE;

    /**
     * Name of the file where to store the list of source files and the list of files created by the compiler.
     * This is a binary format used for detecting changes. The file is stored in the {@code target} directory.
     * If the file is absent of corrupted, it will be ignored and recreated.
     * If this field is null, no cache will be read or written.
     *
     * @see AbstractCompilerMojo#mojoStatusPath
     */
    private final Path cacheFile;

    /**
     * Whether the cache file has been loaded.
     */
    private boolean cacheLoaded;

    /**
     * All source files together with their last modification time.
     * This list is specified at construction time and is not modified by this class.
     * However, the <em>elements</em> inside this list have their output files updated,
     * or may be {@linkplain SourceFile#isNewOrModified marked as new or modified}.
     *
     * @see #getModifiedSources()
     */
    private final List<SourceFile> sourceFiles;

    /**
     * The build time in milliseconds since January 1st, 1970.
     * This is used for detecting if a dependency changed since the previous build.
     */
    private final long buildTime;

    /**
     * Time of the previous build. This value is initialized by {@link #loadCache()}.
     * If the cache cannot be loaded, then this field is conservatively set to the same value
     * as {@link #buildTime}, but it shouldn't matter because a full build will be done anyway.
     */
    private long previousBuildTime;

    /**
     * The granularity in milliseconds to use for comparing modification times.
     *
     * @see AbstractCompilerMojo#staleMillis
     */
    private final long staleMillis;

    /**
     * Hash code value of the compiler options during the previous build.
     * This value is initialized by {@link #loadCache()}.
     */
    private int previousOptionsHash;

    /**
     * Hash code value of the current {@link Options#options} list.
     */
    private final int optionsHash;

    /**
     * Whether to save the list of source files.
     * Each source file can be associated to the list of output files generated from the source.
     * Therefore, a value of {@code false} means that output files will not be saved neither.
     */
    private final boolean saveSourceList;

    /**
     * Whether to recompile all source files if a file addition is detected.
     *
     * @see RebuildStrategy#REBUILD_ON_ADD
     */
    private final boolean rebuildOnAdd;

    /**
     * Whether to recompile all source files if at least one source changed.
     *
     * @see RebuildStrategy#REBUILD_ON_CHANGE
     */
    private final boolean rebuildOnChange;

    /**
     * Whether to provide more details about why a module is rebuilt.
     */
    @SuppressWarnings("checkstyle:VisibilityModifier")
    public final boolean showCompilationChanges;

    /**
     * Creates a new helper for an incremental build.
     *
     * @param sourceFiles    all source files
     * @param saveSourceList whether to save the list of source files in the cache
     * @param cacheFile      name of the file where to store the list of source files and the list of files created by the compiler
     * @param staleMillis    the granularity in milliseconds to use for comparing modification times
     * @param configuration  the compiler options
     * @param strategies     result of {@link RebuildStrategy#parse(String)}
     * @param showCompilationChanges whether to provide more details about why a module is rebuilt
     * @throws IOException if the parent directory cannot be created
     */
    public IncrementalBuild(
            final List<SourceFile> sourceFiles,
            final boolean saveSourceList,
            final Path cacheFile,
            final long staleMillis,
            final Options configuration,
            final EnumSet<RebuildStrategy> strategies,
            final boolean showCompilationChanges)
            throws IOException {
        this.sourceFiles = sourceFiles;
        this.saveSourceList = saveSourceList;
        this.staleMillis = staleMillis;
        this.showCompilationChanges = showCompilationChanges;
        buildTime = System.currentTimeMillis();
        previousBuildTime = buildTime;
        rebuildOnAdd = strategies.contains(RebuildStrategy.REBUILD_ON_ADD);
        rebuildOnChange = strategies.contains(RebuildStrategy.REBUILD_ON_CHANGE);
        optionsHash = configuration.optionsHash();
        if (cacheFile != null && saveSourceList) {
            for (RebuildStrategy strategy : strategies) {
                if (strategy.useCache) {
                    Files.createDirectories(cacheFile.getParent());
                    this.cacheFile = cacheFile;
                    return;
                }
            }
        }
        this.cacheFile = null;
    }

    /**
     * {@return whether the incremental build strategy requires the cache file}
     */
    public boolean useCache() {
        return cacheFile != null;
    }

    /**
     * Saves the list of source files in the cache file.
     * This method should be invoked only after the compilation finished successfully.
     * The cache is a binary file and its format may change in any future version.
     * The current format is as below:
     *
     * <ul>
     *   <li>The magic number (while change when the format changes).</li>
     *   <li>The build time in milliseconds since January 1st, 1970.</li>
     *   <li>Hash code value of the {@link Options#options} list.</li>
     *   <li>Number of source files, or 0 if {@code sources} is {@code false}.</li>
     *   <li>If {@code sources} is {@code true}, then for each source file:<ul>
     *     <li>A bit mask of {@link #NEW_SOURCE_DIRECTORY}, {@link #NEW_TARGET_DIRECTORY} and {@link #EXPLICIT_OUTPUT_FILE}.</li>
     *     <li>If {@link #NEW_SOURCE_DIRECTORY} is set, the new root directory of source files.</li>
     *     <li>If {@link #NEW_TARGET_DIRECTORY} is set, the new root directory of output files.</li>
     *     <li>If {@link #EXPLICIT_OUTPUT_FILE} is set, the number of output files followed by the output files.</li>
     *     <li>The file path as a sibling of the previous file, unless a new root directory has been specified.</li>
     *     <li>Last modification time of the source file, in milliseconds since January 1st.</li>
     *   </ul></li>
     * </ul>
     *
     * The "new source directory" flag is to avoid repeating the parent directory.
     * If that flag is {@code false}, then only the filename is stored and the parent
     * is the same as the previous file.
     *
     * @throws IOException if an error occurred while writing the cache file
     */
    @SuppressWarnings({"checkstyle:InnerAssignment", "checkstyle:NeedBraces"})
    public void writeCache() throws IOException {
        if (cacheFile == null) {
            return;
        }
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(
                cacheFile,
                StandardOpenOption.WRITE,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING)))) {
            out.writeLong(MAGIC_NUMBER);
            out.writeLong(buildTime);
            out.writeInt(optionsHash);
            out.writeInt(saveSourceList ? sourceFiles.size() : 0);
            if (saveSourceList) {
                Path srcDir = null;
                Path tgtDir = null;
                Path previousParent = null;
                for (SourceFile source : sourceFiles) {
                    final Path sourceFile = source.file;
                    boolean sameSrcDir = Objects.equals(srcDir, srcDir = source.directory.getSourceDirectory());
                    boolean sameTgtDir = Objects.equals(tgtDir, tgtDir = source.directory.getOutputDirectory());
                    boolean sameOutput = source.hasSimpleJavaOutputFile();
                    boolean outputless = source.outputFilesNotExist();
                    out.writeByte((sameSrcDir ? 0 : NEW_SOURCE_DIRECTORY)
                            | (sameTgtDir ? 0 : NEW_TARGET_DIRECTORY)
                            | (sameOutput ? 0 : EXPLICIT_OUTPUT_FILE)
                            | (outputless ? OMITTED_OUTPUT_FILE : 0));

                    if (!sameSrcDir) out.writeUTF((previousParent = srcDir).toString());
                    if (!sameTgtDir) out.writeUTF(tgtDir.toString());
                    if (!sameOutput) {
                        Path[] outputFiles = source.getOutputFiles();
                        out.writeInt(outputFiles.length);
                        for (Path output : outputFiles) {
                            out.writeUTF(output.toString());
                        }
                    }
                    out.writeUTF(previousParent.relativize(sourceFile).toString());
                    out.writeLong(source.lastModified);
                    previousParent = sourceFile.getParent();
                }
            }
        }
    }

    /**
     * Loads the list of source files and their modification times from the previous build.
     * The binary file format reads by this method is described in {@link #writeCache()}.
     * The keys are the source files. The returned map is modifiable.
     *
     * @return the source files of previous build
     * @throws IOException if an error occurred while reading the cache file
     */
    @SuppressWarnings("checkstyle:NeedBraces")
    private Map<Path, SourceInfo> loadCache() throws IOException {
        if (cacheFile == null) {
            return Collections.emptyMap(); // Not `Map.of()` because we need to allow `Map.remove(…)`.
        }
        final Map<Path, SourceInfo> previousBuild;
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(Files.newInputStream(cacheFile, StandardOpenOption.READ)))) {
            if (in.readLong() != MAGIC_NUMBER) {
                throw new IOException("Invalid cache file.");
            }
            previousBuildTime = in.readLong();
            previousOptionsHash = in.readInt();
            int remaining = in.readInt();
            previousBuild = new HashMap<>(remaining + remaining / 3);
            Path srcDir = null;
            Path tgtDir = null;
            Path srcFile = null;
            while (--remaining >= 0) {
                final byte flags = in.readByte();
                if ((flags & ~ALL_FLAGS) != 0) {
                    throw new IOException("Invalid cache file.");
                }
                boolean newSrcDir = (flags & NEW_SOURCE_DIRECTORY) != 0;
                boolean newTgtDir = (flags & NEW_TARGET_DIRECTORY) != 0;
                boolean newOutput = (flags & EXPLICIT_OUTPUT_FILE) != 0;
                boolean outputless = (flags & OMITTED_OUTPUT_FILE) != 0;
                Path[] outputFiles = null;
                if (newSrcDir) srcDir = Path.of(in.readUTF());
                if (newTgtDir) tgtDir = Path.of(in.readUTF());
                if (newOutput) {
                    outputFiles = new Path[in.readInt()];
                    for (int i = 0; i < outputFiles.length; i++) {
                        outputFiles[i] = Path.of(in.readUTF());
                    }
                }
                String path = in.readUTF();
                srcFile = newSrcDir ? srcDir.resolve(path) : srcFile.resolveSibling(path);
                srcFile = srcFile.normalize();
                var info = new SourceInfo(srcDir, tgtDir, outputFiles, outputless, in.readLong());
                if (previousBuild.put(srcFile, info) != null) {
                    throw new IOException("Duplicated source file declared in the cache: " + srcFile);
                }
            }
        }
        cacheLoaded = true;
        return previousBuild;
    }

    /**
     * Information about a source file from a previous build.
     *
     * @param sourceDirectory root directory of the source file
     * @param outputDirectory output directory of the compiled file
     * @param outputFiles the output files if it was explicitly specified, or {@code null} if it can be inferred
     * @param outputless whether the output file has not been generated by the compiler (e.g. {@code package-info.class})
     * @param lastModified last modification time of the source file during the previous build
     */
    private record SourceInfo(
            Path sourceDirectory, Path outputDirectory, Path[] outputFiles, boolean outputless, long lastModified) {
        /**
         * Deletes all output files associated to the given source file.
         *
         * @param sourceFile the source file for which to delete output files
         * @throws IOException if an error occurred while scanning the output directory or deleting a file
         */
        void deleteClassFiles(final Path sourceFile) throws IOException {
            if (outputFiles != null) {
                for (Path output : outputFiles) {
                    Files.deleteIfExists(output);
                }
            } else {
                Files.deleteIfExists(SourceFile.toJavaOutputFile(sourceDirectory, outputDirectory, sourceFile));
            }
        }
    }

    /**
     * Detects whether the list of detected files has changed since the last build.
     * This method loads the list of files of the previous build from a status file
     * and compares it with the new list file. If the list file cannot be read,
     * then this method conservatively assumes that the file tree changed.
     *
     * <p>If this method returns {@code null}, the caller can check the {@link SourceFile#isNewOrModified} flag
     * for deciding which files to recompile. If this method returns non-null value, then the {@code isModified}
     * flag should be ignored and all files recompiled unconditionally. The returned non-null value is a message
     * saying why the project needs to be rebuilt.</p>
     *
     * @return {@code null} if the project does not need to be rebuilt, otherwise a message saying why to rebuild
     * @throws IOException if an error occurred while deleting output files of the previous build
     *
     * @see RebuildStrategy#SOURCES
     */
    public String inputFileTreeChanges() throws IOException {
        final Map<Path, SourceInfo> previousBuild;
        try {
            previousBuild = loadCache();
        } catch (NoSuchFileException e) {
            return "Compiling all files.";
        } catch (IOException e) {
            return causeOfRebuild("information about the previous build cannot be read", true)
                    .append(System.lineSeparator())
                    .append(e)
                    .toString();
        }
        boolean rebuild = false;
        boolean allChanged = true;
        final var added = new ArrayList<Path>();
        for (SourceFile source : sourceFiles) {
            SourceInfo previous = previousBuild.remove(source.file);
            if (previous != null) {
                source.setPreviousOutputFiles(previous.outputFiles);
                if (source.lastModified - previous.lastModified <= staleMillis) {
                    /*
                     * Source file has not been modified. But we still need to check if the output file exists.
                     * It may be, for example, because the compilation failed during the previous build because
                     * of another class.
                     */
                    allChanged = false;
                    if (previous.outputless) {
                        continue;
                    }
                    boolean exists = false;
                    for (Path output : source.getOutputFiles()) {
                        exists = Files.exists(output, LINK_OPTIONS);
                        if (!exists) {
                            break;
                        }
                    }
                    if (exists) {
                        continue; // Source file has not been modified and output file exists.
                    }
                } else if (rebuildOnChange) {
                    return causeOfRebuild("at least one source file changed", false)
                            .toString();
                }
            } else if (!source.ignoreModification) {
                if (showCompilationChanges) {
                    added.add(source.file);
                }
                rebuild |= rebuildOnAdd;
            }
            source.isNewOrModified = true;
        }
        /*
         * The files remaining in `previousBuild` are files that have been removed since the last build.
         * If no file has been removed, then there is no need to rebuild the whole project (added files
         * do not require a full build).
         */
        if (previousBuild.isEmpty()) {
            if (allChanged) {
                return causeOfRebuild("all source files changed", false).toString();
            }
            if (!rebuild) {
                return null;
            }
        }
        /*
         * If some files have been removed, we need to delete the corresponding output files.
         * If the output file extension is ".class", then many files may be deleted because
         * the output file may be accompanied by inner classes (e.g. {@code "Foo$0.class"}).
         */
        for (Map.Entry<Path, SourceInfo> removed : previousBuild.entrySet()) {
            removed.getValue().deleteClassFiles(removed.getKey());
        }
        /*
         * At this point, it has been decided that all source files will be recompiled.
         * Format a message saying why.
         */
        StringBuilder causeOfRebuild = causeOfRebuild("of added or removed source files", showCompilationChanges);
        if (showCompilationChanges) {
            for (Path fileAdded : added) {
                causeOfRebuild.append(System.lineSeparator()).append("  + ").append(fileAdded);
            }
            for (Path fileRemoved : previousBuild.keySet()) {
                causeOfRebuild.append(System.lineSeparator()).append("  - ").append(fileRemoved);
            }
        }
        return causeOfRebuild.toString();
    }

    /**
     * Returns whether at least one dependency file is more recent than the given build start time.
     * This method should be invoked only after {@link #inputFileTreeChanges} returned {@code null}.
     * Each given root can be either a regular file (typically a JAR file) or a directory.
     * Directories are scanned recursively.
     *
     * @param dependencies files or directories to scan
     * @param fileExtensions extensions of the file to check (usually "jar" and "class")
     * @return {@code null} if the project does not need to be rebuilt, otherwise a message saying why to rebuild
     * @throws IOException if an error occurred while scanning the directories
     *
     * @see RebuildStrategy#DEPENDENCIES
     */
    public String dependencyChanges(Iterable<Collection<Path>> dependencies, Collection<String> fileExtensions)
            throws IOException {
        if (!cacheLoaded) {
            loadCache();
        }
        final FileTime changeTime = FileTime.fromMillis(previousBuildTime);
        final var updated = new ArrayList<Path>();
        for (Collection<Path> roots : dependencies) {
            for (Path root : roots) {
                try (Stream<Path> files = Files.walk(root)) {
                    files.filter((f) -> {
                                String name = f.getFileName().toString();
                                int s = name.lastIndexOf('.');
                                if (s < 0 || !fileExtensions.contains(name.substring(s + 1))) {
                                    return false;
                                }
                                try {
                                    return Files.isRegularFile(f)
                                            && Files.getLastModifiedTime(f).compareTo(changeTime) >= 0;
                                } catch (IOException e) {
                                    throw new UncheckedIOException(e);
                                }
                            })
                            .forEach(updated::add);
                } catch (UncheckedIOException e) {
                    throw e.getCause();
                }
            }
        }
        if (updated.isEmpty()) {
            return null;
        }
        StringBuilder causeOfRebuild = causeOfRebuild("some dependencies changed", showCompilationChanges);
        if (showCompilationChanges) {
            for (Path file : updated) {
                causeOfRebuild.append(System.lineSeparator()).append("    ").append(file);
            }
        }
        return causeOfRebuild.toString();
    }

    /**
     * Returns whether the compiler options have changed.
     * This method should be invoked only after {@link #inputFileTreeChanges} returned {@code null}.
     *
     * @return {@code null} if the project does not need to be rebuilt, otherwise a message saying why to rebuild
     * @throws IOException if an error occurred while loading the cache file
     *
     * @see RebuildStrategy#OPTIONS
     */
    public String optionChanges() throws IOException {
        if (!cacheLoaded) {
            loadCache();
        }
        if (optionsHash == previousOptionsHash) {
            return null;
        }
        return causeOfRebuild("of changes in compiler options", false).toString();
    }

    /**
     * Prepares a message saying why a full rebuild is done. A colon character will be added
     * if showing compilation changes is enabled, otherwise a period is added.
     *
     * @param cause the cause of the rebuild, without trailing colon or period
     * @param colon whether to append a colon instead of a period after the message
     * @return a buffer where more details can be appended for reporting the cause
     */
    private static StringBuilder causeOfRebuild(String cause, boolean colon) {
        return new StringBuilder(128)
                .append("Recompiling all files because ")
                .append(cause)
                .append(colon ? ':' : '.');
    }

    /**
     * Compares the modification time of all source files with the modification time of output files.
     * The files identified as in need to be recompiled have their {@link SourceFile#isNewOrModified}
     * flag set to {@code true}. This method does not use the cache file.
     *
     * @return {@code null} if the project does not need to be rebuilt, otherwise a message saying why to rebuild
     * @throws IOException if an error occurred while reading the time stamp of an output file
     *
     * @see RebuildStrategy#CLASSES
     */
    public String markNewOrModifiedSources() throws IOException {
        for (SourceFile source : sourceFiles) {
            if (!source.isNewOrModified) {
                // Check even if `source.ignoreModification` is true.
                for (Path output : source.getOutputFiles()) {
                    if (Files.exists(output, LINK_OPTIONS)) {
                        FileTime t = Files.getLastModifiedTime(output, LINK_OPTIONS);
                        if (source.lastModified - t.toMillis() <= staleMillis) {
                            continue;
                        } else if (rebuildOnChange) {
                            return causeOfRebuild("at least one source file changed", false)
                                    .toString();
                        }
                    } else if (rebuildOnAdd) {
                        StringBuilder causeOfRebuild = causeOfRebuild("of added source files", showCompilationChanges);
                        if (showCompilationChanges) {
                            causeOfRebuild
                                    .append(System.lineSeparator())
                                    .append("  + ")
                                    .append(source.file);
                        }
                        return causeOfRebuild.toString();
                    }
                    source.isNewOrModified = true;
                    break; // Jump to next source file.
                }
            }
        }
        return null;
    }

    /**
     * Returns the source files that are marked as new or modified. The returned list may contain files
     * that are new or modified, but should nevertheless be ignored in the decision to recompile or not.
     * In order to decide if a compilation is needed, check {@link SourceFile#isEmptyOrIgnorable()}.
     *
     * @return new or modified source files, or an empty list if none
     */
    public List<SourceFile> getModifiedSources() {
        return sourceFiles.stream().filter((s) -> s.isNewOrModified).toList();
    }

    /**
     * Returns whether the given incremental build needs to record compiler outputs.
     * If {@code true}, then caller should wrap the file manager in a {@link OutputFileRecorder}.
     *
     * @param incrementalBuild the incremental build, or {@code null} if none
     * @return whether {@link OutputFileRecorder} is needed.
     */
    public static boolean needOutputFileRecorder(IncrementalBuild incrementalBuild) {
        return (incrementalBuild != null) && incrementalBuild.saveSourceList;
    }
}
