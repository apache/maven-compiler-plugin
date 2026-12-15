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

import org.apache.maven.plugin.logging.Log;
import org.apache.maven.toolchain.Toolchain;

/**
 * Finds the compiler executable in the toolchain selected for an execution.
 */
final class ToolchainExecutable {
    private ToolchainExecutable() {}

    /**
     * Returns the compiler executable of a toolchain, or {@code null} if the toolchain has none.
     * For {@code javac}, a missing executable means that the compiler does not come from the toolchain,
     * so this method says so. Other compilers, such as {@code eclipse}, are not tools of a JDK toolchain.
     *
     * @param tc the toolchain selected for this execution
     * @param compilerId the identifier of the compiler, used as the name of the tool
     * @param log where to warn
     * @return the path of the tool in the toolchain, or {@code null}
     */
    static String find(Toolchain tc, String compilerId, Log log) {
        String tool = tc.findTool(compilerId);
        if (tool == null && "javac".equals(compilerId)) {
            log.warn("Toolchain " + tc + " has no 'javac' executable, so the build compiles with the javac of"
                    + " the JDK that runs Maven (" + System.getProperty("java.home") + ") instead."
                    + " Check that the toolchain points at a JDK, not a JRE.");
        }
        return tool;
    }
}
