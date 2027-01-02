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

def value = { String className, String... directories ->
    def urls = directories.collect { new File( basedir, it ).toURI().toURL() } as URL[]
    def type = new URLClassLoader( urls, ClassLoader.platformClassLoader ).loadClass( className )
    assert type.declaredMethods.any { it.name == 'added' } // Ensure that the modified source file has been compiled.
    return type.getMethod( 'value' ).invoke( null )
}
def forJava17 = 'target/classes/META-INF/versions/17'
assert value( 'it.Top', "class-path/$forJava17", 'class-path/target/classes' ) == 117
assert value( 'it.Top', "module/$forJava17", 'module/target/classes' ) == 117
assert value( 'it.TopTest', 'class-path/target/test-classes', 'class-path/target/classes' ) == 1003

// The above checks are useful only if the other classes have not been recompiled.
def partial = new File( basedir, 'build.log' ).readLines().count { it.contains( 'Compiling 1 modified source file.' ) }
assert partial == 3
