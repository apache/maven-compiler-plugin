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

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.maven.api.plugin.Log;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests of {@link ByteCodeTransformer} on {@code module-info.class} files compiled by real JDKs from
 * <pre>
 * module com.example.app {
 *     requires java.logging; requires java.xml; requires jdk.unsupported;
 *     requires com.stubv;   // compiled with --module-version 2.0.9
 *     requires com.stubn;   // compiled without a version
 * }
 * </pre>
 *
 * The fixtures are stored as {@code .bin} so that class path scanners do not try to read them as classes.
 * The {@code -shared} fixture is annotated with {@code @Deprecated(since = "21.0.13.1")}, which makes the Utf8 entry
 * holding the full JDK version shared between the {@code requires} and the annotation.
 */
class ByteCodeTransformerTest {

    private static final String FIXTURES = "/module-info-transformer/";

    private static final String JDK21_FULL = "21.0.13.1";

    private static final int REQUIRES_COUNT = 6; // java.base + 3 JDK modules + 2 stubs

    /** A {@link Log} that records the messages passed to {@code info} and {@code warn}. */
    private static final class RecordingLog {
        final List<String> infos = new ArrayList<>();
        final List<String> warnings = new ArrayList<>();
        final Log log = Mockito.mock(Log.class);

        RecordingLog() {
            Mockito.doAnswer(invocation -> infos.add(invocation.getArgument(0).toString()))
                    .when(log)
                    .info(Mockito.any(CharSequence.class));
            Mockito.doAnswer(
                            invocation -> warnings.add(invocation.getArgument(0).toString()))
                    .when(log)
                    .warn(Mockito.any(CharSequence.class), Mockito.notNull(Throwable.class));
        }
    }

    @ParameterizedTest
    @CsvSource({"module-info-jdk11.bin,11.0.33.1", "module-info-jdk17.bin,17.0.21.1", "module-info-jdk21.bin,21.0.13.1"
    })
    void patchesJdkRequiresInPlaceAndDropsFullVersion(String fixture, String fullVersion) throws IOException {
        byte[] original = fixture(fixture);
        assertTrue(contains(original, fullVersion), "fixture must carry the full version");
        RecordingLog log = new RecordingLog();

        byte[] patched = ByteCodeTransformer.patchJdkModuleVersion(original, "9", log.log);

        assertNotNull(patched);
        assertFalse(contains(patched, fullVersion), "full JDK version must be gone");
        Map<String, String> requires = new ModuleInfo(patched).requires();
        assertEquals(REQUIRES_COUNT, requires.size());
        assertEquals("9", requires.get("java.base"));
        assertEquals("9", requires.get("java.logging"));
        assertEquals("9", requires.get("java.xml"));
        assertEquals("9", requires.get("jdk.unsupported"));
        assertEquals("2.0.9", requires.get("com.stubv"));
        assertNull(requires.get("com.stubn"));
        assertEquals(new ModuleInfo(original).poolCount, new ModuleInfo(patched).poolCount, "indices stay stable");
        assertEquals(1, log.infos.size());
        assertEquals(
                "JDK-8318913 workaround: patched module-info.class requires version from [" + fullVersion
                        + "] to [9] on 4 JDK modules [java.base, java.logging, java.xml, jdk.unsupported]",
                log.infos.get(0));
        assertTrue(log.warnings.isEmpty());
    }

    @Test
    void classFileNewerThanKnownJdksIsPatched() throws IOException {
        byte[] original = fixture("module-info-jdk21.bin");
        original[6] = 0;
        original[7] = 73; // major version of JDK 29

        byte[] patched = ByteCodeTransformer.patchJdkModuleVersion(original, "29", new RecordingLog().log);

        assertNotNull(patched);
        assertEquals(73, ((patched[6] & 0xFF) << 8) | (patched[7] & 0xFF));
        assertEquals("29", new ModuleInfo(patched).requires().get("java.logging"));
        assertFalse(contains(patched, JDK21_FULL));
    }

    @Test
    void realJdk29ClassFileIsPatched() throws IOException {
        byte[] original = fixture("module-info-jdk29.bin"); // compiled by JDK 29-ea, class file major version 73
        assertEquals(73, ((original[6] & 0xFF) << 8) | (original[7] & 0xFF));
        assertTrue(contains(original, "29-ea"));

        byte[] patched = ByteCodeTransformer.patchJdkModuleVersion(original, "29", new RecordingLog().log);

        assertNotNull(patched);
        assertFalse(contains(patched, "29-ea"));
        Map<String, String> requires = new ModuleInfo(patched).requires();
        assertEquals("29", requires.get("java.base"));
        assertEquals("29", requires.get("jdk.unsupported"));
        assertEquals("2.0.9", requires.get("com.stubv"));
        assertNull(requires.get("com.stubn"));
    }

