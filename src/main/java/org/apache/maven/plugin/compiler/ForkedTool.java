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
import javax.tools.DiagnosticListener;
import javax.tools.JavaFileObject;
import javax.tools.OptionChecker;
import javax.tools.StandardJavaFileManager;
import javax.tools.Tool;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Base class of tool executed by invoking a command-line tool.
 *
 * @author Martin Desruisseaux
 */
class ForkedTool implements Tool, OptionChecker {
    /**
     * The version reported by javac, including the legacy 1.x and early-access forms.
     * Match a whole line prefix because launcher messages may precede the version.
     */
    private static final Pattern JAVAC_VERSION = Pattern.compile("(?m)^javac[ \t]+(?:1\\.)?(\\d+)(?=[.\\-+_\\s]|$)");

    /**
     * The directory to run the compiler from, or {@code null} if none.
     */
    private final Path basedir;

    /**
     * The executable of the compiler to use.
     */
    private final String executable;

    /**
     * The file where to dump the command line, or {@code null} if none.
     */
    private final Path debugFilePath;

    /**
     * Whether to write the {@code target/javac.sh} file even on successful compilation.
     */
    private final boolean verbose;

    /**
     * Creates a new forked compiler.
     *
     * @param  mojo  the MOJO from which to get the configuration
     */
    ForkedTool(final AbstractCompilerMojo mojo) {
        basedir = mojo.basedir;
        executable = Objects.requireNonNull(mojo.executable);
        debugFilePath = mojo.getDebugFilePath();
        verbose = mojo.shouldWriteDebugFile();
    }

    /**
     * Returns the name of this tool.
     */
    @Override
    public String name() {
        return executable;
    }

    /**
     * Unconditionally returns -1, meaning that the given option is unsupported.
     * This implementation actually knows nothing about which options are supported.
     * Callers should ignore the return value.
     *
     * @param option ignored
     * @return -1
     */
    @Override
    public int isSupportedOption(String option) {
        return -1;
    }

    /**
     * Returns the latest source version that can be represented by the running JVM's enumeration.
     * Version comparisons that may involve a later compiler must use {@link #getFeatureVersion()} instead.
     */
    @Override
    public Set<SourceVersion> getSourceVersions() {
        int feature = getFeatureVersion();
        SourceVersion latest = SourceVersion.latestSupported();
        return Set.of(feature > 0 && feature < latest.ordinal() ? SourceVersion.values()[feature] : latest);
    }

