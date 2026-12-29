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

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;
import org.apache.maven.shared.utils.logging.MessageUtils;
import org.apache.maven.toolchain.Toolchain;
import org.apache.maven.toolchain.java.JavaToolchainImpl;
import org.codehaus.plexus.compiler.util.scan.SimpleSourceInclusionScanner;
import org.codehaus.plexus.compiler.util.scan.SourceInclusionScanner;
import org.codehaus.plexus.compiler.util.scan.StaleSourceScanner;
import org.codehaus.plexus.languages.java.jpms.JavaModuleDescriptor;
import org.codehaus.plexus.languages.java.jpms.LocationManager;
import org.codehaus.plexus.languages.java.jpms.ModuleNameSource;
import org.codehaus.plexus.languages.java.jpms.ResolvePathsRequest;
import org.codehaus.plexus.languages.java.jpms.ResolvePathsResult;
import org.codehaus.plexus.languages.java.version.JavaVersion;
import org.codehaus.plexus.util.StringUtils;

/**
 * Compiles application sources.
 * By default uses the <a href="https://docs.oracle.com/en/java/javase/17/docs/specs/man/javac.html">javac</a> compiler
 * of the JDK used to execute Maven. This can be overwritten through <a href="https://maven.apache.org/guides/mini/guide-using-toolchains.html">Toolchains</a>
 * or parameter {@link AbstractCompilerMojo#compilerId}.
 *
 * @author <a href="mailto:jason@maven.org">Jason van Zyl </a>
 * @since 2.0
 * @see <a href="https://docs.oracle.com/en/java/javase/17/docs/specs/man/javac.html">javac Command</a>
 */
@Mojo(
        name = "compile",
        defaultPhase = LifecyclePhase.COMPILE,
        threadSafe = true,
        requiresDependencyResolution = ResolutionScope.COMPILE)
public class CompilerMojo extends AbstractCompilerMojo {
    /**
     * The source directories containing the sources to be compiled.
     */
    @Parameter(defaultValue = "${project.compileSourceRoots}", required = true)
    private List<String> compileSourceRoots;

    /**
     * The directory for compiled classes.
     * <p>
     * This parameter should only be modified in special cases. One example is creating
     * a multi-release jar with a lower bytecode level (i.e. setting it to
     * {@code ${project.build.outputDirectory}/META-INF/versions/21} or similar) in an additional
     * execution.
     * <p>
     * When the required bytecode level is available though an installed JDK or toolchain,
     * it is recommended to use the {@code <release>} property
     * in conjunction with the ${multiReleaseOutput} parameter instead.
     */
    @Parameter(
            property = "maven.compiler.outputDirectory",
            defaultValue = "${project.build.outputDirectory}",
            required = true)
    private File outputDirectory;

    /**
     * Projects main artifact.
     *
     * @todo this is an export variable, really
     */
    @Parameter(defaultValue = "${project.artifact}", readonly = true, required = true)
    private Artifact projectArtifact;

    /**
     * A list of inclusion filters for the compiler.
     */
    @Parameter
    private Set<String> includes = new HashSet<>();

    /**
     * A list of exclusion filters for the compiler.
     * Excluding a source file only prevents the plugin from passing it explicitly to the compiler.
     * The compiler may still find it on the source path and generate a class file for it.
     * This can happen with {@code module-info.java}.
     *
     * @see AbstractCompilerMojo#implicit
     */
    @Parameter
    private Set<String> excludes = new HashSet<>();

    /**
     * A list of exclusion filters for the incremental calculation.
     * @since 3.11
     */
    @Parameter
    private Set<String> incrementalExcludes = new HashSet<>();

    /**
     * Specify where to place generated source files created by annotation processing. Only applies to JDK 1.6+
     *
     * @since 2.2
     */
    @Parameter(defaultValue = "${project.build.directory}/generated-sources/annotations")
    private File generatedSourcesDirectory;

    /**
     * Set this to {@code true} to bypass compilation of main sources. Its use is NOT RECOMMENDED, but quite convenient on
     * occasion.
     */
    @Parameter(property = "maven.main.skip")
    private boolean skipMain;

    @Parameter(defaultValue = "${project.compileClasspathElements}", readonly = true, required = true)
    private List<String> compilePath;

