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

import javax.lang.model.SourceVersion;
import javax.tools.DiagnosticCollector;
import javax.tools.DiagnosticListener;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;

import java.io.Closeable;
import java.io.IOException;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.Charset;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.apache.maven.api.JavaPathType;
import org.apache.maven.api.PathType;
import org.apache.maven.api.plugin.Log;
import org.apache.maven.api.plugin.MojoException;
import org.apache.maven.api.services.DependencyResolverResult;
import org.apache.maven.api.services.MavenException;
import org.apache.maven.plugin.compiler.incremental.IncrementalBuild;
import org.apache.maven.plugin.compiler.incremental.IncrementalBuildException;
import org.apache.maven.plugin.compiler.incremental.OutputFileRecorder;
import org.apache.maven.plugin.compiler.incremental.RebuildStrategy;

/**
 * A task which configures and executes a Java tool such as the Java compiler.
 * This class takes a snapshot of the information provided in the <abbr>MOJO</abbr>.
 * Then, it collects additional information such as the source files and the dependencies.
 * The set of source files to compile can optionally be filtered for keeping only the files
 * that changed since the last build with the {@linkplain #applyIncrementalBuild incremental build}.
 *
 * <h2>Thread safety</h2>
 * This class is not thread-safe. However, it is independent of the {@link AbstractCompilerMojo} instance
 * given in argument to the constructor and to the {@linkplain #applyIncrementalBuild incremental build}.
 * After all methods with an {@link AbstractCompilerMojo} argument have been invoked, {@code ToolExecutor}
 * can safety be used in a background thread for launching the compilation (but must still be used by only
 * only thread at a time).
 *
 * @author Martin Desruisseaux
 */
public class ToolExecutor {
    /**
     * The locale for diagnostics, or {@code null} for the platform default.
     */
    private static final Locale LOCALE = null;

    /**
     * The character encoding of source files, or {@code null} for the platform default encoding.
     *
     * @see AbstractCompilerMojo#encoding
     */
    protected final Charset encoding;

    /**
     * The root directories of the Java source files to compile, excluding empty directories.
     * The list needs to be modifiable for allowing the addition of generated source directories.
     *
     * @see AbstractCompilerMojo#compileSourceRoots
     */
    final List<SourceDirectory> sourceDirectories;

    /**
     * The directories where to write generated source files.
     * This set is either empty or a singleton.
     *
     * @see AbstractCompilerMojo#proc
     * @see StandardLocation#SOURCE_OUTPUT
     */
    protected final Set<Path> generatedSourceDirectories;

    /**
     * All source files to compile. May include files for many Java modules and many Java releases.
     * When the compilation will be executed, those files will be grouped in compilation units where
     * each unit will be the source files for one particular Java release.
     *
     * @see StandardLocation#SOURCE_PATH
     * @see StandardLocation#MODULE_SOURCE_PATH
     */
    List<SourceFile> sourceFiles;

    /**
     * Whether the project contains or is assumed to contain a {@code module-info.java} file.
     * If the user specified explicitly whether the project is a modular or a classpath JAR,
     * then this flag is set to the user's specification without verification.
     * Otherwise, this flag is determined by scanning the list of source files.
     */
    protected final boolean hasModuleDeclaration;

    /**
     * How the source code of the project is organized, or {@code null} if not yet determined.
     * <a href="https://docs.oracle.com/en/java/javase/25/docs/specs/man/javac.html#directory-hierarchies">Directory
     * hierarchies</a> are <i>package hierarchy</i>, <i>module hierarchy</i> and <i>module source hierarchy</i>, but
     * for the purpose of the compiler plugin we do not distinguish between the two latter.
     *
     * @see #determineDirectoryHierarchy(Collection)
     */
    private DirectoryHierarchy directoryHierarchy;

    /**
     * The result of resolving the dependencies, or {@code null} if not available or not needed.
     * For example, this field may be null if the constructor found no file to compile,
     * so there is no need to fetch dependencies.
     */
    final DependencyResolverResult dependencyResolution;

    /**
     * All dependencies grouped by the path types where to place them, together with the modules to patch.
     * The path type can be the class-path, module-path, annotation processor path, patched path, <i>etc.</i>
     * Some path types include a module name.
     *
     * <h4>Modifications during the build of multi-release project</h4>
     * When building a multi-release project, values associated to {@code --class-path}, {@code --module-path}
     * or {@code --patch-module} options are modified every time that {@code ToolExecutor} compiles for a new
     * Java release. The output directories for the previous Java releases are inserted as the first elements
     * of their lists, or new entries are created if no list existed previously for an option.
     *
     * @see #dependencies(PathType)
     * @see #prependDependency(PathType, Path)
     */
    private final Map<PathType, Collection<Path>> dependencies;

    /**
     * The destination directory (or class output directory) for class files.
     * This directory will be given to the {@code -d} Java compiler option
     * when compiling the classes for the base Java release.
     *
     * @see AbstractCompilerMojo#getOutputDirectory()
     */
    protected final Path outputDirectory;

    /**
     * Configuration of the incremental compilation.
     *
     * @see AbstractCompilerMojo#rebuildStrategy
     * @see AbstractCompilerMojo#useIncrementalCompilation
     */
    private final EnumSet<RebuildStrategy> incrementalBuildConfig;

    /**
     * The incremental build to save if the build succeed.
     * In case of failure, the cached information will be unchanged.
     */
    private IncrementalBuild incrementalBuild;

    /**
     * Whether only a subset of the files will be compiled. This flag can be {@code true} only when
     * incremental build is enabled and detected that some files do not need to be recompiled.
     */
    private boolean isPartialBuild;