    @Test
    void unknownAttributeKeepsOldVersionEntry() throws IOException {
        byte[] original = fixture("module-info-jdk21.bin");
        byte[] name = "SourceFile".getBytes(StandardCharsets.UTF_8);
        int at = indexOf(original, name);
        assertTrue(at > 0, "fixture has a SourceFile attribute");
        original[at + name.length - 1] = 'X'; // "SourceFilX" is an attribute the patcher does not know

        byte[] patched = ByteCodeTransformer.patchJdkModuleVersion(original, "21", new RecordingLog().log);

        assertNotNull(patched);
        assertEquals("21", new ModuleInfo(patched).requires().get("java.logging"));
        assertEquals("2.0.9", new ModuleInfo(patched).requires().get("com.stubv"));
        // the unknown attribute might reference the old entry, so it is kept and a new one is appended
        assertTrue(contains(patched, JDK21_FULL));
        assertEquals(new ModuleInfo(original).poolCount + 1, new ModuleInfo(patched).poolCount);
    }

    @Test
    void alreadyPatchedReturnsNull() throws IOException {
        RecordingLog log = new RecordingLog();
        assertNull(ByteCodeTransformer.patchJdkModuleVersion(fixture("module-info-jdk21.bin"), JDK21_FULL, log.log));
        assertTrue(log.infos.isEmpty());
        assertTrue(log.warnings.isEmpty());

        byte[] once = ByteCodeTransformer.patchJdkModuleVersion(fixture("module-info-jdk21.bin"), "21", log.log);
        assertNotNull(once);
        assertNull(ByteCodeTransformer.patchJdkModuleVersion(once, "21", log.log));
    }

    @Test
    void noJdkRequiresWithVersionReturnsNull() throws IOException {
        byte[] original = fixture("module-info-jdk21.bin");
        byte[] once = ByteCodeTransformer.patchJdkModuleVersion(original, null, new RecordingLog().log);
        assertNotNull(once);
        // all JDK versions are index 0 now, the remaining requires are not JDK modules or have no version
        assertNull(ByteCodeTransformer.patchJdkModuleVersion(once, null, new RecordingLog().log));
    }

    @Test
    void sharedUtf8KeepsOtherReferencesUntouched() throws IOException {
        byte[] original = fixture("module-info-jdk21-shared.bin");
        ModuleInfo before = new ModuleInfo(original);

        byte[] patched = ByteCodeTransformer.patchJdkModuleVersion(original, "21", new RecordingLog().log);

        assertNotNull(patched);
        ModuleInfo after = new ModuleInfo(patched);
        assertEquals(before.poolCount + 1, after.poolCount, "one Utf8 appended");
        assertTrue(after.utf8Values().contains(JDK21_FULL), "annotation value must survive");
        assertEquals(
                before.utf8Values(),
                after.utf8Values().subList(0, before.utf8Values().size()));
        Map<String, String> requires = after.requires();
        assertEquals("21", requires.get("java.base"));
        assertEquals("21", requires.get("jdk.unsupported"));
        assertEquals("2.0.9", requires.get("com.stubv"));
        assertTrue(contains(patched, JDK21_FULL));
        // everything after the constant pool has the same size
        assertEquals(original.length - before.poolEnd, patched.length - after.poolEnd);
    }

    @Test
    void sharedUtf8ReusesExistingIdenticalEntry() throws IOException {
        byte[] original = fixture("module-info-jdk21-shared.bin");
        ModuleInfo before = new ModuleInfo(original);

        byte[] patched = ByteCodeTransformer.patchJdkModuleVersion(original, "2.0.9", new RecordingLog().log);

        assertNotNull(patched);
        ModuleInfo after = new ModuleInfo(patched);
        assertEquals(before.poolCount, after.poolCount);
        assertEquals(patched.length, original.length);
        assertEquals("2.0.9", after.requires().get("java.logging"));
        assertTrue(after.utf8Values().contains(JDK21_FULL));
    }

    @Test
    void nullReleaseRemovesVersionAndFullVersionBytes() throws IOException {
        RecordingLog log = new RecordingLog();
        byte[] patched = ByteCodeTransformer.patchJdkModuleVersion(fixture("module-info-jdk21.bin"), null, log.log);

        assertNotNull(patched);
        assertFalse(contains(patched, JDK21_FULL));
        Map<String, String> requires = new ModuleInfo(patched).requires();
        assertNull(requires.get("java.base"));
        assertNull(requires.get("java.logging"));
        assertNull(requires.get("jdk.unsupported"));
        assertEquals("2.0.9", requires.get("com.stubv"));
        assertEquals(
                "JDK-8318913 workaround: patched module-info.class requires version from [" + JDK21_FULL
                        + "] to [null] on 4 JDK modules [java.base, java.logging, java.xml, jdk.unsupported]",
                log.infos.get(0));
    }

