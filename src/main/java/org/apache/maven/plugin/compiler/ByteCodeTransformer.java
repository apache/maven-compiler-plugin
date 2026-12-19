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
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.maven.api.plugin.Log;

/**
 * This class is the central place where all byte code transformations are applied. The transformations can be:
 *
 * <ul>
 *   <li>Dropping detailed JDK version from the {@code module-info.class} file (workaround for
 *       <a href="https://issues.apache.org/jira/browse/MCOMPILER-542">MCOMPILER-542</a>).</li>
 * </ul>
 *
 * The class file is patched directly (JVMS 4.4 constant pool, JVMS 4.7.25 {@code Module} attribute) instead of
 * going through a bytecode library, so class files of any version, including ones newer than the plugin knows,
 * can be processed. Everything outside the constant pool and the {@code requires_version_index} fields is copied
 * verbatim.
 *
 * <b>Note:</b> {@code package-info.class} generation has been removed because it is not needed anymore for
 * incremental build. If nevertheless desired, it can be done with the {@code -Xpkginfo:always} option with
 * compilers derived from OpenJDK.
 *
 * @see <a href="https://bugs.openjdk.org/browse/JDK-8318913">JDK-8318913</a>
 */
final class ByteCodeTransformer {

    private ByteCodeTransformer() {}

    /**
     * Replaces the version of the {@code java.*} and {@code jdk.*} modules required by the given
     * {@code module-info.class}.
     *
     * @param originalBytecode the {@code module-info.class} content
     * @param javaVersion the version to set, or {@code null} to remove the version
     * @param log the log
     * @return the patched bytecode, or {@code null} if nothing was changed or the class file could not be processed
     *
     * @see <a href="https://issues.apache.org/jira/browse/MCOMPILER-542">MCOMPILER-542</a>
     * @see <a href="https://bugs.openjdk.org/browse/JDK-8318913">JDK-8318913</a>
     */
    static byte[] patchJdkModuleVersion(byte[] originalBytecode, String javaVersion, Log log) {
        try {
            return new Patcher(originalBytecode, javaVersion).patch(log);
        } catch (IOException | RuntimeException e) {
            log.warn("JDK-8318913 workaround: module-info.class not patched, it could not be processed: " + e, e);
            return null;
        }
    }

    private static final class Requires {
        final int versionFieldPos;
        final int versionIndex;
        final String moduleName;

        Requires(int versionFieldPos, int versionIndex, String moduleName) {
            this.versionFieldPos = versionFieldPos;
            this.versionIndex = versionIndex;
            this.moduleName = moduleName;
        }
    }

    private static final class Patcher {
        private static final int TAG_UTF8 = 1;
        private static final int TAG_MODULE = 19;

        private final byte[] data;
        private final String javaVersion;
        private int pos;

        private int poolCount;
        private int poolEnd;
        private int[] tags;
        private int[] starts;
        private int[] ends;

        /** Constant pool indices referenced by anything other than a JDK requires version. */
        private final Set<Integer> references = new HashSet<>();
        /** Set when something may reference a Utf8 entry in a way that is not parsed here. */
        private boolean opaque;

        private int moduleStart = -1;
        private int moduleEnd;

        Patcher(byte[] data, String javaVersion) {
            this.data = data;
            this.javaVersion = javaVersion;
        }