    /**
     * Whether a compilation error causes the build to fail. If {@code false}, the class files
     * which were written before the error are kept because the build will continue with them.
     */
    private final boolean failOnError;

    /**
     * Where to send the compilation warning (never {@code null}). If a null value was specified
     * to the constructor, then this listener sends the warnings to the Maven {@linkplain #logger}.
     */
    protected final DiagnosticListener<? super JavaFileObject> listener;

    /**
     * The Maven logger for reporting information or warnings to the user.
     * Used for messages emitted directly by the Maven compiler plugin.
     * Not necessarily used for messages emitted by the Java compiler.
     *
     * <h4>Thread safety</h4>
     * This logger should be thread-safe if this {@code ToolExecutor} is executed in a background thread.
     *
     * @see AbstractCompilerMojo#logger
     */
    protected final Log logger;

    /**
     * The sources to write in the {@code target/javac.args} debug files.
     * This list contains only the sources for which the compiler has been executed, successfully or not.
     * If a compilation error occurred, the last element in the list contains the sources where the error occurred.
     */
    final List<SourcesForRelease> sourcesForDebugFile;

    /**
     * Creates a new task by taking a snapshot of the current configuration of the given <abbr>MOJO</abbr>.
     * This constructor creates the {@linkplain #outputDirectory output directory} if it does not already exist.
     *
     * @param mojo the <abbr>MOJO</abbr> from which to take a snapshot
     * @param listener where to send compilation warnings, or {@code null} for the Maven logger
     * @throws MojoException if this constructor identifies an invalid parameter in the <abbr>MOJO</abbr>
     * @throws IOException if an error occurred while creating the output directory or scanning the source directories
     * @throws MavenException if an error occurred while fetching dependencies
     *
     * @see AbstractCompilerMojo#createExecutor(DiagnosticListener)
     */
    @SuppressWarnings("deprecation")
    protected ToolExecutor(final AbstractCompilerMojo mojo, DiagnosticListener<? super JavaFileObject> listener)
            throws IOException {

        logger = mojo.logger;
        if (listener == null) {
            Path root = mojo.project.getRootDirectory();
            listener = new DiagnosticLogger(logger, mojo.messageBuilderFactory, LOCALE, root);
        }
        this.listener = listener;
        encoding = mojo.charset();
        failOnError = mojo.failOnError;
        incrementalBuildConfig = mojo.rebuildStrategyConfiguration();
        outputDirectory = Files.createDirectories(mojo.getOutputDirectory());
        sourceDirectories = mojo.getSourceDirectories(outputDirectory);
        dependencies = new LinkedHashMap<>();
        sourcesForDebugFile = new ArrayList<>();
        /*
         * Get the source files and whether they include or are assumed to include `module-info.java`.
         * Note that we perform this step after processing compiler arguments, because this block may
         * skip the build if there is no source code to compile. We want arguments to be verified first
         * in order to warn about possible configuration problems.
         */
        if (incrementalBuildConfig.contains(RebuildStrategy.MODULES)) {
            boolean hasNoFileMatchers = mojo.hasNoFileMatchers();
            for (SourceDirectory root : sourceDirectories) {
                if (root.moduleName == null) {
                    throw new IncrementalBuildException("The <rebuildStrategy> value can be \"modules\" "
                            + "only if all source directories are Java modules.");
                }
                hasNoFileMatchers &= root.includes.isEmpty() && root.excludes.isEmpty();
            }
            if (!hasNoFileMatchers) {
                throw new IncrementalBuildException("Include and exclude filters cannot be specified "
                        + "when <rebuildStrategy> is set to \"modules\".");
            }
            hasModuleDeclaration = true;
            sourceFiles = List.of();
        } else {
            /*
             * The order of the two next lines matter for initialization of `SourceDirectory.moduleInfo`.
             * This initialization is done indirectly when the walk invokes the `SourceFile` constructor,
             * which in turn invokes `SourceDirectory.visit(Path)`.
             */
            sourceFiles = new PathFilter(mojo).walkSourceFiles(sourceDirectories);
            hasModuleDeclaration = mojo.hasModuleDeclaration(sourceDirectories);
            if (sourceFiles.isEmpty()) {
                generatedSourceDirectories = Set.of();
                dependencyResolution = null;
                return;
            }
        }
        /*
         * Get the dependencies. If the module-path contains any automatic (filename-based)
         * dependency and the MOJO is compiling the main code, then a warning will be logged.
         */
        dependencyResolution = mojo.resolveDependencies(hasModuleDeclaration);
        if (dependencyResolution != null) {
            dependencies.putAll(dependencyResolution.getDispatchedPaths());
        }
        mojo.resolveProcessorPathEntries(dependencies);
        mojo.amendRebuildStrategy(incrementalBuildConfig, dependencies.keySet());
        generatedSourceDirectories = mojo.addGeneratedSourceDirectory(dependencies.keySet());
        copyDependencyValues();
    }

    /**
     * Copies all values of the dependency map in unmodifiable lists.
     * This is used for creating a snapshot of the current state of the dependency map.
     */
    private void copyDependencyValues() {
        dependencies.entrySet().forEach((entry) -> entry.setValue(List.copyOf(entry.getValue())));
    }

    /**
     * Returns the output directory of the main classes if they were compiled in a previous Maven phase.
     * This method shall always return {@code null} when compiling to main code. The return value can be
     * non-null only when compiling the test classes, in which case the returned path is the directory to
     * prepend to the class-path or module-path before to compile the classes managed by this executor.
     *
     * @return the directory to prepend to the class-path or module-path, or {@code null} if none
     */
    Path getOutputDirectoryOfPreviousPhase() {
        return null;
    }

