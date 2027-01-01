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
import java.lang.classfile.AnnotationElement;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.AttributedElement;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.classfile.constantpool.Utf8Entry;
import java.lang.constant.ClassDesc;
import java.lang.reflect.AccessFlag;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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
        final byte[] bytecode = Files.readAllBytes(file);
        final ClassModel cm = parser.parse(bytecode);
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
        addDeclarations(cm, className, bytecode);
    }

    /**
     * Reports the declarations that another class can use without leaving any trace in the bytecode.
     * This is the case of constants, because the compiler copies their values in the classes that use them.
     * This is also the case of annotations, because the compiler discards the ones on local variables
     * and the ones with source retention.
     *
     * <p>The flags and the parents of the class are also reported, because they determine whether the constants
     * are accessible and inherited. Method bodies are not reported, except in annotation types.
     * Local, anonymous and synthetic classes are ignored because no other source can use them.</p>
     *
     * <p>Some rare usages are not covered: a class used only in code eliminated by the compiler,
     * or only as an argument of a discarded annotation.</p>
     *
     * @param cm the class to check
     * @param className value of {@code cm.thisClass().asInternalName()}
     * @param bytecode the bytes from which the class has been parsed
     */
    private void addDeclarations(final ClassModel cm, final String className, final byte[] bytecode) {
        if (cm.flags().has(AccessFlag.SYNTHETIC)
                || cm.findAttribute(Attributes.enclosingMethod()).isPresent()) {
            return;
        }
        if (cm.flags().has(AccessFlag.ANNOTATION)) {
            builder.addDeclaration(className + '\n' + new String(bytecode, StandardCharsets.ISO_8859_1), true);
            return;
        }
        final var declaration =
                new StringBuilder(className).append('\n').append(cm.flags().flagsMask());
        // The `private`, `protected` and `static` flags of a nested class are only in this attribute.
        cm.findAttribute(Attributes.innerClasses())
                .ifPresent((attribute) -> attribute.classes().stream()
                        .filter((info) -> className.equals(info.innerClass().asInternalName()))
                        .forEach((info) -> declaration.append(' ').append(info.flagsMask())));
        // A class can inherit constants without declaring any, in which case they depend on its parents.
        boolean hasParent = false;
        if (cm.superclass().isPresent()) {
            final String parent = cm.superclass().get().asInternalName();
            declaration.append('\n').append(parent);
            hasParent = !parent.equals("java/lang/Object");
        }
        for (ClassEntry parent : cm.interfaces()) {
            declaration.append('\n').append(parent.asInternalName());
            hasParent = true;
        }
        addDeprecation(cm, declaration);
        builder.addDeclaration(declaration.toString(), hasParent);
        for (FieldModel field : cm.fields()) {
            if (field.flags().has(AccessFlag.SYNTHETIC)) {
                continue;
            }
            final var constant = field.findAttribute(Attributes.constantValue());
            final boolean isConstant = constant.isPresent() && !field.flags().has(AccessFlag.PRIVATE);
            // If the class has a parent, any field (even private) can hide an inherited constant.
            if (isConstant || hasParent) {
                declaration.setLength(0);
                declaration
                        .append(className)
                        .append('\n')
                        .append(field.fieldName().stringValue())
                        .append('\n')
                        .append(field.fieldType().stringValue())
                        .append('\n')
                        .append(field.flags().flagsMask());
                addDeprecation(field, declaration);
                constant.ifPresent((attribute) ->
                        declaration.append('\n').append(attribute.constant().constantValue()));
                builder.addDeclaration(declaration.toString(), true);
            }
        }
    }

    /**
     * Appends the values of the {@link Deprecated} annotation, because they determine the warnings
     * emitted by the compiler for the classes that use the annotated element.
     *
     * @param element the class or field which may be deprecated
     * @param declaration where to append the annotation values
     */
    private static void addDeprecation(final AttributedElement element, final StringBuilder declaration) {
        element.findAttribute(Attributes.runtimeVisibleAnnotations())
                .ifPresent((attribute) -> attribute.annotations().stream()
                        .filter((annotation) -> annotation.className().equalsString("Ljava/lang/Deprecated;"))
                        .forEach((annotation) -> {
                            declaration.append("\n@Deprecated");
                            for (AnnotationElement value : annotation.elements()) {
                                if (value.value() instanceof AnnotationValue.OfConstant constant) {
                                    declaration
                                            .append(' ')
                                            .append(value.name().stringValue())
                                            .append('=')
                                            .append(constant.resolvedValue());
                                }
                            }
                        }));
    }
}
