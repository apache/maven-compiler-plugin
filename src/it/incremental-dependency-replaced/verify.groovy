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
def content = new File( basedir, 'build.log' ).text
assert content.contains( 'COMPILATION ERROR' )
assert content.contains( 'Recompiling all files because some dependencies changed' )

// The last build uses the same library as the first build, after a failed compilation with another library.
def loader = new URLClassLoader( [ new File( basedir, 'client/target/classes' ).toURI().toURL() ] as URL[], (ClassLoader) null )
try {
    def value = loader.loadClass( 'it.LibraryVersion' ).getDeclaredField( 'VALUE' )
    value.accessible = true
    assert value.get( null ) == 1 : 'Class written by the failed compilation'
} finally {
    loader.close()
}
assert content.contains( 'Recompiling all files because the previous rebuild did not complete' )

// Three modules in the second build, then the two libraries in the third and fourth builds.
assert content.count( 'Nothing to compile - all classes are up to date.' ) == 7