    /**
     * Returns the directory of the classes compiled for the specified module.
     * If the project is multi-release, this method returns the directory for the base version.
     *
     * <p>This is normally a sub-directory of the same name as the module name.
     * However, when building tests for a project which is both multi-release and multi-module,
     * the directory may exist only for a target Java version higher than the base version.</p>
     *
     * @param outputDirectory the output directory which is the root of modules
     * @param moduleName the name of the module for which the class directory is desired
     * @return directories of classes for the given module
     */
    Path resolveModuleOutputDirectory(Path outputDirectory, String moduleName) {
        return outputDirectory.resolve(moduleName);
    }

    /**
     * Name of the module when using package hierarchy, or {@code null} if not applicable.
     * This is used for setting {@code --patch-module} option during compilation of tests.
     * This field is null in a class-path project or in a multi-module project.
     *
     * <p>This information is used for compatibility with the Maven 3 way to build a modular project.
     * It is recommended to use the {@code <sources>} element instead. We may remove this method in a
     * future version if we abandon compatibility with the Maven 3 way to build modular projects.</p>
     *
     * @deprecated Declare modules in {@code <source>} elements instead.
     */
    @Deprecated(since = "4.0.0")
    String moduleNameFromPackageHierarchy() {
        return null;
    }

    /**
     * {@return whether a release version is specified for all sources}
     */
    final boolean isReleaseSpecifiedForAll() {
        for (SourceDirectory source : sourceDirectories) {
            if (source.release == null) {
                return false;
            }
        }
        return true;
    }

    /**
     * Filters the source files to recompile, or cleans the output directory if everything should be rebuilt.
     * If the directory structure of the source files has changed since the last build,
     * or if a compiler option changed, or if a dependency changed,
     * then this method keeps all source files and cleans the {@linkplain #outputDirectory output directory}.
     * Otherwise, the source files that did not changed since the last build are removed from the list of sources
     * to compile. If all source files have been removed, then this method returns {@code false} for notifying the
     * caller that it can skip the build.
     *
     * <p>If this method is invoked many times, all invocations after the first one have no effect.</p>
     *
     * @param mojo the <abbr>MOJO</abbr> from which to take the incremental build configuration
     * @param configuration the options which should match the options used during the last build
     * @throws IOException if an error occurred while accessing the cache file or walking through the directory tree
     * @return whether there is at least one file to recompile
     */
    public boolean applyIncrementalBuild(final AbstractCompilerMojo mojo, final Options configuration)
            throws IOException {
        final boolean checkSources = incrementalBuildConfig.contains(RebuildStrategy.SOURCES);
        final boolean checkClasses = incrementalBuildConfig.contains(RebuildStrategy.CLASSES);
        final boolean checkDepends = incrementalBuildConfig.contains(RebuildStrategy.DEPENDENCIES);
        final boolean checkOptions = incrementalBuildConfig.contains(RebuildStrategy.OPTIONS);
        if (checkSources | checkClasses | checkDepends | checkOptions) {
            incrementalBuild = new IncrementalBuild(
                    sourceFiles,
                    checkSources,
                    mojo.mojoStatusPath,
                    mojo.staleMillis,
                    configuration,
                    incrementalBuildConfig,
                    mojo.showCompilationChanges);
            if (checkDepends) {
                // Needed even if everything is rebuilt, because the result is saved for the next build.
                // A forked compiler may be older than Java 23, in which case it runs processors by default.
                incrementalBuild.scanDependencies(
                        dependencies,
                        getOutputDirectoryOfPreviousPhase(),
                        outputDirectory,
                        mojo.fileExtensions,
                        !mojo.hasAnnotationProcessor(dependencies.keySet())
                                && (!mojo.fork || "none".equalsIgnoreCase(mojo.proc))
                                && !configuration.mayUseMoreThanApi());
            }
            String causeOfRebuild = null;
            if (checkSources) {
                // Should be first, because this method deletes output files of removed sources.
                causeOfRebuild = incrementalBuild.inputFileTreeChanges();
            }
            if (checkClasses && causeOfRebuild == null) {
                causeOfRebuild = incrementalBuild.markNewOrModifiedSources();
            }
            if (checkDepends && causeOfRebuild == null) {
                causeOfRebuild = incrementalBuild.dependencyChanges();
            }
            if (checkOptions && causeOfRebuild == null) {
                causeOfRebuild = incrementalBuild.optionChanges();
            }
            if (causeOfRebuild != null) {
                if (!sourceFiles.isEmpty()) { // Avoid misleading message such as "all sources changed".
                    logger.debug(causeOfRebuild);
                }
                incrementalBuild.markRebuildStarted();
            } else {
                for (String path : incrementalBuild.dependenciesWithSameApi()) {
                    logger.debug("The API of " + path + " did not change.");
                }
                isPartialBuild = true;
                sourceFiles = incrementalBuild.getModifiedSources();
                if (sourceFiles.stream().allMatch(SourceFile::isEmptyOrIgnorable)) {
                    if (checkDepends) {
                        incrementalBuild.saveDependencyStates();
                    }
                    incrementalBuildConfig.clear(); // Prevent this method to be executed twice.
                    logger.info("Nothing to compile - all classes are up to date.");
                    sourceFiles = List.of();
                    return false;
                } else {
                    int n = sourceFiles.size();
                    var sb = new StringBuilder("Compiling ").append(n).append(" modified source file");
                    if (n > 1) {
                        sb.append('s'); // Make plural.
                    }
                    sb.append('.');
                    if (incrementalBuild.showCompilationChanges) {
                        logger.info(sb);
                    } else {
                        logger.debug(sb);
                    }
                }
            }
            if (!incrementalBuild.useCache()) {
                incrementalBuild = null;
            }
        }
        incrementalBuildConfig.clear(); // Prevent this method to be executed twice.
        return true;
    }