    @Test
    void nullReleaseKeepsSharedAnnotationValue() throws IOException {
        byte[] patched = ByteCodeTransformer.patchJdkModuleVersion(
                fixture("module-info-jdk21-shared.bin"), null, new RecordingLog().log);

        assertNotNull(patched);
        assertTrue(contains(patched, JDK21_FULL));
        assertNull(new ModuleInfo(patched).requires().get("java.logging"));
    }

    @ParameterizedTest
    @CsvSource({"21", "null"})
    void moduleVersionSharingTheUtf8IsKept(String release) throws IOException {
        byte[] original = fixture("module-info-jdk21-module-version.bin"); // --module-version 21.0.13.1
        assertEquals(JDK21_FULL, new ModuleInfo(original).moduleVersion);

        byte[] patched = ByteCodeTransformer.patchJdkModuleVersion(original, release(release), new RecordingLog().log);

        assertNotNull(patched);
        ModuleInfo after = new ModuleInfo(patched);
        assertEquals(JDK21_FULL, after.moduleVersion);
        assertEquals(release(release), after.requires().get("java.base"));
        assertEquals(release(release), after.requires().get("java.logging"));
        assertEquals("2.0.9", after.requires().get("com.stubv"));
    }

    @ParameterizedTest
    @CsvSource({"21", "null"})
    void nonJdkRequiresVersionEqualToJdkVersionIsKept(String release) throws IOException {
        byte[] original = fixture("module-info-jdk21-stub-version.bin"); // com.stubf has version 21.0.13.1
        assertEquals(JDK21_FULL, new ModuleInfo(original).requires().get("com.stubf"));

        byte[] patched = ByteCodeTransformer.patchJdkModuleVersion(original, release(release), new RecordingLog().log);

        assertNotNull(patched);
        Map<String, String> requires = new ModuleInfo(patched).requires();
        assertEquals(JDK21_FULL, requires.get("com.stubf"));
        assertEquals(release(release), requires.get("java.base"));
        assertEquals(release(release), requires.get("jdk.unsupported"));
        assertEquals("2.0.9", requires.get("com.stubv"));
    }

    @ParameterizedTest
    @CsvSource({"21", "null"})
    void annotationWithoutJdkVersionDoesNotKeepFullVersion(String release) throws IOException {
        // @Deprecated(since = "1.0") module a.plain { requires static java.sql; requires transitive java.se; ... }
        byte[] original = fixture("module-info-jdk21-annotated.bin");
        assertTrue(contains(original, JDK21_FULL));

        byte[] patched = ByteCodeTransformer.patchJdkModuleVersion(original, release(release), new RecordingLog().log);

        assertNotNull(patched);
        assertFalse(contains(patched, JDK21_FULL), "full JDK version must be gone");
        assertTrue(new ModuleInfo(patched).utf8Values().contains("1.0"), "annotation value must survive");
        Map<String, String> requires = new ModuleInfo(patched).requires();
        assertEquals(4, requires.size());
        for (String version : requires.values()) {
            assertEquals(release(release), version);
        }
    }

    private static String release(String value) {
        return "null".equals(value) ? null : value;
    }

    @Test
    void unknownConstantPoolTagReturnsNullWithWarning() throws IOException {
        byte[] broken = fixture("module-info-jdk21.bin");
        broken[10] = 2; // tag of the first constant pool entry: 2 is not used
        RecordingLog log = new RecordingLog();

        assertNull(ByteCodeTransformer.patchJdkModuleVersion(broken, "21", log.log));
        assertEquals(1, log.warnings.size());
        assertTrue(log.infos.isEmpty());
    }

    @Test
    void truncatedInputReturnsNullWithWarning() throws IOException {
        byte[] original = fixture("module-info-jdk21.bin");
        for (int length : new int[] {0, 3, 9, 40, original.length / 2, original.length - 1}) {
            RecordingLog log = new RecordingLog();
            assertNull(
                    ByteCodeTransformer.patchJdkModuleVersion(Arrays.copyOf(original, length), "21", log.log),
                    "length " + length);
            assertEquals(1, log.warnings.size(), "length " + length);
        }
    }

    @Test
    void notAClassFileReturnsNullWithWarning() {
        RecordingLog log = new RecordingLog();
        assertNull(ByteCodeTransformer.patchJdkModuleVersion(
                "not a class".getBytes(StandardCharsets.UTF_8), "21", log.log));
        assertEquals(1, log.warnings.size());
    }