        byte[] patch(Log log) throws IOException {
            parseClass();
            if (moduleStart < 0) {
                return null;
            }

            List<Requires> jdkRequires = new ArrayList<>();
            parseModule(jdkRequires);

            // JDK requires grouped by the Utf8 entry holding their version
            Map<Integer, List<Requires>> groups = new LinkedHashMap<>();
            for (Requires r : jdkRequires) {
                groups.computeIfAbsent(r.versionIndex, k -> new ArrayList<>()).add(r);
            }

            List<String> modulesModified = new ArrayList<>();
            Set<String> foundVersions = new LinkedHashSet<>();
            Map<Integer, byte[]> overwritten = new HashMap<>();
            List<byte[]> appended = new ArrayList<>();
            Map<Integer, Integer> fieldPatches = new LinkedHashMap<>();

            for (Map.Entry<Integer, List<Requires>> group : groups.entrySet()) {
                int oldIndex = group.getKey();
                String oldVersion = utf8(oldIndex);
                if (oldVersion.equals(javaVersion)) {
                    continue;
                }
                boolean unshared = !opaque && !references.contains(oldIndex);
                int newIndex;
                if (javaVersion == null) {
                    newIndex = 0;
                    if (unshared) {
                        // the full JDK version must not stay in the class file
                        overwritten.put(oldIndex, encodeUtf8(""));
                    }
                } else if (unshared) {
                    newIndex = oldIndex;
                    overwritten.put(oldIndex, encodeUtf8(javaVersion));
                } else {
                    byte[] encoded = encodeUtf8(javaVersion);
                    newIndex = findUtf8(encoded);
                    if (newIndex < 0 && !appended.isEmpty()) {
                        newIndex = poolCount; // the release version was already appended for another group
                    } else if (newIndex < 0) {
                        newIndex = poolCount;
                        appended.add(encoded);
                    }
                }
                foundVersions.add(oldVersion);
                for (Requires r : group.getValue()) {
                    modulesModified.add(r.moduleName);
                    if (newIndex != oldIndex) {
                        fieldPatches.put(r.versionFieldPos, newIndex);
                    }
                }
            }

            if (modulesModified.isEmpty()) {
                return null;
            }
            if (poolCount + appended.size() > 0xFFFF) {
                throw new IllegalArgumentException("constant pool is full");
            }

            byte[] result = rebuild(overwritten, appended, fieldPatches);

            log.info(String.format(
                    "JDK-8318913 workaround: patched module-info.class requires version from %s to [%s] on %d JDK modules %s",
                    foundVersions, javaVersion, modulesModified.size(), modulesModified));
            return result;
        }

        private byte[] rebuild(Map<Integer, byte[]> overwritten, List<byte[]> appended, Map<Integer, Integer> patches)
                throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(data.length + 64);
            DataOutputStream out = new DataOutputStream(bytes);
            out.write(data, 0, 8);
            out.writeShort(poolCount + appended.size());
            for (int i = 1; i < poolCount; i++) {
                if (tags[i] == 0) {
                    continue; // second slot of a long or double
                }
                byte[] replacement = overwritten.get(i);
                if (replacement != null) {
                    out.writeByte(TAG_UTF8);
                    out.write(replacement);
                } else {
                    out.write(data, starts[i], ends[i] - starts[i]);
                }
            }
            for (byte[] encoded : appended) {
                out.writeByte(TAG_UTF8);
                out.write(encoded);
            }
            byte[] rest = Arrays.copyOfRange(data, poolEnd, data.length);
            for (Map.Entry<Integer, Integer> patch : patches.entrySet()) {
                int at = patch.getKey() - poolEnd;
                rest[at] = (byte) (patch.getValue() >>> 8);
                rest[at + 1] = (byte) patch.getValue().intValue();
            }
            out.write(rest);
            out.flush();
            return bytes.toByteArray();
        }

        // ---- parsing