    /**
     * {@return a modifiable collection of paths to all dependencies of the given type}
     * The returned collection is intentionally live: elements can be added or removed
     * from the collection for changing the state of this executor.
     *
     * @param  pathType  type of path for which to get the dependencies
     */
    protected Deque<Path> dependencies(PathType pathType) {
        return (Deque<Path>) dependencies.compute(pathType, (key, paths) -> {
            if (paths == null) {
                return new ArrayDeque<>();
            } else if (paths instanceof ArrayDeque<Path> deque) {
                return deque;
            } else {
                var copy = new ArrayDeque<Path>(paths.size() + 4); // Anticipate the addition of new elements.
                copy.addAll(paths);
                return copy;
            }
        });
    }

    /**
     * Dispatches sources and dependencies on the kind of paths determined by {@code DependencyResolver}.
     * The targets may be class-path, module-path, annotation processor class-path/module-path, <i>etc</i>.
     *
     * @param fileManager the file manager where to set the dependency paths
     */
    private void setDependencyPaths(final StandardJavaFileManager fileManager) throws IOException {
        final var unresolvedPaths = new ArrayList<Path>();
        if (isPartialBuild && !hasModuleDeclaration) {
            /*
             * For partial rebuild of non-modular project with no dependency, ensure that the class-path entry
             * exists even if empty in order to enter in the loop below. Otherwise `javac` would recompile all
             * files referenced by modified files. See the comment inside the loop for an explanation.
             */
            dependencies.putIfAbsent(JavaPathType.CLASSES, Set.of());
        }
        for (Map.Entry<PathType, Collection<Path>> entry : dependencies.entrySet()) {
            Collection<Path> paths = entry.getValue();
            PathType key = entry.getKey();
            if (key instanceof JavaPathType type) {
                /*
                 * Dependency to a JAR file (usually).
                 * Placed on: --class-path, --module-path.
                 */
                Optional<JavaFileManager.Location> location = type.location();
                if (location.isPresent()) { // Cannot use `Optional.ifPresent(…)` because of checked IOException.
                    var value = location.get();
                    if (value == StandardLocation.CLASS_PATH) {
                        if (isPartialBuild && !hasModuleDeclaration) {
                            /*
                             * From https://docs.oracle.com/en/java/javase/24/docs/specs/man/javac.html:
                             * "When compiling code for one or more modules, the class output directory will
                             * automatically be checked when searching for previously compiled classes.
                             * When not compiling for modules, for backwards compatibility, the directory is not
                             * automatically checked for previously compiled classes, and so it is recommended to
                             * specify the class output directory as one of the locations on the user class path,
                             * using the --class-path option or one of its alternate forms."
                             *
                             * It must be first, because in a full build the sources have precedence over the
                             * classes of the same name in the dependencies. Such classes are common with the
                             * `multiReleaseOutput` parameter, where the base version is a dependency.
                             */
                            final var outputFirst = new ArrayDeque<Path>(paths);
                            outputFirst.addFirst(outputDirectory);
                            paths = outputFirst;
                            entry.setValue(paths);
                        }
                    }
                    fileManager.setLocationFromPaths(value, paths);
                    continue;
                }
            } else if (key instanceof JavaPathType.Modular type) {
                /*
                 * Main code to be tested by the test classes. This is handled as a "dependency".
                 * Placed on: --patch-module-path.
                 */
                Optional<JavaFileManager.Location> location = type.rawType().location();
                if (location.isPresent()) {
                    fileManager.setLocationForModule(location.get(), type.moduleName(), paths);
                    continue;
                }
            }
            unresolvedPaths.addAll(paths);
        }
        if (!unresolvedPaths.isEmpty()) {
            var sb = new StringBuilder("Cannot determine where to place the following artifacts:");
            for (Path p : unresolvedPaths) {
                sb.append(System.lineSeparator()).append(" - ").append(p);
            }
            logger.warn(sb);
        }
    }

    /**
     * Inserts the given path as the first element of the list of paths of the given type.
     * The main purpose of this method is during the build of a multi-release project,
     * for adding the output directory of the code targeting the previous Java release
     * before to compile the code targeting the next Java release. In this context,
     * the {@code type} argument usually identifies a {@code --class-path},
     * {@code --module-path} or {@code --patch-module} option.
     *
     * @param  pathType type of path for which to add an element
     * @param  first the path to put first
     * @return the new paths for the given type, as a modifiable list
     */
    protected Deque<Path> prependDependency(final PathType pathType, final Path first) {
        Deque<Path> paths = dependencies(pathType);
        paths.addFirst(first);
        return paths;
    }

    /**
     * Ensures that the given value is non-null, replacing null values by the latest version.
     */
    private static SourceVersion nonNullOrLatest(SourceVersion release) {
        return (release != null) ? release : SourceVersion.latest();
    }