    /**
     * <p>
     * When set to {@code true}, the classes will be placed in <code>META-INF/versions/${release}</code> The release
     * value must be set, otherwise the plugin will fail.
     * </p>
     * <strong>Note: </strong> A jar is only a multirelease jar if <code>META-INF/MANIFEST.MF</code> contains
     * <code>Multi-Release: true</code>. You need to set this by configuring the <a href=
     * "https://maven.apache.org/plugins/maven-jar-plugin/examples/manifest-customization.html">maven-jar-plugin</a>.
     * This implies that you cannot test a multirelease jar using the outputDirectory.
     *
     * @since 3.7.1
     */
    @Parameter
    private boolean multiReleaseOutput;

    /**
     * When both {@link AbstractCompilerMojo#fork} and {@link AbstractCompilerMojo#debug} are enabled the commandline arguments used
     * will be dumped to this file.
     * @since 3.10.0
     */
    @Parameter(defaultValue = "javac")
    private String debugFileName;

    /**
     * The {@code --module-version} argument for the Java compiler.
     * This is ignored if not applicable, e.g., in non-modular projects.
     *
     * @see <a href="https://docs.oracle.com/en/java/javase/17/docs/specs/man/javac.html#option-module-version">javac --module-version</a>
     * @since 3.14.0
     */
    @Parameter(property = "maven.compiler.moduleVersion", defaultValue = "${project.version}")
    private String moduleVersion;

    /**
     * Use the {@code --module-version} argument for the Java compiler.
     * This is ignored if not applicable, e.g., in non-modular projects.
     *
     * @see <a href="https://docs.oracle.com/en/java/javase/17/docs/specs/man/javac.html#option-module-version">javac --module-version</a>
     * @since 3.15.0
     */
    @Parameter(property = "maven.compiler.useModuleVersion", defaultValue = "true")
    private boolean useModuleVersion;

    final LocationManager locationManager = new LocationManager();

    private List<String> classpathElements;

    private List<String> modulepathElements;

    private Map<String, JavaModuleDescriptor> pathElements;

    @Override
    protected List<String> getCompileSourceRoots() {
        return compileSourceRoots;
    }

    @Override
    protected List<String> getClasspathElements() {
        return classpathElements;
    }

    @Override
    protected List<String> getModulepathElements() {
        return modulepathElements;
    }

    @Override
    protected Map<String, JavaModuleDescriptor> getPathElements() {
        return pathElements;
    }

    @Override
    protected File getOutputDirectory() {
        File dir;
        if (!multiReleaseOutput) {
            dir = outputDirectory;
        } else {
            dir = new File(outputDirectory, "META-INF/versions/" + release);
        }
        return dir;
    }

    @Override
    public void execute() throws MojoExecutionException, CompilationFailureException {
        if (skipMain) {
            getLog().info("Not compiling main sources");
            return;
        }

        if (multiReleaseOutput && release == null) {
            throw new MojoExecutionException("When using 'multiReleaseOutput' the release must be set");
        }

        super.execute();

        if (outputDirectory.isDirectory()) {
            File artifactFile = projectArtifact.getFile();
            if (artifactFile != null && !Objects.equals(artifactFile, outputDirectory)) {
                getLog().warn("Overwriting artifact's file from " + artifactFile + " to " + outputDirectory);
            }
            projectArtifact.setFile(outputDirectory);
        }
    }

    @Override
    protected Set<String> getIncludes() {
        return includes;
    }

    @Override
    protected Set<String> getExcludes() {
        return excludes;
    }