        private void parseClass() {
            if (u4() != 0xCAFEBABE) {
                throw new IllegalArgumentException("not a class file");
            }
            u2(); // minor
            u2(); // major, deliberately not checked
            poolCount = u2();
            tags = new int[poolCount];
            starts = new int[poolCount];
            ends = new int[poolCount];
            for (int i = 1; i < poolCount; ) {
                int start = pos;
                int tag = u1();
                switch (tag) {
                    case TAG_UTF8:
                        skip(u2());
                        break;
                    case 3: // Integer
                    case 4: // Float
                        skip(4);
                        break;
                    case 5: // Long
                    case 6: // Double
                        skip(8);
                        break;
                    case 7: // Class
                    case 8: // String
                    case 16: // MethodType
                    case 19: // Module
                    case 20: // Package
                        references.add(u2());
                        break;
                    case 9: // Fieldref
                    case 10: // Methodref
                    case 11: // InterfaceMethodref
                    case 12: // NameAndType
                    case 17: // Dynamic
                    case 18: // InvokeDynamic
                        references.add(u2());
                        references.add(u2());
                        break;
                    case 15: // MethodHandle
                        u1();
                        references.add(u2());
                        break;
                    default:
                        throw new IllegalArgumentException("unknown constant pool tag " + tag + " at index " + i);
                }
                if ((tag == 5 || tag == 6) && i + 1 >= poolCount) {
                    throw new IllegalArgumentException("long or double in the last constant pool slot");
                }
                tags[i] = tag;
                starts[i] = start;
                ends[i] = pos;
                i += (tag == 5 || tag == 6) ? 2 : 1;
            }
            poolEnd = pos;

            u2(); // access_flags
            references.add(u2()); // this_class
            references.add(u2()); // super_class
            skip(2 * u2()); // interfaces
            for (int member = 0; member < 2; member++) { // fields, then methods
                int count = u2();
                for (int i = 0; i < count; i++) {
                    opaque = true;
                    skip(6);
                    skipAttributes();
                }
            }
            int attributes = u2();
            for (int i = 0; i < attributes; i++) {
                int nameIndex = u2();
                references.add(nameIndex);
                int length = u4();
                if (length < 0 || length > data.length - pos) {
                    throw new IllegalArgumentException("attribute length out of range");
                }
                int attributeStart = pos;
                int attributeEnd = pos + length;
                String name = utf8(nameIndex);
                if ("Module".equals(name)) {
                    if (moduleStart >= 0) {
                        throw new IllegalArgumentException("more than one Module attribute");
                    }
                    moduleStart = attributeStart;
                    moduleEnd = attributeEnd;
                } else if ("ModulePackages".equals(name)) {
                    int count = u2();
                    for (int j = 0; j < count; j++) {
                        references.add(u2());
                    }
                } else if ("ModuleMainClass".equals(name)) {
                    references.add(u2());
                } else if ("SourceFile".equals(name) || "ModuleTarget".equals(name)) {
                    references.add(u2());
                } else if ("RuntimeVisibleAnnotations".equals(name) || "RuntimeInvisibleAnnotations".equals(name)) {
                    int count = u2();
                    for (int j = 0; j < count; j++) {
                        readAnnotation();
                    }
                } else if ("Deprecated".equals(name) || "Synthetic".equals(name)) {
                    // no content, nothing referenced
                } else {
                    // an attribute that may hold a Utf8 index in a way that is not parsed here
                    opaque = true;
                }
                if (pos > attributeEnd) {
                    throw new IllegalArgumentException("attribute " + name + " is longer than its length");
                }
                pos = attributeEnd;
            }
        }

        /** JVMS 4.7.16: annotation structure; every constant pool index read is recorded as referenced. */
        private void readAnnotation() {
            references.add(u2()); // type_index
            int pairs = u2();
            for (int i = 0; i < pairs; i++) {
                references.add(u2()); // element_name_index
                readElementValue();
            }
        }

        /** JVMS 4.7.16.1: element_value structure. */
        private void readElementValue() {
            int tag = u1();
            switch (tag) {
                case 'B':
                case 'C':
                case 'D':
                case 'F':
                case 'I':
                case 'J':
                case 'S':
                case 'Z':
                case 's':
                case 'c':
                    references.add(u2()); // const_value_index or class_info_index
                    break;
                case 'e':
                    references.add(u2()); // type_name_index
                    references.add(u2()); // const_name_index
                    break;
                case '@':
                    readAnnotation();
                    break;
                case '[':
                    int count = u2();
                    for (int i = 0; i < count; i++) {
                        readElementValue();
                    }
                    break;
                default:
                    throw new IllegalArgumentException("unknown element_value tag " + tag);
            }
        }