    /**
     * Groups all sources files first by Java release versions, then by module names.
     * The elements are sorted in the order of {@link SourceVersion} enumeration values,
     * with null version sorted last on the assumption that they will be for the latest
     * version supported by the runtime environment.
     *
     * @return the given sources grouped by Java release versions and module names
     */
    private Collection<SourcesForRelease> groupByReleaseAndModule() {
        var result = new EnumMap<SourceVersion, SourcesForRelease>(SourceVersion.class);
        for (SourceDirectory directory : sourceDirectories) {
            /*
             * We need an entry for every versions even if there is no source to compile for a version.
             * This is needed for configuring the classpath in a consistent way, for example with the
             * output directory of previous version even if we skipped the compilation of that version.
             */
            SourcesForRelease unit = result.computeIfAbsent(
                    nonNullOrLatest(directory.release),
                    (release) -> new SourcesForRelease(directory.release)); // Intentionally ignore the key.
            String moduleName = directory.moduleName;
            if (moduleName == null || moduleName.isBlank()) {
                moduleName = "";
            }
            unit.roots.computeIfAbsent(moduleName, (key) -> new LinkedHashSet<Path>());
        }
        for (SourceFile source : sourceFiles) {
            result.get(nonNullOrLatest(source.directory.release)).add(source);
        }
        return result.values();
    }

    /**
     * Checks if there are no sources to compile and handles that case.
     * When there are no sources, this method cleans up the output directory and logs a message.
     *
     * @return {@code true} if there are no sources to compile, {@code false} if there are sources
     * @throws IOException if an error occurred while deleting the empty output directory
     */
    private boolean noSourcesToCompile() throws IOException {
        sourcesForDebugFile.clear();
        if (sourceFiles.isEmpty()) {
            String message = "No sources to compile.";
            try {
                // The directory must exist since it was created in the constructor.
                Files.delete(outputDirectory);
            } catch (DirectoryNotEmptyException e) {
                message += " However, the output directory is not empty.";
            }
            logger.info(message);
            return true;
        }
        if (logger.isDebugEnabled()) {
            int n = sourceFiles.size();
            @SuppressWarnings("checkstyle:MagicNumber")
            var sb = new StringBuilder(n * 40).append("The source files to compile are:");
            for (SourceFile file : sourceFiles) {
                sb.append(System.lineSeparator()).append("    ").append(file);
            }
            logger.debug(sb);
        }
        return false;
    }

    /**
     * Determines the directory hierarchy by scanning all compilation units.
     * Also validates that there are no conflicting directory hierarchies
     * and performs the necessary remapping for Maven 3 compatibility.
     * This should be called once before processing any units.
     *
     * @param units all compilation units to scan
     * @throws CompilationFailureException if both explicit and detected module names are present
     */
    private void determineDirectoryHierarchy(final Collection<SourcesForRelease> units) {
        final String moduleNameFromPackageHierarchy = moduleNameFromPackageHierarchy();
        for (SourcesForRelease unit : units) {
            for (String moduleName : unit.roots.keySet()) {
                DirectoryHierarchy detected;
                if (moduleName.isEmpty()) {
                    if (moduleNameFromPackageHierarchy == null) {
                        detected = DirectoryHierarchy.PACKAGE;
                    } else {
                        detected = DirectoryHierarchy.PACKAGE_WITH_MODULE;
                    }
                } else {
                    if (moduleNameFromPackageHierarchy == null) {
                        detected = DirectoryHierarchy.MODULE_SOURCE;
                    } else {
                        // Mix of package hierarchy and module source hierarchy.
                        throw new CompilationFailureException(
                                "The \"%s\" module must be declared in a <module> element of <sources>."
                                        .formatted(moduleNameFromPackageHierarchy));
                    }
                }
                if (directoryHierarchy == null) {
                    directoryHierarchy = detected;
                } else if (directoryHierarchy != detected) {
                    throw new CompilationFailureException(
                            "Mix of %s and %s hierarchies.".formatted(directoryHierarchy, detected));
                }
            }
        }
        /*
         * The following adjustment is for the case when the project is a Java module, but nevertheless organized
         * in a package hierarchy instead of a module source hierarchy. Update the `unit.roots` map for compiling
         * the module as if module source hiearchy was used. It will require moving the output directory after
         * compilation, which is done by `ModuleDirectoryRemover`.
         */
        if (moduleNameFromPackageHierarchy != null) {
            for (SourcesForRelease unit : units) {
                Set<Path> paths = unit.roots.remove("");
                if (paths != null) {
                    unit.roots.put(moduleNameFromPackageHierarchy, paths);
                }
            }
        }
    }

    /**
     * Manager of class-path or module-paths specified to a {@link StandardJavaFileManager}.
     * This base class assumes {@link DirectoryHierarchy#PACKAGE}, and a subclass is defined
     * for the {@link DirectoryHierarchy#MODULE_SOURCE} case.
     */
    private class PathManager {
        /**
         * The file manager to configure for class-path or module-paths.
         */
        protected final StandardJavaFileManager fileManager;

        /**
         * The output directory of the previous compilation phase or version.
         * For test compilation, this is the main output directory.
         * For multi-release, this is the output of the previous Java version.
         */
        protected Path latestOutputDirectory;

        /**
         * Whether we are compiling a version after the base version.
         *
         * @see #markVersioned()
         */
        private boolean isVersioned;

        /**
         * Creates a new path manager for the given file manager.
         *
         * @param fileManager the file manager to configure for class-path or module-paths
         */
        protected PathManager(StandardJavaFileManager fileManager) {
            this.fileManager = fileManager;
            latestOutputDirectory = getOutputDirectoryOfPreviousPhase();
        }

        /**
         * Merges all the given sets into a single set. We use our own loop instead of streams
         * because the given collection should always contain exactly one {@code Set<Path>},
         * so we can return that set directly without copying its content in a new set.
         * The merge is a paranoiac safety as we could also throw an exception instead.
         */
        private static Set<Path> merge(final Collection<Set<Path>> directories) {
            Set<Path> allSources = Set.of();
            for (Set<Path> more : directories) {
                if (allSources.isEmpty()) {
                    allSources = more;
                } else {
                    // Should never happen, but merge anyway by safety.
                    allSources = new LinkedHashSet<>(allSources);
                    allSources.addAll(more);
                }
            }
            return allSources;
        }

