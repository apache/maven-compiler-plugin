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

import javax.lang.model.SourceVersion;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.constant.ClassDesc;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.apache.maven.api.JavaPathType;
import org.apache.maven.api.PathType;
import org.apache.maven.plugin.compiler.AbstractCompilerMojo;
import org.apache.maven.plugin.compiler.DirectoryHierarchy;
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
    private static final long MAGIC_NUMBER = -8163803035240576915L;

    /**
     * Position in the cache file of the list of dependencies, which is after the magic number,
     * the boolean value telling whether a rebuild is incomplete and the hash code of the options.
     */
    private static final int DEPENDENCIES_POSITION = Long.BYTES + 1 + Integer.BYTES;

    /**
     * Number of bytes of the fingerprint of a dependency in the cache file.
     * A fingerprint made of zeros means that there is no fingerprint.
     */
    private static final int FINGERPRINT_LENGTH = 32;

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
     * Whether the previous build started a full rebuild which did not complete.
     * In such case, some output files may be the result of that build while the cache describes an older build.
     * This value is initialized by {@link #loadCache()}.
     *
     * @see #markRebuildStarted()
     */
    private boolean incompleteRebuild;

    /**
     * Pattern for the file names of anonymous and local classes, which cannot be used by other source files.
     */
    private static final Pattern LOCAL_CLASS = Pattern.compile("\\$\\d");

    /**
     * Information of the previous build about the files in {@link #sourceFiles}.
     * New source files are absent from this map.
     * This map is filled by {@link #inputFileTreeChanges()}.
     *
     * @see #deletePreviousOutputFiles(Collection)
     * @see #constantChanges(boolean)
     */
    private final Map<Path, CachedSourceInfo> previousSources;

    /**
     * State of all dependencies during the previous build, in the order they were given to the compiler.
     * This list is filled by {@link #loadCache()}.
     */
    private final List<DependencyState> previousDependencyStates;

    /**
     * State of all dependencies before the current build, in the order they are given to the compiler.
     * This list is filled by {@link #scanDependencies scanDependencies(…)}.
     * It is empty if the {@link RebuildStrategy#DEPENDENCIES} strategy is not used.
     */
    private final List<DependencyState> dependencyStates;

    /**
     * Paths of the dependencies which changed since the previous build but have the same API.
     * This list is filled by {@link #dependencyChanges()}.
     */
    private final List<String> dependenciesWithSameApi;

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
     * Whether to recompile all source files if a file removal is detected.
     *
     * @see RebuildStrategy#REBUILD_ON_REMOVE
     */
    private final boolean rebuildOnRemove;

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
        previousSources = new HashMap<>();
        previousDependencyStates = new ArrayList<>();
        dependencyStates = new ArrayList<>();
        dependenciesWithSameApi = new ArrayList<>();
        rebuildOnAdd = strategies.contains(RebuildStrategy.REBUILD_ON_ADD);
        rebuildOnRemove = strategies.contains(RebuildStrategy.REBUILD_ON_REMOVE) || !BytecodeAnalyzer.isSupported();
        rebuildOnChange = strategies.contains(RebuildStrategy.REBUILD_ON_CHANGE);
        optionsHash = configuration.optionsHash();
        if (cacheFile != null) {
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
     * Converts the size of the given collection to an unsigned short value for writing in the cache file.
     * This is putting a restriction on the maximal number of output class files for a given source file.
     *
     * @param c the collection for which to get the size
     * @return collection size as an unsigned short
     * @throws IOException if the collection size is too large
     */
    private static short toShortSize(final Collection<?> c) throws IOException {
        final int size = c.size();
        if ((size & 0xFFFF0000) != 0) {
            throw new IOException("Too many elements for the cache format.");
        }
        return (short) size;
    }

    /**
     * Saves the list of source files in the cache file.
     * This method should be invoked only after the compilation finished successfully.
     * The cache is a binary file and its format may change in any future version.
     * The current format is as below:
     *
     * <ul>
     *   <li>The magic number (will change when the format changes).</li>
     *   <li>Whether a full rebuild started after the cache was written and did not complete.</li>
     *   <li>Hash code value of the {@link Options#options} list.</li>
     *   <li>Number of dependencies, followed by the type, path, stamp and API fingerprint
     *       of each {@link DependencyState}.</li>
     *   <li>Number of source files, or 0 if {@code sources} is {@code false}.</li>
     *   <li>If {@code sources} is {@code true}, then for each source file:<ul>
     *     <li>A bit mask as a combination of the bits enumerated in {@link #ALL_FLAGS}.</li>
     *     <li>If {@link #NEW_SOURCE_DIRECTORY} is set, the new root directory of source files.</li>
     *     <li>If {@link #NEW_TARGET_DIRECTORY} is set, the new root directory of output files.</li>
     *     <li>If {@link #EXPLICIT_OUTPUT_FILE} is set, the number of output files followed by the output files.</li>
     *     <li>If {@link #OMITTED_OUTPUT_FILE} is unset, descriptors of classes compiled from the source file.</li>
     *     <li>The file path as a sibling of the previous file, unless a new root directory has been specified.</li>
     *     <li>Last modification time of the source file, in milliseconds since January 1st.</li>
     *     <li>If {@link #OMITTED_OUTPUT_FILE} is unset, dependencies as an array of indexes
     *         to other {@link SourceFile} entries in the cache file,
     *         followed by the length and the bytes of {@link CachedSourceInfo#constantsHash}.</li>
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
            out.writeBoolean(false); // Modified by `markRebuildStarted()`.
            out.writeInt(optionsHash);
            writeDependencyStates(out);
            out.writeInt(saveSourceList ? sourceFiles.size() : 0);
            if (saveSourceList) {
                Path srcDir = null;
                Path tgtDir = null;
                Path previousParent = null;
                final var graph = new DependencyGraphBuilder(sourceFiles);
                for (SourceFile source : sourceFiles) {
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
                        Collection<Path> outputFiles = source.getOutputFiles();
                        out.writeShort(toShortSize(outputFiles));
                        for (Path output : outputFiles) {
                            out.writeUTF(output.toString());
                        }
                    }
                    if (!outputless) {
                        Collection<ClassDesc> outputClasses = source.getOutputClasses();
                        out.writeShort(toShortSize(outputClasses));
                        for (ClassDesc output : outputClasses) {
                            out.writeUTF(output.descriptorString());
                        }
                    }
                    final Path sourceFile = source.file;
                    out.writeUTF(previousParent.relativize(sourceFile).toString());
                    out.writeLong(source.lastModified);
                    /*
                     * All information saved before this point were only about the current source file.
                     * Information stored below are about other sources which, if modified, may impact
                     * the current source. Dependencies are determined by parsing the output files,
                     * so they are omitted if there is no output file (e.g. for `package-info.java`
                     * without annotations).
                     */
                    if (!outputless) {
                        final SourceFile[] dependencies = graph.dependencies(source);
                        out.writeInt(dependencies != null ? dependencies.length : 0);
                        if (dependencies != null) {
                            for (SourceFile dependency : dependencies) {
                                out.writeInt(dependency.indexInCacheFile);
                            }
                        }
                        final byte[] constantsHash = graph.constantsHash();
                        out.writeByte(constantsHash.length);
                        out.write(constantsHash);
                    }
                    previousParent = sourceFile.getParent();
                }
            }
        }
    }

    /**
     * Writes the list of dependencies at {@link #DEPENDENCIES_POSITION}.
     */
    private void writeDependencyStates(final DataOutputStream out) throws IOException {
        out.writeInt(dependencyStates.size());
        for (DependencyState state : dependencyStates) {
            out.writeUTF(state.type());
            out.writeUTF(state.path());
            out.writeLong(state.stamp());
            out.write(
                    state.api().isEmpty()
                            ? new byte[FINGERPRINT_LENGTH]
                            : HexFormat.of().parseHex(state.api()));
        }
    }

    /**
     * Reads the header of the cache file, which ends with the list of dependencies.
     */
    private void readHeader(final DataInputStream in) throws IOException {
        if (in.readLong() != MAGIC_NUMBER) {
            throw new IOException("Invalid cache file.");
        }
        incompleteRebuild = in.readBoolean();
        previousOptionsHash = in.readInt();
        previousDependencyStates.clear();
        for (int i = in.readInt(); --i >= 0; ) {
            final String type = in.readUTF();
            final String path = in.readUTF();
            final long stamp = in.readLong();
            final byte[] api = new byte[FINGERPRINT_LENGTH];
            in.readFully(api);
            previousDependencyStates.add(new DependencyState(
                    type,
                    path,
                    stamp,
                    Arrays.equals(api, new byte[FINGERPRINT_LENGTH])
                            ? ""
                            : HexFormat.of().formatHex(api)));
        }
    }

    /**
     * Updates the list of dependencies in the cache file without changing the information about the sources.
     * This method should be invoked when there is nothing to compile after {@link #dependencyChanges()}
     * returned {@code null}. Without this update, the files of the dependencies which changed without
     * changing their API would be read again by every build until something is compiled.
     *
     * @throws IOException if an error occurred while writing the cache file
     */
    public void saveDependencyStates() throws IOException {
        if (cacheFile == null || dependencyStates.equals(previousDependencyStates)) {
            return;
        }
        // The types and paths did not change, so the new list has the same length as the previous one.
        final var buffer = new ByteArrayOutputStream();
        writeDependencyStates(new DataOutputStream(buffer));
        try (FileChannel channel = FileChannel.open(cacheFile, StandardOpenOption.WRITE)) {
            final ByteBuffer bytes = ByteBuffer.wrap(buffer.toByteArray());
            while (bytes.hasRemaining()) {
                channel.write(bytes, DEPENDENCIES_POSITION + bytes.position());
            }
        }
    }

    /**
     * {@return the paths of the dependencies which changed since the previous build but have the same API}
     */
    public List<String> dependenciesWithSameApi() {
        return dependenciesWithSameApi;
    }

    /**
     * Records in the cache file, if it exists, that a full rebuild is starting.
     * The mark is erased by {@link #writeCache()} if the compilation succeeds.
     * Without this mark, if a compilation fails after a change of dependencies or options and that change is reverted,
     * the next build would see no change and would keep the class files written by the failed compilation.
     * The cache file is not deleted because its list of source files is needed for finding the removed sources.
     *
     * @throws IOException if an error occurred while writing the cache file
     */
    public void markRebuildStarted() throws IOException {
        if (cacheFile != null && Files.exists(cacheFile)) {
            try (FileChannel channel = FileChannel.open(cacheFile, StandardOpenOption.WRITE)) {
                channel.write(ByteBuffer.wrap(new byte[] {1}), Long.BYTES); // Just after the magic number.
            }
        }
    }

    /**
     * {@return a message saying why to rebuild if the previous rebuild did not complete, or {@code null} otherwise}
     */
    private String incompleteRebuild() {
        return incompleteRebuild
                ? causeOfRebuild("the previous rebuild did not complete", false).toString()
                : null;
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
    private Map<Path, CachedSourceInfo> loadCache() throws IOException {
        if (cacheFile == null) {
            return Collections.emptyMap(); // Not `Map.of()` because we need to allow `Map.remove(…)`.
        }
        final Map<Path, CachedSourceInfo> previousBuild;
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(Files.newInputStream(cacheFile, StandardOpenOption.READ)))) {
            readHeader(in);
            final int count = in.readInt();
            previousBuild = new HashMap<>(count + count / 3); // TODO: use HashMap.newHashMap with JDK 19.
            Path srcDir = null;
            Path tgtDir = null;
            Path srcFile = null;
            for (int indexInCacheFile = 0; indexInCacheFile < count; indexInCacheFile++) {
                final byte flags = in.readByte();
                if ((flags & ~ALL_FLAGS) != 0) {
                    throw new IOException("Invalid cache file.");
                }
                boolean newSrcDir = (flags & NEW_SOURCE_DIRECTORY) != 0;
                boolean newTgtDir = (flags & NEW_TARGET_DIRECTORY) != 0;
                if (newSrcDir) srcDir = Path.of(in.readUTF());
                if (newTgtDir) tgtDir = Path.of(in.readUTF());
                final var info = new CachedSourceInfo(indexInCacheFile, srcDir, tgtDir);
                if ((flags & EXPLICIT_OUTPUT_FILE) != 0) {
                    final var outputFiles = new Path[Short.toUnsignedInt(in.readShort())];
                    for (int i = 0; i < outputFiles.length; i++) {
                        outputFiles[i] = Path.of(in.readUTF());
                    }
                    info.outputFiles = outputFiles;
                }
                info.outputless = (flags & OMITTED_OUTPUT_FILE) != 0;
                if (!info.outputless) {
                    final var outputClasses = new ClassDesc[Short.toUnsignedInt(in.readShort())];
                    for (int i = 0; i < outputClasses.length; i++) {
                        outputClasses[i] = ClassDesc.ofDescriptor(in.readUTF());
                    }
                    info.outputClasses = outputClasses;
                }
                String path = in.readUTF();
                srcFile = newSrcDir ? srcDir.resolve(path) : srcFile.resolveSibling(path);
                srcFile = srcFile.normalize();
                info.lastModified = in.readLong();
                /*
                 * All information read before this point were only about the current source file.
                 * Information read below are about other sources which, if modified, may impact
                 * the current source. Omitted if the source file had no output file.
                 */
                if (!info.outputless) {
                    final int n = in.readInt();
                    if (n != 0) {
                        final int[] dependencies = new int[n];
                        for (int i = 0; i < n; i++) {
                            dependencies[i] = in.readInt();
                        }
                        info.dependencies = dependencies;
                    }
                    info.constantsHash = in.readNBytes(in.readUnsignedByte());
                }
                if (previousBuild.put(srcFile, info) != null) {
                    throw new IOException("Duplicated source file declared in the cache: " + srcFile);
                }
            }
        }
        cacheLoaded = true;
        return previousBuild;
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
        final Map<Path, CachedSourceInfo> previousBuild;
        try {
            previousBuild = loadCache();
        } catch (IOException e) {
            return causeOfRebuild(e);
        }
        boolean rebuild = false;
        boolean anyChanged = false;
        boolean allChanged = true;
        final var added = new ArrayList<Path>();
        final var addedClasses = new HashSet<String>();
        final var graph = new DependencyGraphResolver(previousBuild);
        for (final SourceFile source : sourceFiles) {
            final CachedSourceInfo previous = previousBuild.remove(source.file);
            if (previous != null) {
                graph.associate(previous, source);
                previousSources.put(source.file, previous);
                source.setPreviousOutputFiles(previous.outputClasses, previous.outputFiles);
                source.isOutputMissing = !previous.outputless
                        && previous.getOutputFiles(source.file).stream().anyMatch(Files::notExists);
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
                } else {
                    anyChanged = true;
                }
            } else if (!source.ignoreModification) {
                if (showCompilationChanges) {
                    added.add(source.file);
                }
                rebuild |= rebuildOnAdd;
                addIdentifier(source.file, addedClasses);
            }
            source.isNewOrModified = true;
        }
        final boolean hasHiddenClasses = markUsersOf(addedClasses);
        graph.propagateModificationFlags();
        /*
         * The files remaining in `previousBuild` are files that have been removed since the last build.
         * If no file has been removed, then there is no need to rebuild the whole project (added files
         * do not require a full build).
         */
        if (previousBuild.isEmpty()) {
            if (allChanged) {
                return causeOfRebuild("all source files changed", false).toString();
            }
            if (!rebuild && !hasHiddenClasses && !(rebuildOnChange && anyChanged)) {
                return incompleteRebuild();
            }
        }
        /*
         * If some files have been removed, we need to delete the corresponding output files.
         * If the output file extension is ".class", then many files may be deleted because
         * the output file may be accompanied by inner classes (e.g. {@code "Foo$0.class"}).
         */
        boolean removedConstants = false;
        for (Map.Entry<Path, CachedSourceInfo> removed : previousBuild.entrySet()) {
            removed.getValue().deleteClassFiles(removed.getKey());
            removedConstants |= removed.getValue().constantsHash.length != 0;
        }
        if (rebuildOnChange && anyChanged) {
            return causeOfRebuild("at least one source file changed", false).toString();
        }
        if (removedConstants) {
            return causeOfRebuild("a source file declaring constants or annotations was removed", false)
                    .toString();
        }
        if (hasHiddenClasses && !BytecodeAnalyzer.isSupported()) {
            // The users have been identified, but not the other source files which depend on them.
            return causeOfRebuild("an added class may hide another class of the same name", false)
                    .toString();
        }
        if (!rebuild && (!rebuildOnRemove || previousBuild.isEmpty())) {
            return incompleteRebuild();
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
     * Collects the current state of all dependencies.
     * This method should be invoked before the compilation, even if it is already known that everything will be rebuilt,
     * because the state is saved by {@link #writeCache()} for comparison during the next build.
     * Each path can be either a regular file (typically a JAR file) or a directory.
     * Directories are scanned recursively.
     *
     * <p>If {@code compareApi} is {@code true}, then a fingerprint of the API is computed for each directory
     * which is not on an annotation processor path. This is done before the compilation, so that the fingerprint
     * describes the classes given to the compiler. The class files are not read if the size and modification times
     * did not change since the previous build.</p>
     *
     * @param dependencies files or directories to scan, in the order they are given to the compiler
     * @param previousPhase output directory of the main classes if compiling the tests, or {@code null} if none
     * @param outputDirectory output directory of the current compilation. If a dependency contains this directory,
     *        which is the case with {@code multiReleaseOutput}, then the {@code META-INF/versions} directory of that
     *        dependency is ignored. Otherwise, each build would see the files written by the previous build as changes.
     *        The compiler does not read that directory, and the outputs of lower releases are separate dependencies.
     * @param fileExtensions extensions of the files to check (usually "jar" and "class")
     * @param compareApi whether a change of a directory can be ignored if its API did not change.
     *        Shall be {@code false} if an annotation processor or a compiler plugin may be present,
     *        because the result of the compilation may then depend on more than the API.
     * @throws IOException if an error occurred while scanning the directories
     *
     * @see #dependencyChanges()
     */
    public void scanDependencies(
            final Map<PathType, Collection<Path>> dependencies,
            final Path previousPhase,
            final Path outputDirectory,
            final Collection<String> fileExtensions,
            final boolean compareApi)
            throws IOException {
        dependencyStates.clear();
        final var previous = new HashMap<List<String>, DependencyState>();
        // Check all directories before reusing fingerprints, even if the provider itself did not change.
        final boolean useApi = compareApi
                && (previousPhase == null || !DependencyState.hasCompilerService(previousPhase))
                && dependencies.values().stream()
                        .flatMap(Collection::stream)
                        .noneMatch(DependencyState::hasCompilerService);
        if (useApi && cacheFile != null) {
            try (DataInputStream in = new DataInputStream(
                    new BufferedInputStream(Files.newInputStream(cacheFile, StandardOpenOption.READ)))) {
                readHeader(in);
                previousDependencyStates.forEach((state) -> previous.put(List.of(state.type(), state.path()), state));
            } catch (IOException e) {
                // Ignore. The same exception will be reported by the method which loads the whole cache.
                previousDependencyStates.clear();
            }
        }
        final var fingerprints = new HashMap<Path, String>();
        if (previousPhase != null) {
            final var state = DependencyState.of("", previousPhase, null, fileExtensions);
            dependencyStates.add(
                    useApi ? withApi(state, previousPhase, null, fileExtensions, previous, fingerprints) : state);
        }
        for (Map.Entry<PathType, Collection<Path>> entry : dependencies.entrySet()) {
            final PathType type = entry.getKey();
            final boolean isProcessorPath =
                    type == JavaPathType.PROCESSOR_CLASSES || type == JavaPathType.PROCESSOR_MODULES;
            for (Path path : entry.getValue()) {
                final Path ignored = outputDirectory.startsWith(path) && !outputDirectory.equals(path)
                        ? DirectoryHierarchy.PACKAGE.outputDirectoryForReleases(path)
                        : null;
                final var state = DependencyState.of(type.id(), path, ignored, fileExtensions);
                dependencyStates.add(
                        useApi && !isProcessorPath
                                ? withApi(state, path, ignored, fileExtensions, previous, fingerprints)
                                : state);
            }
        }
    }

    /**
     * Adds the API fingerprint to the state of a dependency, if that dependency is a directory.
     *
     * @param state the state of the dependency
     * @param root path to the JAR file or directory
     * @param ignored sub-directory to ignore, or {@code null} if none
     * @param fileExtensions extensions of the files to check
     * @param previous states of the dependencies during the previous build
     * @param fingerprints fingerprints already computed, because a directory may be used more than once
     * @return the state with the fingerprint, or the given state if the dependency is not a directory
     * @throws IOException if an error occurred while reading the files
     */
    private static DependencyState withApi(
            final DependencyState state,
            final Path root,
            final Path ignored,
            final Collection<String> fileExtensions,
            final Map<List<String>, DependencyState> previous,
            final Map<Path, String> fingerprints)
            throws IOException {
        if (!Files.isDirectory(root)) {
            return state;
        }
        final DependencyState old = previous.get(List.of(state.type(), state.path()));
        if (old != null && old.stamp() == state.stamp() && !old.api().isEmpty()) {
            return state.withApi(old.api());
        }
        String api = fingerprints.get(root);
        if (api == null) {
            api = ApiFingerprint.of(root, ignored, fileExtensions);
            fingerprints.put(root, api);
        }
        return state.withApi(api);
    }

    /**
     * Returns whether at least one dependency has been added, removed, moved or modified since the previous build.
     * Comparing the modification times with the time of the previous build would not be sufficient,
     * because a dependency can be replaced by a version which was already present in the local repository.
     * This method should be invoked only after {@link #inputFileTreeChanges} returned {@code null}
     * and after {@link #scanDependencies scanDependencies(…)}.
     *
     * @return {@code null} if the project does not need to be rebuilt, otherwise a message saying why to rebuild
     * @throws IOException if an error occurred while loading the cache file
     *
     * @see RebuildStrategy#DEPENDENCIES
     */
    public String dependencyChanges() throws IOException {
        if (!cacheLoaded) {
            try {
                loadCache();
            } catch (IOException e) {
                return causeOfRebuild(e);
            }
        }
        dependenciesWithSameApi.clear();
        if (isCompatibleWithPreviousDependencies()) {
            for (int i = 0; i < dependencyStates.size(); i++) {
                final DependencyState state = dependencyStates.get(i);
                if (state.stamp() != previousDependencyStates.get(i).stamp()) {
                    dependenciesWithSameApi.add(state.path());
                }
            }
            return incompleteRebuild();
        }
        StringBuilder causeOfRebuild = causeOfRebuild("some dependencies changed", showCompilationChanges);
        if (showCompilationChanges) {
            final var previous = new LinkedHashMap<String, DependencyState>();
            previousDependencyStates.forEach((state) -> previous.put(state.path(), state));
            for (DependencyState state : dependencyStates) {
                final DependencyState old = previous.remove(state.path());
                if (old == null || !state.isCompatibleWith(old)) {
                    causeOfRebuild
                            .append(System.lineSeparator())
                            .append(old == null ? "  + " : "    ")
                            .append(state.path());
                }
            }
            for (String removed : previous.keySet()) {
                causeOfRebuild.append(System.lineSeparator()).append("  - ").append(removed);
            }
        }
        return causeOfRebuild.toString();
    }

    /**
     * {@return whether the dependencies are the same, in the same order, or differ only in ways
     * which have no effect on their API}
     */
    private boolean isCompatibleWithPreviousDependencies() {
        if (dependencyStates.size() != previousDependencyStates.size()) {
            return false;
        }
        for (int i = 0; i < dependencyStates.size(); i++) {
            if (!dependencyStates.get(i).isCompatibleWith(previousDependencyStates.get(i))) {
                return false;
            }
        }
        return true;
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
            try {
                loadCache();
            } catch (IOException e) {
                return causeOfRebuild(e);
            }
        }
        if (optionsHash == previousOptionsHash) {
            return incompleteRebuild();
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
     * Prepares a message saying because of which exception a full rebuild is done.
     *
     * @param cause the cause of the rebuild
     * @return a message giving the rebuild cause
     */
    private static String causeOfRebuild(IOException cause) {
        if (cause instanceof NoSuchFileException) {
            return "Compiling all files.";
        }
        return causeOfRebuild("information about the previous build cannot be read", true)
                .append(System.lineSeparator())
                .append(cause)
                .toString();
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
     * Detects whether the constants or the annotation types declared by the recompiled sources have changed.
     * The sources that use them cannot all be found by bytecode analysis, so everything needs to be rebuilt.
     * This method should be invoked after the compilation of {@link #getModifiedSources()},
     * because the value of a constant is known only after compilation, and before {@link #writeCache()}.
     *
     * <p>If the compilation failed, the new values are unknown. The error may be caused by a class file compiled
     * with the old value of a constant, so this method assumes that all constants in modified sources changed.</p>
     *
     * @param success whether the compilation succeeded
     * @return {@code null} if the project does not need to be rebuilt, otherwise a message saying why to rebuild
     * @throws IOException if an error occurred while reading a class file
     */
    public String constantChanges(final boolean success) throws IOException {
        final List<SourceFile> modified = getModifiedSources();
        final var graph = new DependencyGraphBuilder(modified);
        for (SourceFile source : modified) {
            final CachedSourceInfo info = previousSources.get(source.file);
            if (info != null) {
                final byte[] previous = info.constantsHash;
                byte[] current = DependencyGraphBuilder.NO_CONSTANTS;
                if (success && !source.outputFilesNotExist()) {
                    graph.dependencies(source);
                    current = graph.constantsHash();
                }
                if (!Arrays.equals(previous, current)) {
                    return causeOfRebuild("a source file declaring constants or annotations changed", false)
                            .toString();
                }
            }
        }
        return null;
    }

    /**
     * Deletes the files generated by the previous build from the given source files.
     * This method should be invoked before the compilation of these files. Otherwise, if a source file does not declare
     * a class anymore, the old class file would stay in the output directory and the compiler could still use it.
     * This method does nothing for the source files which are not in the cache.
     *
     * @param sources the source files which will be compiled
     * @throws IOException if an error occurred while deleting a file
     */
    public void deletePreviousOutputFiles(final Collection<SourceFile> sources) throws IOException {
        for (SourceFile source : sources) {
            final CachedSourceInfo previous = previousSources.get(source.file);
            if (previous != null) {
                previous.deleteClassFiles(source.file);
            }
        }
    }

    /**
     * Checks whether a class which may be used by other source files has not been generated again.
     * This check is needed only if the users of that class are unknown because the bytecode cannot be analyzed.
     * Otherwise, the users have been compiled together with the source file which declared the class.
     * This method should be invoked after the compilation of {@link #getModifiedSources()}, which must have been
     * preceded by a call to {@link #deletePreviousOutputFiles(Collection)}. It should be invoked even if the
     * compilation failed, because the error may be in an old class file which uses the missing class.
     *
     * @return {@code null} if the project does not need to be rebuilt, otherwise a message saying why to rebuild
     */
    public String removedClasses() {
        if (!BytecodeAnalyzer.isSupported()) {
            for (SourceFile source : getModifiedSources()) {
                final CachedSourceInfo previous = previousSources.get(source.file);
                if (previous != null && !previous.outputless) {
                    for (Path output : previous.getOutputFiles(source.file)) {
                        if (Files.notExists(output)
                                && !LOCAL_CLASS
                                        .matcher(output.getFileName().toString())
                                        .find()) {
                            return causeOfRebuild("a class of a modified source file was not generated again", false)
                                    .toString();
                        }
                    }
                }
            }
        }
        return null;
    }

    /**
     * Adds the name of the given source file, without extension, if it can be the name of a class.
     * For example, {@code package-info.java} is ignored.
     */
    private static void addIdentifier(final Path sourceFile, final Set<String> addTo) {
        final String filename = sourceFile.getFileName().toString();
        final int extension = filename.lastIndexOf('.');
        final String name = (extension >= 0) ? filename.substring(0, extension) : filename;
        if (SourceVersion.isIdentifier(name)) {
            addTo.add(name);
        }
    }

    /**
     * Marks as modified the source files which may use a class having the simple name of a new class.
     * The new class may hide the class which was used by the previous compilation. For example, it may hide
     * a class imported on demand, a class for an older Java release, or a main class if compiling the tests.
     * These source files do not depend on the new class in the dependency graph of the previous build.
     *
     * @param classNames simple names. A source file is marked if it contains at least one name of each set
     * @return whether at least one source file has been marked by this method
     * @throws IOException if an error occurred while reading a file
     */
    @SafeVarargs
    private boolean markUsersOf(final Set<String>... classNames) throws IOException {
        boolean found = false;
        if (Stream.of(classNames).noneMatch(Set::isEmpty)) {
            final List<ClassNameFinder> finders =
                    Stream.of(classNames).map(ClassNameFinder::new).toList();
            for (SourceFile source : sourceFiles) {
                if (!source.isNewOrModified) {
                    boolean isUser = true;
                    for (ClassNameFinder finder : finders) {
                        isUser = isUser && finder.isUsedBy(source);
                    }
                    source.isNewOrModified = isUser;
                    found |= isUser;
                }
            }
        }
        return found;
    }

    /**
     * Checks whether the compiled source files declare new classes which may hide the classes used by other files.
     * The classes having the name of an added file have already been verified by {@link #inputFileTreeChanges()}.
     * This method is for the other classes, which are known only after the compilation.
     * It should be invoked after the compilation of {@link #getModifiedSources()}.
     *
     * @return {@code null} if the project does not need to be rebuilt, otherwise a message saying why to rebuild
     * @throws IOException if an error occurred while reading a file
     */
    public String addedClasses() throws IOException {
        final Set<Path> previousFiles = previousOutputFiles();
        final var topLevel = new HashSet<String>();
        final var nested = new HashMap<String, Set<String>>(); // Keys are the names of the enclosing classes.
        for (SourceFile source : getModifiedSources()) {
            final var verified = new HashSet<String>();
            if (!previousSources.containsKey(source.file) && !source.ignoreModification) {
                addIdentifier(source.file, verified);
            }
            for (Path output : source.getOutputFiles()) {
                if (previousFiles.contains(output)
                        || LOCAL_CLASS.matcher(output.getFileName().toString()).find()) {
                    continue;
                }
                final var names = new HashSet<String>();
                addIdentifier(output, names);
                names.removeAll(verified);
                for (String name : names) {
                    final int separator = name.lastIndexOf('$');
                    if (separator <= 0 || separator == name.length() - 1) {
                        topLevel.add(name);
                    } else {
                        final String enclosing = name.substring(0, separator);
                        nested.computeIfAbsent(
                                        enclosing.substring(enclosing.lastIndexOf('$') + 1), (key) -> new HashSet<>())
                                .add(name.substring(separator + 1));
                    }
                }
            }
        }
        boolean found = markUsersOf(topLevel);
        for (Map.Entry<String, Set<String>> entry : nested.entrySet()) {
            if (BytecodeAnalyzer.isSupported()) {
                // A nested class can be used by its simple name only if it is inherited or imported. The subclasses
                // have
                // been compiled with the enclosing class. Only an import on demand may be unknown to the graph.
                found |= markUsersOf(Set.of(entry.getKey()), entry.getValue());
            } else {
                found |= markUsersOf(entry.getValue());
            }
        }
        return found
                ? causeOfRebuild("an added class may hide another class of the same name", false)
                        .toString()
                : null;
    }

    /**
     * {@return the files generated by the previous build from the source files which still exist}
     */
    private Set<Path> previousOutputFiles() {
        final var files = new HashSet<Path>();
        for (Map.Entry<Path, CachedSourceInfo> entry : previousSources.entrySet()) {
            if (!entry.getValue().outputless) {
                files.addAll(entry.getValue().getOutputFiles(entry.getKey()));
            }
        }
        return files;
    }

    /**
     * Deletes the files written by a compilation which failed. The cache is not updated after a failure.
     * Therefore, the next build would not know that these files exist, for example if the source file is removed
     * in the meantime, or that an unmodified source file has been compiled with a class which does not exist anymore.
     *
     * @param sources the source files which were given to the compiler
     * @param partial whether only the modified source files were compiled. If {@code false}, the files which
     *        already existed in the previous build are kept because the next build will compile all source files
     * @throws IOException if an error occurred while deleting a file
     */
    public void deleteOutputFilesOfFailure(final Collection<SourceFile> sources, final boolean partial)
            throws IOException {
        final Set<Path> keep = partial ? Set.of() : previousOutputFiles();
        for (SourceFile source : sources) {
            for (Path output : source.getOutputFiles()) {
                if (!keep.contains(output)) {
                    Files.deleteIfExists(output);
                }
            }
        }
    }

    /**
     * Marks all source files as modified and returns them.
     * This method should be invoked when {@link #constantChanges(boolean)} returned a non-null value.
     *
     * @return all source files
     */
    public List<SourceFile> markAllSources() {
        sourceFiles.forEach(SourceFile::markForRecompilation);
        return sourceFiles;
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