    /**
     * Returns the feature version of the selected executable, or zero if it cannot be determined.
     * Use the same command and working directory as a compilation and accept stderr, as used by older javac versions.
     * A wrapper or an alternative compiler may not understand the version option; do not fail compilation in that case.
     */
    final int getFeatureVersion() {
        Process process = null;
        try {
            ProcessBuilder command = builder();
            command.command().add("-version");
            process = command.redirectErrorStream(true).start();
            try (InputStream output = process.getInputStream()) {
                // A version response is small; bound the wait in case a custom executable does not support the option.
                if (process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0) {
                    return parseFeatureVersion(new String(output.readAllBytes(), StandardCharsets.UTF_8));
                }
            }
        } catch (IOException e) {
            // Let the actual compilation report an error if the executable cannot be started.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CompilationFailureException("Interrupted while determining the compiler version.", e);
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
        return 0;
    }

    /**
     * Returns the feature version from a javac version response, or zero if it is not recognised.
     */
    static int parseFeatureVersion(String output) {
        var matcher = JAVAC_VERSION.matcher(output);
        if (matcher.find()) {
            try {
                return Integer.parseInt(matcher.group(1));
            } catch (NumberFormatException e) {
                // Not a recognised feature version.
            }
        }
        return 0;
    }

    /**
     * Returns a new instance of the object holding a collection of files to compile.
     */
    public StandardJavaFileManager getStandardFileManager(
            DiagnosticListener<? super JavaFileObject> diagnosticListener, Locale locale, Charset encoding) {
        return new ForkedToolSources(encoding);
    }

    /**
     * Creates a process builder without starting the process.
     * Callers can complete the builder configuration, then start the process.
     */
    private ProcessBuilder builder() {
        var builder = new ProcessBuilder(executable);
        if (basedir != null) {
            builder.directory(basedir.toFile());
        }
        return builder;
    }

    /**
     * Executes the command and waits for its completion.
     *
     * @param out where to send additional compiler output
     * @param fileManager the dependencies (JAR files)
     * @param options the tool options
     * @param compilationUnits the source files to process
     * @return whether the operation succeeded
     * @throws IOException if an I/O error occurred when starting the process
     */
    final boolean run(
            Writer out,
            ForkedToolSources fileManager,
            Iterable<String> options,
            Iterable<? extends JavaFileObject> compilationUnits)
            throws IOException {
        ProcessBuilder builder = builder();
        List<String> command = builder.command();
        for (String option : options) {
            command.add(option);
        }
        fileManager.addAllLocations(command);
        for (JavaFileObject source : compilationUnits) {
            Path path = fileManager.asPath(source);
            if (basedir != null) {
                try {
                    path = basedir.relativize(path);
                } catch (IllegalArgumentException e) {
                    // Ignore, keep the absolute path.
                }
            }
            command.add(path.toString());
        }
        File output = File.createTempFile("javac", null);
        try {
            var dest = ProcessBuilder.Redirect.appendTo(output);
            builder.redirectError(dest);
            builder.redirectOutput(dest);
            return start(builder, out) == 0;
        } finally {
            /*
             * Need to use the native encoding because it is the encoding used by the native process.
             * This is not necessarily the default encoding of the JVM, which is "file.encoding".
             * This property is available since Java 17.
             */
            String cs = System.getProperty("native.encoding");
            out.append(Files.readString(output.toPath(), Charset.forName(cs)));
            output.delete();
        }
    }

    /**
     * Runs the tool with the given arguments.
     * This method is implemented as a matter of principle but should not be invoked.
     */
    @Override
    public int run(InputStream in, OutputStream out, OutputStream err, String... arguments) {
        ProcessBuilder builder = builder();
        builder.command().addAll(Arrays.asList(arguments));
        try {
            return start(builder, System.err);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Starts the process and waits for its completion.
     * If the process fails and a debug file has been specified, writes the command in that file.
     *
     * @param builder builder of the process to start
     * @param out where to send additional compiler output
     * @return the exit value of the process
     */
    private int start(ProcessBuilder builder, Appendable out) throws IOException {
        Process process = builder.start();
        int status;
        try {
            status = process.waitFor();
        } catch (InterruptedException e) {
            out.append("Compilation has been interrupted by " + e).append(System.lineSeparator());
            process.destroy();
            status = 1;
        }
        if ((status != 0 || verbose) && debugFilePath != null) {
            // Use the path separator as a way to identify the operating system.
            final boolean windows = File.separatorChar == '\\';
            String filename = debugFilePath.getFileName().toString();
            filename = filename.substring(0, filename.lastIndexOf('.') + 1);
            filename += windows ? "bat" : "sh";
            boolean more = false;
            try (BufferedWriter debugFile = Files.newBufferedWriter(debugFilePath.resolveSibling(filename))) {
                if (basedir != null) {
                    debugFile.write(windows ? "chdir " : "cd ");
                    debugFile.write(basedir.toString());
                    debugFile.newLine();
                }
                for (String cmd : builder.command()) {
                    if (more) {
                        debugFile.append(' ');
                    }
                    debugFile.append(quote(cmd));
                    more = true;
                }
                debugFile.newLine();
            }
        }
        return status;
    }

    /**
     * Quotes a command-line element for the debug script if it contains a space,
     * as the default executable does on Windows ({@code C:\Program Files\...}).
     *
     * @param arg the command-line element
     * @return the element, in double quotes if it contains a space
     */
    static String quote(String arg) {
        return arg.indexOf(' ') >= 0 ? '"' + arg + '"' : arg;
    }
}