        /**
         * Configures source directories for all roots in a compilation unit.
         * Also configures the class-path or module-paths with the output directories
         * of previous compilation units (if any).
         *
         * <h4>Default implementation</h4>
         * The default implementation configures source directories and class-path for package hierarchy
         * without {@code module-info}. Sub-classes need to override this method if the project is modular.
         *
         * @param roots map of module names to source paths
         * @param output the output directory of the compilation unit, which may not exist yet
         * @throws IOException if an error occurred while setting locations
         */
        protected void configureSourcePaths(final Map<String, Set<Path>> roots, final Path output) throws IOException {
            fileManager.setLocationFromPaths(StandardLocation.SOURCE_PATH, merge(roots.values()));

            // For multi-release builds, add previous version's output to class-path.
            if (latestOutputDirectory != null) {
                Deque<Path> paths = prependDependency(JavaPathType.CLASSES, latestOutputDirectory);
                /*
                 * In a partial build, the classes which are not recompiled are in the output directory of this unit.
                 * They must be before the previous output, which may contain other versions of the same classes.
                 * This is needed even if there is a module declaration, because it may be only in the base version.
                 */
                if (isPartialBuild && Files.isDirectory(output)) {
                    paths = prependDependency(JavaPathType.CLASSES, output);
                }
                fileManager.setLocationFromPaths(StandardLocation.CLASS_PATH, paths);
            }
        }

        /**
         * {@return the output directory for a compilation unit}
         * This method does not create the directory.
         *
         * @param unit the compilation unit
         */
        final Path getOutputDirectory(final SourcesForRelease unit) {
            return isVersioned
                    ? directoryHierarchy.outputDirectoryForReleases(outputDirectory, unit.release)
                    : outputDirectory;
        }

        /**
         * Sets up the output directory for a compilation unit.
         *
         * @param unit the compilation unit
         * @throws IOException if an error occurred while creating directories or setting locations
         */
        final void setupOutputDirectory(final SourcesForRelease unit) throws IOException {
            final Path outputForRelease = getOutputDirectory(unit);
            if (isVersioned) {
                Files.createDirectories(outputForRelease);
            }
            fileManager.setLocationFromPaths(StandardLocation.CLASS_OUTPUT, Set.of(outputForRelease));
            // Records that a compilation unit completed, updating the baseline for the next phase.
            latestOutputDirectory = outputForRelease;
            unit.outputForRelease = outputForRelease;
            sourcesForDebugFile.add(unit);
        }

        /**
         * Marks that subsequent iterations are for versions after the base version.
         */
        final void markVersioned() {
            isVersioned = true;
        }
    }

    /**
     * Manager of module-paths specified to a {@link StandardJavaFileManager}.
     * This subclass handles the {@link DirectoryHierarchy#MODULE_SOURCE} case.
     *
     * <h2>Implementation details</h2>
     * The fields in this class are used for patching, i.e. when compiling test classes or a non-base version
     * of a multi-release project. The output directory of the previous Java version needs to be added to the
     * class-path or module-path. However, in the case of a modular project, we can add to the module path only
     * once and all other additions must be done as patches.
     */
    private final class ModulePathManager extends PathManager {
        /**
         * Whether we can add output directories to the module-path.
         * For modular projects, we can only add to module-path once.
         * Subsequent additions must use {@code --patch-module}.
         */
        private boolean canAddOutputToModulePath;

        /**
         * Tracks modules from previous versions that may not be present in the current version.
         * Keys are module names, values indicate whether cleanup is needed.
         */
        private final Map<String, Boolean> modulesNotPresentInNewVersion;

        /**
         * Tracks how many source directories were added as patches per module.
         * Keys are module names, values are the count of source directories.
         * Used to remove these source entries and replace them with compiled output.
         *
         * <h4>Purpose</h4>
         * When patching a module, the source directories of the compilation unit are declared as a patch applied
         * over the output directories of previous compilation units. But after the compilation, if there are more
         * units to compile, we will need to replace the sources in {@code --patch-module} by the compilation output
         * before to declare the source directories of the next compilation unit.
         */
        private final Map<String, Integer> modulesWithSourcesAsPatches;

        /**
         * Creates a new path manager for the given file manager.
         *
         * @param fileManager  the  file manager to configure for class-path or module-paths
         */
        ModulePathManager(StandardJavaFileManager fileManager) {
            super(fileManager);
            canAddOutputToModulePath = true;
            modulesNotPresentInNewVersion = new LinkedHashMap<>();
            modulesWithSourcesAsPatches = new HashMap<>();
        }

