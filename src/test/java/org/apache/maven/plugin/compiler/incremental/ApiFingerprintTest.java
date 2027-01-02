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

import javax.tools.ToolProvider;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.Attribute;
import org.objectweb.asm.ByteVector;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Tests {@code ApiFingerprint} on class files produced by the compiler of the JDK running the tests.
 * The implementation for Java 24 is loaded explicitly, because the classes of a directory
 * are not loaded from the {@code META-INF/versions} sub-directories as the classes of a JAR file.
 */
class ApiFingerprintTest {
    private static URLClassLoader loader;

    private static Method fingerprint;

    @TempDir
    private Path temporary;

    private int count;

    private final List<String> options = new ArrayList<>();

    @BeforeAll
    static void loadImplementation() throws Exception {
        assumeTrue(Runtime.version().feature() >= 24);
        final Path classes = Path.of(DependencyState.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        loader = new URLClassLoader(
                new URL[] {
                    classes.resolve("META-INF/versions/24").toUri().toURL(),
                    classes.toUri().toURL()
                },
                ClassLoader.getPlatformClassLoader());
        fingerprint = loader.loadClass("org.apache.maven.plugin.compiler.incremental.ApiFingerprint")
                .getDeclaredMethod("of", Path.class, Path.class, Collection.class);
        fingerprint.setAccessible(true);
    }

    @AfterAll
    static void closeLoader() throws IOException {
        if (loader != null) {
            loader.close();
        }
    }

    private static String of(final Path directory) throws Exception {
        return of(directory, null);
    }

    private static String of(final Path directory, final Path ignored) throws Exception {
        return (String) fingerprint.invoke(null, directory, ignored, List.of("class", "jar"));
    }

    /**
     * Compiles the given sources. The name of each source file is inferred from the declaration of its type.
     */
    private Path compile(final String... sources) throws IOException {
        final Path directory = temporary.resolve(String.valueOf(count++));
        final Path classes = Files.createDirectories(directory.resolve("classes"));
        final var arguments = new ArrayList<>(List.of("--release", "17", "-proc:none", "-d", classes.toString()));
        arguments.addAll(options);
        for (String source : sources) {
            final String[] words = source.split("[\\s{(<]+");
            int i = 0;
            while (!List.of("class", "interface", "record", "enum", "@interface", "package")
                    .contains(words[i])) {
                i++;
            }
            final String name = words[i].equals("package") ? "package-info" : words[i + 1];
            final Path file = directory.resolve(name + ".java");
            Files.writeString(file, source);
            arguments.add(file.toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, arguments.toArray(String[]::new)));
        return classes;
    }

    private void assertSameApi(final String before, final String after, final String... others) throws Exception {
        final String[] first = others(before, others);
        final String[] second = others(after, others);
        final String expected = of(compile(first));
        assertFalse(expected.isEmpty());
        assertEquals(expected, of(compile(second)), after);
    }

    private void assertDifferentApi(final String before, final String after, final String... others) throws Exception {
        final String[] first = others(before, others);
        final String[] second = others(after, others);
        final String expected = of(compile(first));
        assertFalse(expected.isEmpty());
        assertNotEquals(expected, of(compile(second)), after);
    }

    private static String[] others(final String source, final String[] others) {
        final String[] all = Arrays.copyOf(others, others.length + 1);
        all[others.length] = source;
        return all;
    }

    @Test
    void methodBodyIsIgnored() throws Exception {
        assertSameApi(
                "public class A { public int f(int x) { return x; } }",
                "public class A { public int f(int x) {\n\n int y = x * 31;\n return y + \"a\".length(); } }");
        assertSameApi(
                "public class A { public void f(Object o) {} }",
                "public class A { public void f(Object o) { for (java.util.Map.Entry<?, ?> e :"
                        + " new java.util.HashMap<>().entrySet()) {} assert o != null; } }");
        assertSameApi("public class A {}", "public class A { static { System.gc(); } }");
    }

    @Test
    void privateMembersAreIgnored() throws Exception {
        assertSameApi(
                "public class A { public A() {} }",
                "public class A { public A() {} private A(int x) {} private int y; private void f() {}"
                        + " private static final int Z = 1; }");
    }

    @Test
    void lambdaAnonymousAndLocalClassesAreIgnored() throws Exception {
        final String before = "public class A { public Object f() { return null; } }";
        assertSameApi(before, "public class A { public Object f() { Runnable r = () -> {}; return r; } }");
        assertSameApi(before, "public class A { public Object f() { return new Object() { int x; }; } }");
        assertSameApi(before, "public class A { public Object f() { record R(int x) {} return new R(1); } }");
        assertSameApi(
                before,
                "public class A { public Object f() { switch (Thread.State.NEW) {"
                        + " case NEW: return 1; default: return 2; } } }");
    }

    @Test
    void orderOfTheConstantPoolIsIgnored() throws Exception {
        final Path classes = compile("import java.util.List;\n"
                + "@Deprecated(since = \"1\") public class A<T extends Number> implements java.io.Serializable {\n"
                + "  public static final long C = 123456789L;\n"
                + "  public static final String S = \"text\";\n"
                + "  public List<? super T> f(@Deprecated T x) throws java.io.IOException { return null; }\n"
                + "}");
        final String expected = of(classes);
        final Path file = classes.resolve("A.class");
        final byte[] original = Files.readAllBytes(file);
        final var writer = new ClassWriter(0); // Does not copy the constant pool of the reader.
        new ClassReader(original).accept(writer, 0);
        final byte[] rewritten = writer.toByteArray();
        assertFalse(Arrays.equals(original, rewritten));
        Files.write(file, rewritten);
        assertEquals(expected, of(classes));
    }

    @Test
    void signatureAndExceptions() throws Exception {
        final String before = "public class A { public void f(java.util.List<String> x) {} }";
        assertDifferentApi(before, "public class A { public int f(java.util.List<String> x) { return 0; } }");
        assertDifferentApi(before, "public class A { public void f(java.util.List<Integer> x) {} }");
        assertDifferentApi(before, "public class A { public void f(java.util.List<String> x) throws Exception {} }");
        assertDifferentApi(
                "public class A { public void f() throws Exception {} }",
                "public class A { public void f() throws java.io.IOException {} }");
    }

    @Test
    void constantValue() throws Exception {
        assertDifferentApi(
                "public class A { public static final int C = 1; }",
                "public class A { public static final int C = 2; }");
        assertDifferentApi(
                "public class A { static final String C = \"a\"; }",
                "public class A { static final String C = \"b\"; }");
        assertDifferentApi(
                "public class A { public static final double C = 0.0; }",
                "public class A { public static final double C = -0.0; }");
    }

    @Test
    void annotations() throws Exception {
        final String visible = "import java.lang.annotation.*;\n"
                + "@Retention(RetentionPolicy.RUNTIME) public @interface V { int value() default 0; }";
        final String invisible = "public @interface I { String[] value() default {}; }";
        final String type = "import java.lang.annotation.*;\n" + "@Target(ElementType.TYPE_USE) public @interface T {}";
        final String before = "public class A { public java.util.List<String> f(String x) { return null; } }";
        for (String after : new String[] {
            "@V public class A { public java.util.List<String> f(String x) { return null; } }",
            "public class A { @I public java.util.List<String> f(String x) { return null; } }",
            "public class A { public java.util.List<String> f(@V String x) { return null; } }",
            "public class A { public java.util.List<String> f(@I String x) { return null; } }",
            "public class A { public java.util.List<@T String> f(String x) { return null; } }"
        }) {
            assertDifferentApi(before, after, visible, invisible, type);
        }
        assertDifferentApi("@V(1) public class A {}", "@V(2) public class A {}", visible);
        assertDifferentApi("@I(\"a\") public class A {}", "@I(\"b\") public class A {}", invisible);
        assertDifferentApi(
                "public @interface D { int value() default 1; }", "public @interface D { int value() default 2; }");
        assertDifferentApi("package p;", "@Deprecated package p;");
    }

    @Test
    void membersVisibleToOtherClasses() throws Exception {
        assertDifferentApi("public class A {}", "public class A { void f() {} }");
        assertDifferentApi("public class A {}", "public class A { protected int x; }");
        assertDifferentApi(
                "public class A { private static class B { } public static class C extends B {} }",
                "public class A { private static class B { public void f() {} } public static class C extends B {} }");
        assertDifferentApi("public class A {}", "public class A { public class B {} }");
        assertDifferentApi(
                "public class A { public static class B {} }", "public class A { protected static class B {} }");
    }

    @Test
    void privateFieldHidingAnInheritedOne() throws Exception {
        final String parent = "public class P { public int x; }";
        assertDifferentApi("public class A extends P {}", "public class A extends P { private int x; }", parent);
    }

    @Test
    void classDeclaration() throws Exception {
        assertDifferentApi("public class A {}", "public class A extends B {}", "public class B {}");
        assertDifferentApi("public class A {}", "public class A implements java.io.Serializable {}");
        assertDifferentApi("public class A {}", "public final class A {}");
        assertDifferentApi("public class A {}", "public class A<T> {}");
        assertDifferentApi("public record R(int x) {}", "public record R(long x) {}");
        assertDifferentApi("public record R(int x, int y) {}", "public record R(int y, int x) {}");
        assertDifferentApi(
                "public sealed interface S permits S.X { final class X implements S {} }",
                "public sealed interface S permits S.X, S.Y {"
                        + " final class X implements S {} final class Y implements S {} }");
        assertDifferentApi("public enum E { A, B }", "public enum E { A, B, C }");
    }

    @Test
    void unknownAttributeIsComparedByteForByte() throws Exception {
        final Path first = compile("public class A { public int f() { return 1; } }");
        final Path second = compile("public class A { public int f() { return 2; } }");
        assertEquals(of(first), of(second));
        addAttribute(first.resolve("A.class"), "Unknown");
        addAttribute(second.resolve("A.class"), "Unknown");
        assertNotEquals(of(first), of(second));
    }

    /**
     * Adds an attribute containing the index of a text in the constant pool.
     */
    private static void addAttribute(final Path file, final String name) throws IOException {
        final var writer = new ClassWriter(0);
        new ClassReader(Files.readAllBytes(file))
                .accept(
                        new ClassVisitor(Opcodes.ASM9, writer) {
                            @Override
                            public void visitEnd() {
                                visitAttribute(new Attribute(name) {
                                    @Override
                                    protected ByteVector write(
                                            ClassWriter cw, byte[] code, int len, int maxStack, int maxLocals) {
                                        return new ByteVector().putShort(cw.newUTF8("text"));
                                    }
                                });
                                super.visitEnd();
                            }
                        },
                        0);
        Files.write(file, writer.toByteArray());
    }

    @Test
    void ignoredDirectoryHasNoEffect() throws Exception {
        final Path classes = compile("public class A {}");
        final Path versions = classes.resolve("META-INF").resolve("versions");
        final List<String> extensions = List.of("class", "jar");
        final String api = of(classes);
        final DependencyState state = DependencyState.of("", classes, null, extensions);
        Files.copy(
                compile("public class B {}").resolve("B.class"),
                Files.createDirectories(versions.resolve("17")).resolve("B.class"));
        assertEquals(api, of(classes, versions));
        assertNotEquals(api, of(classes));
        assertEquals(state, DependencyState.of("", classes, versions, extensions));
        assertNotEquals(state, DependencyState.of("", classes, null, extensions));
    }

    @Test
    void unparsableClassHasNoFingerprint() throws Exception {
        final Path classes = compile("public class A {}");
        Files.write(classes.resolve("B.class"), new byte[] {1, 2, 3});
        assertEquals("", of(classes));
    }

    @Test
    void malformedAttributeHasNoFingerprint() throws Exception {
        final Path classes = compile("public class A {}");
        addAttribute(classes.resolve("A.class"), "ModuleMainClass"); // A text instead of a class.
        assertEquals("", of(classes));
    }

    @Test
    void parameterNamesForDebuggers() throws Exception {
        final String before = "public class A { public void f(long x, int y) { int a = 0; } }";
        final String after = "public class A { public void f(long x, int z) { int a = 0; } }";
        assertSameApi(before, after);
        options.add("-g");
        assertDifferentApi(before, after);
        assertSameApi(before, "public class A { public void f(long x, int y) { int b = 0; } }");
    }

    @Test
    void sourceFileOfAuxiliaryClass() throws Exception {
        assertNotEquals(of(compile("public class A {}", "class B {}")), of(compile("public class A {} class B {}")));
    }

    @Test
    void detectCompilerServices() throws Exception {
        for (String service : List.of("javax.annotation.processing.Processor", "com.sun.source.util.Plugin")) {
            final Path classes = compile("public class A {}");
            final Path services = Files.createDirectories(classes.resolve("META-INF/services"));
            Files.writeString(services.resolve("java.lang.Runnable"), "A");
            assertFalse(DependencyState.hasCompilerService(classes));
            Files.writeString(services.resolve(service), "A");
            assertTrue(DependencyState.hasCompilerService(classes));
        }
    }

    @Test
    void otherFilesAreComparedByAttributes() throws Exception {
        final Path classes = compile("public class A {}");
        final String before = of(classes);
        Files.writeString(classes.resolve("ignored.txt"), "text");
        assertEquals(before, of(classes));
        Files.writeString(classes.resolve("library.jar"), "text");
        assertNotEquals(before, of(classes));
    }

    @Test
    void stateIsCompatibleOnlyIfStampOrApiAreEqual() {
        final var state = new DependencyState("type", "path", 1, "ab");
        assertArrayEquals(new boolean[] {true, true, false, false, false}, new boolean[] {
            state.isCompatibleWith(new DependencyState("type", "path", 1, "")),
            state.isCompatibleWith(new DependencyState("type", "path", 2, "ab")),
            state.isCompatibleWith(new DependencyState("type", "path", 2, "cd")),
            state.withApi("").isCompatibleWith(new DependencyState("type", "path", 2, "")),
            state.isCompatibleWith(new DependencyState("type", "other", 1, "ab"))
        });
    }
}
