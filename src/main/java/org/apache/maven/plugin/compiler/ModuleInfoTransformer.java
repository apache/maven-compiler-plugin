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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.logging.Log;
import org.codehaus.plexus.languages.java.version.JavaVersion;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ModuleVisitor;
import org.objectweb.asm.Opcodes;

/**
 * {@code module-info.class} bytecode transformer for
 * <a href="https://issues.apache.org/jira/browse/MCOMPILER-542">MCOMPILER-542</a> workaround to JDK before 22 issue
 * <a href="https://bugs.openjdk.org/browse/JDK-8318913">JDK-8318913</a>.
 *
 * @see <a href="https://issues.apache.org/jira/browse/MCOMPILER-542">MCOMPILER-542</a>
 * @see <a href="https://bugs.openjdk.org/browse/JDK-8318913">JDK-8318913</a>
 * @see <a href="https://github.com/jvm-repo-rebuild/module-info">module-info reproducer</a>
 */
final class ModuleInfoTransformer {

    private ModuleInfoTransformer() {}

    /**
     * Check if patch is useful: only when release is set to less than 22 and JDK used is less than 22 too.
     *
     * @param release javac release parameter
     * @param fork for compiler
     * @param compilerId the compiler id
     * @param outputTimestamp Reproducible Builds timestamp
     *
     * @return false if target release does not require the workaround patching
     */
    static boolean requireModuleInfoPatch(String release, boolean fork, String compilerId, String outputTimestamp) {
        if (release == null || release.isEmpty()) {
            // nothing to do: JDK behaviour did not change in JDK-8318913
            return false;
        }
        if (fork) {
            // using toolchain
            if (JavaVersion.parse(release).isAtLeast("22")) {
                // no need to patch: targeting JDK 22+
                return false;
            }
            // perhaps targeting an old release from a JDK 22+, then we could skip patch,
            // but we cannot easily know from toolchain
        } else {
            if ("javac".equals(compilerId) && JavaVersion.JAVA_VERSION.isAtLeast("22")) {
                // no need to patch: JDK 22+ used, consistent release already set
                return false;
            }
        }
        if (outputTimestamp == null // Sentinel value for reproducible build.
                || outputTimestamp.isEmpty()
                || (outputTimestamp.length() == 1 && !Character.isDigit(outputTimestamp.charAt(0)))) {
            // Reproducible Builds mode disabled: we can avoid the consistency patch, nobody cares about details
            return false;
        }

        return true;
    }

    /**
     * Patch module-info.class "requires" value.
     * Notice: this uses ASM bytecode transformer, that supports only past releases, not recent EA.
     * Use {@link #requireModuleInfoPatch(String, boolean, String, String)} to avoid recent JDK
     * patching that is not necessary and may not be supported by current ASM.
     *
     * @param outputDirectory where to find module-info.class
     * @param release the release value to set
     * @param log log
     * @throws MojoExecutionException if updating the file fails
     */
    static void patchModuleInfoRequires(File outputDirectory, String release, Log log) throws MojoExecutionException {
        Path moduleDescriptor = outputDirectory.toPath().resolve("module-info.class");
        if (Files.isRegularFile(moduleDescriptor)) {
            try {
                final byte[] descriptorOriginal = Files.readAllBytes(moduleDescriptor);
                final byte[] descriptorMod = transform(descriptorOriginal, release, log);
                if (descriptorMod != null) {
                    Files.write(moduleDescriptor, descriptorMod);
                }
            } catch (IOException ex) {
                throw new MojoExecutionException("Error reading or writing module-info.class", ex);
            }
        }
    }

    private static byte[] transform(byte[] originalBytecode, String javaVersion, Log log) {
        List<String> modulesModified = new ArrayList<>();
        Set<String> foundVersions = new HashSet<>();
        ClassReader reader = new ClassReader(originalBytecode);
        ClassWriter writer = new ClassWriter(0);

        ClassVisitor classVisitor = new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public ModuleVisitor visitModule(String name, int access, String version) {
                ModuleVisitor originalModuleVisitor = super.visitModule(name, access, version);
                return new ModuleVisitor(Opcodes.ASM9, originalModuleVisitor) {
                    @Override
                    public void visitRequire(String module, int access, String version) {
                        // Check if the module name matches the java/jdk modules
                        if (version != null && (module.startsWith("java.") || module.startsWith("jdk."))) {
                            // Patch the version from the java.* and jdk.* modules
                            // with the --release N version.
                            super.visitRequire(module, access, javaVersion);
                            foundVersions.add(version);
                            modulesModified.add(module);
                        } else {
                            // Keep the original require statement
                            super.visitRequire(module, access, version);
                        }
                    }
                };
            }
        };

        reader.accept(classVisitor, 0);

        if (modulesModified.isEmpty()) {
            return null;
        }

        log.info(String.format(
                "JDK < 22 JDK-8318913 workaround: patched module-info.class 'requires' version from %s to [%s] on %d JDK modules %s",
                foundVersions, javaVersion, modulesModified.size(), modulesModified));

        return writer.toByteArray();
    }
}