        /**
         * Configures module source paths for all roots in a compilation unit.
         * If the project uses package hierarchy with a {@code module-info} file,
         * the module names in the keys of the {@code roots} map must have been resolved by
         * {@link #determineDirectoryHierarchy(Collection)} before to invoke this method.</p>
         *
         * <p>Configures also the {@code --patch-module} options for a module being compiled for
         * a newer Java version. The patch consists of (in order, highest priority first):</p>
         * <ol>
         *   <li>Current source paths (so the compiler sees the new version's sources).</li>
         *   <li>Output from previous Java version (compiled classes to inherit).</li>
         *   <li>Existing patch-module dependencies.</li>
         * </ol>
         *
         * @param roots map of module names to source paths
         * @param output ignored, because the compiler searches in the output directory of modules by itself
         * @throws IOException if an error occurred while setting locations
         */
        @Override
        protected void configureSourcePaths(final Map<String, Set<Path>> roots, final Path output) throws IOException {
            for (var entry : roots.entrySet()) {
                final String moduleName = entry.getKey();
                final Set<Path> sourcePaths = entry.getValue();
                fileManager.setLocationForModule(StandardLocation.MODULE_SOURCE_PATH, moduleName, sourcePaths);
                modulesNotPresentInNewVersion.put(moduleName, Boolean.FALSE);
                /*
                 * When compiling for the base Java version, the configuration for current module is finished.
                 * The remaining of this loop is executed only for target Java versions after the base version.
                 * In those cases, we need to add the paths to the classes compiled for the previous version.
                 * A non-modular project would always add the paths to the class-path. For a modular project,
                 * add the paths to the module-path only the first time. After, we need to use patch-module.
                 */
                if (latestOutputDirectory != null) {
                    if (canAddOutputToModulePath) {
                        canAddOutputToModulePath = false;
                        Deque<Path> paths = prependDependency(JavaPathType.MODULES, latestOutputDirectory);
                        fileManager.setLocationFromPaths(StandardLocation.MODULE_PATH, paths);
                    }
                    /*
                     * For a modular project, following block can be executed an arbitrary number of times
                     * We need to declare that the sources that we are compiling are for patching a module.
                     * But we also need to remember that these sources will need to be removed in the next
                     * iteration, because they will be replaced by the compiled classes (the above block).
                     */
                    final Deque<Path> paths = dependencies(JavaPathType.patchModule(moduleName));
                    removeFirsts(paths, modulesWithSourcesAsPatches.put(moduleName, sourcePaths.size()));
                    Path latestOutput = resolveModuleOutputDirectory(latestOutputDirectory, moduleName);
                    if (Files.exists(latestOutput)) {
                        paths.addFirst(latestOutput);
                    }
                    sourcePaths.forEach(paths::addFirst);
                    fileManager.setLocationForModule(StandardLocation.PATCH_MODULE_PATH, moduleName, paths);
                }
            }
            omitSourcelessModulesInNewVersion();
        }

        /**
         * Removes from compilation the modules that were present in previous version but not in the current version.
         * This clears the source paths and updates patch-module for leftover modules.
         * This method has no effect when compiling for the base Java version.
         *
         * @throws IOException if an error occurred while setting locations
         */
        private void omitSourcelessModulesInNewVersion() throws IOException {
            for (var iterator = modulesNotPresentInNewVersion.entrySet().iterator(); iterator.hasNext(); ) {
                final Map.Entry<String, Boolean> entry = iterator.next();
                if (entry.getValue()) {
                    String moduleName = entry.getKey();
                    Deque<Path> paths = dependencies(JavaPathType.patchModule(moduleName));
                    if (removeFirsts(paths, modulesWithSourcesAsPatches.remove(moduleName))) {
                        paths.addFirst(latestOutputDirectory.resolve(moduleName));
                    } else if (paths.isEmpty()) {
                        // Not sure why the following is needed, but it has been observed in real projects.
                        paths.add(outputDirectory.resolve(moduleName));
                    }
                    fileManager.setLocationForModule(StandardLocation.PATCH_MODULE_PATH, moduleName, paths);
                    fileManager.setLocationForModule(StandardLocation.MODULE_SOURCE_PATH, moduleName, Set.of());
                    iterator.remove();
                } else {
                    entry.setValue(Boolean.TRUE); // For compilation of next target version (if any).
                }
            }
        }

        /**
         * Removes the first <var>n</var> elements of the given collection.
         * This is used for removing {@code --patch-module} items that were added as source directories.
         * The callers should replace the removed items by the output directory of these source files.
         *
         * @param paths  the paths from which to remove the first elements
         * @param count  number of elements to remove, or {@code null} if none
         * @return whether at least one item has been removed
         */
        private static boolean removeFirsts(Deque<Path> paths, Integer count) {
            boolean changed = false;
            if (count != null) {
                for (int i = count; --i >= 0; ) {
                    changed |= (paths.removeFirst() != null);
                }
            }
            return changed;
        }
    }

    /**
     * Temporarily changes the output directory to the layout expected by the compiler, if different.
     * The returned object restores the final layout. It is closed after the compilation and before the output
     * files are analyzed, so that the cache of the incremental build contains the final paths.
     *
     * @return a handler for restoring the output directory, or {@code null} if there is nothing to restore
     * @throws IOException if an error occurred while moving a directory
     */
    Closeable useCompilerOutputLayout() throws IOException {
        return null;
    }

    /**
     * Runs the compilation task.
     *
     * @param compiler the compiler
     * @param configuration the options to give to the Java compiler
     * @param otherOutput where to write additional output from the compiler
     * @return whether the compilation succeeded
     * @throws IOException if an error occurred while reading or writing a file
     * @throws MojoException if the compilation failed for a reason identified by this method
     * @throws RuntimeException if any other kind of  error occurred
     */
    public boolean compile(JavaCompiler compiler, final Options configuration, final Writer otherOutput)
            throws IOException {

        if (noSourcesToCompile()) {
            return true;
        }
        if (incrementalBuild != null) {
            incrementalBuild.deletePreviousOutputFiles(sourceFiles);
        }
        final boolean success;
        if (isPartialBuild && IncrementalBuild.needOutputFileRecorder(incrementalBuild)) {
            success = compileModifiedSources(compiler, configuration, otherOutput);
        } else {
            success = compileSources(compiler, configuration, listener, otherOutput);
        }

        // Performs post-compilation tasks such as logging and writing incremental build cache.
        if (listener instanceof DiagnosticLogger diagnostic) {
            diagnostic.logSummary();
        }
        if (success && incrementalBuild != null) {
            incrementalBuild.writeCache();
            incrementalBuild = null;
        } else if (failOnError && IncrementalBuild.needOutputFileRecorder(incrementalBuild)) {
            incrementalBuild.deleteOutputFilesOfFailure(sourceFiles, isPartialBuild);
        }
        return success;
    }