    @Override
    protected void preparePaths(Set<File> sourceFiles) {
        // assert compilePath != null;

        Optional<Path> moduleDeclaration = getModuleDeclaration(sourceFiles);
        List<File> projectOutputDirectories = getProjectOutputDirectories(getProject());

        if (moduleDeclaration.isPresent()) {
            // For now only allow named modules. Once we can create a graph with ASM we can specify exactly the modules
            // and we can detect if auto modules are used. In that case, MavenProject.setFile() should not be used, so
            // you cannot depend on this project and so it won't be distributed.

            modulepathElements = new ArrayList<>(compilePath.size());
            classpathElements = new ArrayList<>(compilePath.size());
            pathElements = new LinkedHashMap<>(compilePath.size());

            ResolvePathsResult<File> resolvePathsResult;
            try {
                Map<File, File> multiReleaseDependencyPatches = new LinkedHashMap<>();
                List<File> dependencyArtifacts = resolveMultiReleaseDependencies(
                        getCompileClasspathElements(getProject(), projectOutputDirectories),
                        projectOutputDirectories,
                        multiReleaseDependencyPatches);

                ResolvePathsRequest<File> request = ResolvePathsRequest.ofFiles(dependencyArtifacts)
                        .setIncludeStatic(true)
                        .setMainModuleDescriptor(moduleDeclaration.get().toFile());
                // Read multi-release dependencies for the version being compiled, not for the JDK running Maven
                String targetRelease = StringUtils.isNotEmpty(getRelease()) ? getRelease() : getTarget();
                if (StringUtils.isNotEmpty(targetRelease)) {
                    request.setTargetRelease(JavaVersion.parse(targetRelease));
                }

                Toolchain toolchain = getToolchain();
                if (toolchain instanceof JavaToolchainImpl) {
                    request.setJdkHome(new File(((JavaToolchainImpl) toolchain).getJavaHome()));
                }

                resolvePathsResult = locationManager.resolvePaths(request);

                for (Entry<File, Exception> pathException :
                        resolvePathsResult.getPathExceptions().entrySet()) {
                    Throwable cause = pathException.getValue();
                    while (cause.getCause() != null) {
                        cause = cause.getCause();
                    }
                    String fileName = pathException.getKey().getName();
                    getLog().warn("Can't extract module name from " + fileName + ": " + cause.getMessage());
                }

                JavaModuleDescriptor moduleDescriptor = resolvePathsResult.getMainModuleDescriptor();

                detectFilenameBasedAutomodules(resolvePathsResult, moduleDescriptor);

                for (Map.Entry<File, JavaModuleDescriptor> entry :
                        resolvePathsResult.getPathElements().entrySet()) {
                    pathElements.put(entry.getKey().getPath(), entry.getValue());
                }

                if (compilerArgs == null) {
                    compilerArgs = new ArrayList<>();
                }

                for (File file : resolvePathsResult.getClasspathElements()) {
                    classpathElements.add(file.getPath());
                }

                if (multiReleaseOutput) {
                    StringJoiner patchPath = new StringJoiner(PS);
                    for (File directory : projectOutputDirectories) {
                        patchPath.add(directory.getPath());
                    }
                    compilerArgs.add("--patch-module");
                    compilerArgs.add(moduleDescriptor.name() + '=' + patchPath);
                }

                for (File file : resolvePathsResult.getModulepathElements().keySet()) {
                    modulepathElements.add(file.getPath());
                }

                for (Map.Entry<File, File> patch : multiReleaseDependencyPatches.entrySet()) {
                    JavaModuleDescriptor dependencyDescriptor =
                            resolvePathsResult.getPathElements().get(patch.getKey());
                    if (dependencyDescriptor != null) {
                        compilerArgs.add("--patch-module");
                        compilerArgs.add(dependencyDescriptor.name()
                                + '='
                                + patch.getValue().getPath());
                    }
                }

                if (useModuleVersion) {
                    compilerArgs.add("--module-version");
                    compilerArgs.add(moduleVersion);
                }
            } catch (IOException e) {
                getLog().warn(e.getMessage());
            }
        } else {
            classpathElements = new ArrayList<>();
            for (File element : getCompileClasspathElements(getProject(), projectOutputDirectories)) {
                classpathElements.add(element.getPath());
            }
            modulepathElements = Collections.emptyList();
            pathElements = Collections.emptyMap();
        }
    }

    private void detectFilenameBasedAutomodules(
            final ResolvePathsResult<File> resolvePathsResult, final JavaModuleDescriptor moduleDescriptor) {
        List<String> automodulesDetected = new ArrayList<>();
        for (Entry<File, ModuleNameSource> entry :
                resolvePathsResult.getModulepathElements().entrySet()) {
            if (ModuleNameSource.FILENAME.equals(entry.getValue())) {
                automodulesDetected.add(entry.getKey().getName());
            }
        }

        if (!automodulesDetected.isEmpty()) {
            final String message = "Required filename-based automodules detected: "
                    + automodulesDetected + ". "
                    + "Please don't publish this project to a public artifact repository!";

            if (moduleDescriptor.exports().isEmpty()) {
                // application
                getLog().info(message);
            } else {
                // library
                writeBoxedWarning(message);
            }
        }
    }

    /**
     * Returns the project output directories visible to the current compilation. For a multi-release output, existing
     * earlier release directories are returned in descending order before the base output directory.
     */
    private List<File> getProjectOutputDirectories(MavenProject project) {
        File outputDirectory = new File(project.getBuild().getOutputDirectory());

        if (multiReleaseOutput) {
            return getProjectOutputDirectories(outputDirectory, getJavaMajorVersion(getRelease()) - 1);
        }

        return Collections.singletonList(outputDirectory);
    }