        private void parseModule(List<Requires> jdkRequires) {
            pos = moduleStart;
            references.add(u2()); // module_name_index
            u2(); // module_flags
            int version = u2();
            if (version != 0) {
                references.add(version);
            }
            int count = u2();
            for (int i = 0; i < count; i++) {
                int requiresIndex = u2();
                u2(); // requires_flags
                int versionFieldPos = pos;
                int versionIndex = u2();
                references.add(requiresIndex);
                String name = moduleName(requiresIndex);
                if (versionIndex != 0 && (name.startsWith("java.") || name.startsWith("jdk."))) {
                    jdkRequires.add(new Requires(versionFieldPos, versionIndex, name));
                } else if (versionIndex != 0) {
                    references.add(versionIndex);
                }
            }
            for (int kind = 0; kind < 2; kind++) { // exports, then opens
                count = u2();
                for (int i = 0; i < count; i++) {
                    references.add(u2());
                    u2(); // flags
                    int targets = u2();
                    for (int j = 0; j < targets; j++) {
                        references.add(u2());
                    }
                }
            }
            count = u2();
            for (int i = 0; i < count; i++) {
                references.add(u2());
            }
            count = u2();
            for (int i = 0; i < count; i++) {
                references.add(u2());
                int providers = u2();
                for (int j = 0; j < providers; j++) {
                    references.add(u2());
                }
            }
            if (pos != moduleEnd) {
                throw new IllegalArgumentException("Module attribute length mismatch");
            }
        }

        private String moduleName(int index) {
            if (index <= 0 || index >= poolCount || tags[index] != TAG_MODULE) {
                throw new IllegalArgumentException("requires index " + index + " is not a CONSTANT_Module");
            }
            return utf8(((data[starts[index] + 1] & 0xFF) << 8) | (data[starts[index] + 2] & 0xFF));
        }

        private String utf8(int index) {
            if (index <= 0 || index >= poolCount || tags[index] != TAG_UTF8) {
                throw new IllegalArgumentException("index " + index + " is not a CONSTANT_Utf8");
            }
            try {
                return new DataInputStream(
                                new ByteArrayInputStream(data, starts[index] + 1, ends[index] - starts[index] - 1))
                        .readUTF();
            } catch (IOException e) {
                throw new IllegalArgumentException("malformed CONSTANT_Utf8 at index " + index, e);
            }
        }

        /** Returns the index of an existing Utf8 entry whose length and content equal {@code encoded}, or -1. */
        private int findUtf8(byte[] encoded) {
            for (int i = 1; i < poolCount; i++) {
                if (tags[i] == TAG_UTF8 && ends[i] - starts[i] == encoded.length + 1) {
                    boolean same = true;
                    for (int j = 0; j < encoded.length && same; j++) {
                        same = data[starts[i] + 1 + j] == encoded[j];
                    }
                    if (same) {
                        return i;
                    }
                }
            }
            return -1;
        }

        /** The Utf8 entry body: u2 length followed by the modified UTF-8 bytes. */
        private static byte[] encodeUtf8(String value) throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            new DataOutputStream(bytes).writeUTF(value);
            return bytes.toByteArray();
        }

        private void skipAttributes() {
            int count = u2();
            for (int i = 0; i < count; i++) {
                skip(2);
                int length = u4();
                if (length < 0) {
                    throw new IllegalArgumentException("attribute length out of range");
                }
                skip(length);
            }
        }

        private void skip(int length) {
            if (length < 0 || length > data.length - pos) {
                throw new IllegalArgumentException("truncated class file at offset " + pos);
            }
            pos += length;
        }

        private int u1() {
            if (pos >= data.length) {
                throw new IllegalArgumentException("truncated class file at offset " + pos);
            }
            return data[pos++] & 0xFF;
        }

        private int u2() {
            return (u1() << 8) | u1();
        }

        private int u4() {
            return (u2() << 16) | u2();
        }
    }
}