    /**
     * Compiles the modified source files, then compiles all source files if it appears to be necessary.
     * The second compilation is needed if the value of a constant changed, because the bytecode of the classes
     * that use a constant contains a copy of its value without reference to the class declaring that constant.
     * It is also needed if a class was removed and the classes that use it are unknown.
     * Finally, it is needed if a class was added and may hide another class used by the other source files.
     * The messages of the first compilation are reported only if there is no second compilation.
     *
     * @param compiler the compiler
     * @param configuration the options to give to the Java compiler
     * @param otherOutput where to write additional output from the compiler
     * @return whether the compilation succeeded
     * @throws IOException if an error occurred while reading or writing a file
     */
    private boolean compileModifiedSources(
            final JavaCompiler compiler, final Options configuration, final Writer otherOutput) throws IOException {
        copyDependencyValues();
        final var originalDependencies = new LinkedHashMap<>(dependencies);
        final var diagnostics = new DiagnosticCollector<JavaFileObject>();
        final var output = new StringWriter();
        String causeOfRebuild = null;
        try {
            final boolean success = compileSources(compiler, configuration, diagnostics, output);
            causeOfRebuild = incrementalBuild.constantChanges(success);
            if (causeOfRebuild == null) {
                causeOfRebuild = incrementalBuild.removedClasses();
            }
            if (causeOfRebuild == null) {
                causeOfRebuild = incrementalBuild.addedClasses();
            }
            if (causeOfRebuild == null) {
                return success;
            }
        } finally {
            if (causeOfRebuild == null) { // Also executed if an exception was thrown.
                diagnostics.getDiagnostics().forEach(listener::report);
                otherOutput.write(output.toString());
            }
        }
        logger.debug(causeOfRebuild);
        incrementalBuild.markRebuildStarted();
        sourceFiles = incrementalBuild.markAllSources();
        isPartialBuild = false;
        dependencies.clear();
        dependencies.putAll(originalDependencies);
        sourcesForDebugFile.clear();
        return compileSources(compiler, configuration, listener, otherOutput);
    }

    /**
     * Compiles the current list of source files.
     *
     * @param compiler the compiler
     * @param configuration the options to give to the Java compiler
     * @param diagnosticListener where to send the compilation warnings and errors
     * @param otherOutput where to write additional output from the compiler
     * @return whether the compilation succeeded
     * @throws IOException if an error occurred while reading or writing a file
     */
    private boolean compileSources(
            JavaCompiler compiler,
            final Options configuration,
            final DiagnosticListener<? super JavaFileObject> diagnosticListener,
            final Writer otherOutput)
            throws IOException {

        // Determine project type once from all units before processing.
        final Collection<SourcesForRelease> units = groupByReleaseAndModule();
        determineDirectoryHierarchy(units);

        // Workaround for a `javax.tools` method which seems not yet supported on all compilers.
        if (WorkaroundForPatchModule.ENABLED && hasModuleDeclaration && !(compiler instanceof ForkedTool)) {
            compiler = new WorkaroundForPatchModule(compiler);
        }
        boolean success = true;
        try (Closeable layout = useCompilerOutputLayout();
                StandardJavaFileManager fileManager =
                        compiler.getStandardFileManager(diagnosticListener, LOCALE, encoding)) {
            setDependencyPaths(fileManager);
            if (!generatedSourceDirectories.isEmpty()) {
                fileManager.setLocationFromPaths(StandardLocation.SOURCE_OUTPUT, generatedSourceDirectories);
            }
            final PathManager pathManager =
                    switch (directoryHierarchy) {
                        case PACKAGE -> new PathManager(fileManager);
                        case PACKAGE_WITH_MODULE, MODULE_SOURCE -> new ModulePathManager(fileManager);
                    };

            final JavaFileManager recorder;
            if (IncrementalBuild.needOutputFileRecorder(incrementalBuild)) {
                if (compiler instanceof ForkedTool) {
                    throw new IncrementalBuildException(
                            "The \"sources\" " + "incremental build strategy is not supported with forked compiler.");
                }
                recorder = new OutputFileRecorder(fileManager, sourceFiles);
            } else {
                recorder = fileManager;
            }

            // Compile each release version in order (base version first for multi-release projects).
            for (final SourcesForRelease unit : units) {
                configuration.setRelease(unit.getReleaseString());
                pathManager.configureSourcePaths(unit.roots, pathManager.getOutputDirectory(unit));

                // Snapshot dependencies for debug file
                copyDependencyValues();
                unit.dependencySnapshot = new LinkedHashMap<>(dependencies);

                // Set up output directory and compile (only if there are files).
                pathManager.setupOutputDirectory(unit);

                // Compile the source files now.
                if (!unit.files.isEmpty()) {
                    Iterable<? extends JavaFileObject> sources = fileManager.getJavaFileObjectsFromPaths(unit.files);
                    JavaCompiler.CompilationTask task;
                    task = compiler.getTask(
                            otherOutput, recorder, diagnosticListener, configuration.options, null, sources);
                    if (recorder instanceof OutputFileRecorder r) {
                        r.listen(task);
                    }
                    success = task.call();
                    if (!success) {
                        break;
                    }
                }
                pathManager.markVersioned();
            }
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        return success;
    }
}
