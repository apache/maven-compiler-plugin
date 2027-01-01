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

import java.io.IOException;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.classfile.constantpool.Utf8Entry;
import java.lang.constant.ClassDesc;
import java.lang.reflect.AccessFlag;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dependency analyze using the standard {@code java.lang.classfile} API, available since JDK 24.
 */
final class BytecodeAnalyzer {
    /**
     * Internal name of a class in a descriptor or in a signature, without the leading {@code 'L'}.
     */
    private static final Pattern CLASS_IN_DESCRIPTOR =
            Pattern.compile("L((?:[^;<>()\\[./:]++/)*+[^;<>()\\[./:]++)[;<]");

    /**
     * The dependency graph builder which needs to parse bytecodes
     */
    private final DependencyGraphBuilder builder;

    /**
     * The object to use for parsing class files.
     */
    private final ClassFile parser;

    /**
     * The dependencies found in the file being parsed.
     * This list is recycled for every new file to parse.
     */
    private final List<ClassDesc> dependencies;

    /**
     * Creates a new analyzer.
     *
     * @param builder the dependency graph builder which needs to parse bytecodes
     */
    BytecodeAnalyzer(final DependencyGraphBuilder builder) {
        this.builder = builder;
        parser = ClassFile.of(ClassFile.LineNumbersOption.DROP_LINE_NUMBERS);
        dependencies = new ArrayList<>();
    }

    /**
     * Returns whether bytecode analysis is supported.
     *
     * @return {@code true} for this release
     */
    static boolean isSupported() {
        return true;
    }

    /**
     * Returns whether the given class is anonymous.
     * A class is anonymous if the {@code InnerClasses} attribute contains an entry describing that class
     * without simple name. JVMS §4.7.6 requires {@code inner_name_index} to be zero if and only if the
     * class is anonymous. Synthetic classes such as {@code $SwitchMap$} holders are not anonymous.
     *
     * @param cm the class to check
     * @param className value of {@code cm.thisClass().asInternalName()}
     * @return whether the given class is anonymous
     */
    private static boolean isAnonymous(ClassModel cm, String className) {
        return cm.findAttribute(Attributes.innerClasses()).stream()
                .flatMap((attribute) -> attribute.classes().stream())
                .anyMatch((info) -> info.innerName().isEmpty()
                        && className.equals(info.innerClass().asInternalName()));
        // TODO: replace by the following on JDK25, with the `className` argument type set to ClassDesc:
        // info.innerName().isEmpty() && info.innerClass().matches(className));
    }

    /**
     * Analyzes the given class file bytes. The analysis result is saved by a
     * {@linkplain DependencyGraphBuilder#addClassAnalysis callback method}.
     *
     * @param file raw {@code .class} file to parse
     * @throws IOException if an error occurred while reading bytes from the file
     */
    void analyze(final Path file) throws IOException {
        final ClassModel cm = parser.parse(file);
        final ClassEntry tc = cm.thisClass();
        final ClassDesc symbol = tc.asSymbol();
        final String className = tc.asInternalName();
        if (isAnonymous(cm, className)) {
            // No other source can use this class, but this class can use other sources.
            builder.removeAnonymousClass(symbol);
        }
        /*
         * Scan the constant pool for all class references (fields, methods, parent types, etc.).
         * Types that appear only in the declaration of a field, method, record component or local variable,
         * as a type argument, or as an annotation, have no `ClassEntry`. They are found in the descriptors
         * and signatures, which are stored as UTF-8 entries. A string which looks like a descriptor
         * without being one is harmless, as it can only cause the recompilation of more files than needed.
         */
        for (PoolEntry entry : cm.constantPool()) {
            if (entry instanceof ClassEntry ce) {
                // TODO: replace by the following condition on JDK 25:
                //  !ce.matches(symbol)
                if (!className.equals(ce.asInternalName())) {
                    dependencies.add(ce.asSymbol());
                }
            } else if (entry instanceof Utf8Entry text) {
                final String value = text.stringValue();
                if (value.indexOf(';') > 0) {
                    final Matcher matcher = CLASS_IN_DESCRIPTOR.matcher(value);
                    while (matcher.find()) {
                        if (!className.equals(matcher.group(1))) {
                            dependencies.add(ClassDesc.ofInternalName(matcher.group(1)));
                        }
                    }
                }
            }
        }
        builder.addClassAnalysis(dependencies.toArray(ClassDesc[]::new));
        dependencies.clear();
        if (hasUntraceableUsages(cm)) {
            builder.setRebuildAllIfModified();
        }
    }

    /**
     * Returns whether the given class can be used by another class without leaving any trace in the bytecode.
     * This is the case of constants, because the compiler copies their values in the classes that use them.
     * This is also the case of annotations, because the compiler discards the ones on local variables
     * and the ones with source retention.
     *
     * <p>Some rare usages are not covered: a class used only in code eliminated by the compiler,
     * or only as an argument of a discarded annotation.</p>
     *
     * @param cm the class to check
     * @return whether the usages of the given class cannot all be found by bytecode analysis
     */
    private static boolean hasUntraceableUsages(final ClassModel cm) {
        if (cm.flags().has(AccessFlag.ANNOTATION)) {
            return true;
        }
        for (FieldModel field : cm.fields()) {
            if (!field.flags().has(AccessFlag.PRIVATE)
                    && field.findAttribute(Attributes.constantValue()).isPresent()) {
                return true;
            }
        }
        return false;
    }
}
