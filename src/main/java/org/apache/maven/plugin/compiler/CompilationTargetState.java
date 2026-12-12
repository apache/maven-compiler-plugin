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
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.logging.Log;
import org.codehaus.plexus.compiler.CompilerConfiguration;

/** Remembers the source/target or release level of the last successful compiler execution. */
final class CompilationTargetState {
    private final Path stateFile;
    private final List<String> compilationTarget;
    private final Log log;

    CompilationTargetState(IncrementalBuildHelper helper, CompilerConfiguration configuration, Log log)
            throws MojoExecutionException {
        stateFile = helper.getMojoStatusDirectory().toPath().resolve("compilationTarget.lst");
        compilationTarget = configuration.getReleaseVersion() != null
                ? Collections.singletonList("release=" + configuration.getReleaseVersion())
                : Arrays.asList(
                        "source=" + configuration.getSourceVersion(), "target=" + configuration.getTargetVersion());
        this.log = log;
    }

    String changeCause() {
        return hasChanged() ? "changed compilation target" : null;
    }

    private boolean hasChanged() {
        if (!Files.isRegularFile(stateFile)) {
            return true;
        }
        try {
            return !Files.readAllLines(stateFile).equals(compilationTarget);
        } catch (IOException e) {
            log.warn("Error while reading compilation target: " + stateFile, e);
            return true;
        }
    }

    void record(boolean compilationSucceeded) {
        // A failed compilation must not become the baseline for a later build.
        if (!compilationSucceeded) {
            return;
        }
        try {
            Files.write(stateFile, compilationTarget);
        } catch (IOException e) {
            log.warn("Error while writing compilation target: " + stateFile, e);
        }
    }
}