    private List<File> getCompileClasspathElements(MavenProject project, List<File> projectOutputDirectories) {
        List<File> list = new ArrayList<>(project.getArtifacts().size() + projectOutputDirectories.size());
        list.addAll(projectOutputDirectories);

        for (Artifact a : project.getArtifacts()) {
            if (a.getArtifactHandler().isAddedToClasspath()) {
                list.add(a.getFile());
            }
        }
        return list;
    }

    /**
     * Replaces exploded multi-release project outputs with the versioned directory containing their module descriptor.
     * The Java module system does not apply multi-release JAR lookup rules to directories, so a descriptor under
     * {@code META-INF/versions/<N>} is otherwise invisible when another reactor project is compiled before packaging.
     *
     * @param artifacts compile path entries, including this project's own output directories
     * @param projectOutputDirectories this project's outputs, which are already arranged for multi-release compilation
     */
    private List<File> resolveMultiReleaseDependencies(
            List<File> artifacts, List<File> projectOutputDirectories, Map<File, File> dependencyPatches) {
        String release = getRelease();
        if (release == null) {
            release = getSource();
        }
        if (release == null) {
            release = getTarget();
        }
        int releaseVersion =
                getJavaMajorVersion(release != null ? release : System.getProperty("java.specification.version"));
        List<File> resolved = new ArrayList<>(artifacts.size());
        for (File artifact : artifacts) {
            if (!projectOutputDirectories.contains(artifact)) {
                File moduleDirectory = findModuleDirectory(artifact, releaseVersion);
                if (moduleDirectory != null) {
                    dependencyPatches.put(moduleDirectory, artifact);
                    artifact = moduleDirectory;
                }
            }
            resolved.add(artifact);
        }
        return resolved;
    }

    /**
     * Finds the highest multi-release output directory with a module descriptor not newer than the current release.
     *
     * @return the matching directory, or {@code null} if the artifact is not an exploded multi-release module
     */
    private File findModuleDirectory(File artifact, int release) {
        if (!artifact.isDirectory() || new File(artifact, "module-info.class").isFile()) {
            return null;
        }
        File versionsDirectory = new File(artifact, "META-INF/versions");
        File[] versions = versionsDirectory.listFiles(File::isDirectory);
        if (versions == null) {
            return null;
        }
        File moduleDirectory = null;
        int moduleRelease = 0;
        for (File versionDirectory : versions) {
            int version;
            try {
                version = Integer.parseInt(versionDirectory.getName());
            } catch (NumberFormatException e) {
                continue;
            }
            if (version >= 9
                    && version <= release
                    && version > moduleRelease
                    && new File(versionDirectory, "module-info.class").isFile()) {
                moduleDirectory = versionDirectory;
                moduleRelease = version;
            }
        }
        return moduleDirectory;
    }

    @Override
    protected SourceInclusionScanner getSourceInclusionScanner(int staleMillis) {
        if (includes.isEmpty() && excludes.isEmpty() && incrementalExcludes.isEmpty()) {
            return new StaleSourceScanner(staleMillis);
        }

        if (includes.isEmpty()) {
            includes.add("**/*.java");
        }

        Set<String> excludesIncr = new HashSet<>(excludes);
        excludesIncr.addAll(this.incrementalExcludes);
        return new StaleSourceScanner(staleMillis, includes, excludesIncr);
    }

    @Override
    protected SourceInclusionScanner getSourceInclusionScanner(String inputFileEnding) {
        // it's not defined if we get the ending with or without the dot '.'
        String defaultIncludePattern = "**/*" + (inputFileEnding.startsWith(".") ? "" : ".") + inputFileEnding;

        if (includes.isEmpty()) {
            includes.add(defaultIncludePattern);
        }
        Set<String> excludesIncr = new HashSet<>(excludes);
        excludesIncr.addAll(excludesIncr);
        return new SimpleSourceInclusionScanner(includes, excludesIncr);
    }

    @Override
    protected String getSource() {
        return source;
    }

    @Override
    protected String getTarget() {
        return target;
    }

    @Override
    protected String getRelease() {
        return release;
    }

    @Override
    protected String getCompilerArgument() {
        return compilerArgument;
    }

    @SuppressWarnings("deprecation")
    @Override
    protected Map<String, String> getCompilerArguments() {
        return compilerArguments;
    }

    @Override
    protected File getGeneratedSourcesDirectory() {
        return generatedSourcesDirectory;
    }

    @Override
    protected String getDebugFileName() {
        return debugFileName;
    }

    private void writeBoxedWarning(String message) {
        String line = StringUtils.repeat("*", message.length() + 4);
        getLog().warn(line);
        getLog().warn("* " + MessageUtils.buffer().strong(message) + " *");
        getLog().warn(line);
    }
}