    @Test
    void bytesAfterModuleAttributeArePreserved() throws IOException {
        byte[] original = fixture("module-info-jdk21.bin");
        byte[] extended = Arrays.copyOf(original, original.length + 4);
        extended[original.length] = 1;
        extended[original.length + 1] = 2;
        extended[original.length + 2] = 3;
        extended[original.length + 3] = 4;

        byte[] patched = ByteCodeTransformer.patchJdkModuleVersion(extended, "17", new RecordingLog().log);

        assertNotNull(patched);
        assertArrayEquals(new byte[] {1, 2, 3, 4}, Arrays.copyOfRange(patched, patched.length - 4, patched.length));
        ModuleInfo before = new ModuleInfo(extended);
        ModuleInfo after = new ModuleInfo(patched);
        // header of the class and everything between the constant pool and the end differs only in version indices
        int sameBytes = 0;
        byte[] restBefore = Arrays.copyOfRange(extended, before.poolEnd, extended.length);
        byte[] restAfter = Arrays.copyOfRange(patched, after.poolEnd, patched.length);
        assertEquals(restBefore.length, restAfter.length);
        for (int i = 0; i < restBefore.length; i++) {
            if (restBefore[i] == restAfter[i]) {
                sameBytes++;
            }
        }
        assertEquals(restBefore.length, sameBytes, "unshared case keeps all indices, so the tail is identical");
    }

    private static boolean contains(byte[] data, String text) {
        return indexOf(data, text.getBytes(StandardCharsets.UTF_8)) >= 0;
    }

    private static int indexOf(byte[] data, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= data.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (data[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static byte[] fixture(String name) throws IOException {
        try (InputStream in = ByteCodeTransformerTest.class.getResourceAsStream(FIXTURES + name)) {
            assertNotNull(in, name);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            for (int n; (n = in.read(buffer)) > 0; ) {
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }

    /** Minimal independent reader of the constant pool and of the requires of the Module attribute. */
    private static final class ModuleInfo {
        final int poolCount;
        final int poolEnd;
        String moduleVersion;
        private final String[] utf8;
        private final int[] moduleNameIndex;
        private final Map<String, String> requires = new LinkedHashMap<>();

        ModuleInfo(byte[] bytes) {
            try {
                DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
                in.skipBytes(8);
                poolCount = in.readUnsignedShort();
                utf8 = new String[poolCount];
                moduleNameIndex = new int[poolCount];
                int read = 10;
                for (int i = 1; i < poolCount; i++) {
                    int tag = in.readUnsignedByte();
                    read++;
                    switch (tag) {
                        case 1:
                            String s = in.readUTF();
                            utf8[i] = s;
                            read += 2 + utfLength(s);
                            break;
                        case 3:
                        case 4:
                            in.skipBytes(4);
                            read += 4;
                            break;
                        case 5:
                        case 6:
                            in.skipBytes(8);
                            read += 8;
                            i++;
                            break;
                        case 19:
                            moduleNameIndex[i] = in.readUnsignedShort();
                            read += 2;
                            break;
                        case 7:
                        case 8:
                        case 16:
                        case 20:
                            in.skipBytes(2);
                            read += 2;
                            break;
                        case 15:
                            in.skipBytes(3);
                            read += 3;
                            break;
                        default:
                            in.skipBytes(4);
                            read += 4;
                    }
                }
                poolEnd = read;
                in.skipBytes(6);
                in.skipBytes(2 * in.readUnsignedShort());
                assertEquals(0, in.readUnsignedShort(), "fields");
                assertEquals(0, in.readUnsignedShort(), "methods");
                int attributes = in.readUnsignedShort();
                for (int a = 0; a < attributes; a++) {
                    String name = utf8[in.readUnsignedShort()];
                    int length = in.readInt();
                    if (!"Module".equals(name)) {
                        in.skipBytes(length);
                        continue;
                    }
                    in.skipBytes(2); // module_name_index
                    in.skipBytes(2); // module_flags
                    int moduleVersionIndex = in.readUnsignedShort();
                    moduleVersion = moduleVersionIndex == 0 ? null : utf8[moduleVersionIndex];
                    int count = in.readUnsignedShort();
                    for (int r = 0; r < count; r++) {
                        int module = in.readUnsignedShort();
                        in.skipBytes(2);
                        int version = in.readUnsignedShort();
                        requires.put(utf8[moduleNameIndex[module]], version == 0 ? null : utf8[version]);
                    }
                    break;
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        Map<String, String> requires() {
            return requires;
        }

        /** All Utf8 values in pool order. */
        List<String> utf8Values() {
            List<String> values = new ArrayList<>();
            for (String s : utf8) {
                if (s != null) {
                    values.add(s);
                }
            }
            return values;
        }

        private static int utfLength(String s) {
            return s.getBytes(StandardCharsets.UTF_8).length;
        }
    }
}
