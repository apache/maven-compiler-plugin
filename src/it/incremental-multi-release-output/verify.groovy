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

// For each build, the identifiers of the executions which compiled something.
def builds = []
def current = null
def id = null
new File( basedir, 'build.log' ).eachLine { line ->
    def header = line =~ /compiler:[^:]+:(?:compile|testCompile) \(([^)]*)\) @/
    if ( header.find() ) {
        id = header.group( 1 )
        if ( id == 'default-compile' ) {
            current = []
            builds << current
        }
        current << id
    } else if ( line.contains( 'Nothing to compile - all classes are up to date.' ) ) {
        current.remove( id )
    }
}
def all = [ 'default-compile', 'compile-java16', 'compile-java17', 'default-testCompile' ]
assert builds == [
    all,
    [], // No change.
    all, // New method in the base version.
    [],
    [ 'compile-java16', 'compile-java17', 'default-testCompile' ], // New method in a class for Java 16.
    [],
    // New method in a class for Java 17 which uses a method missing in the base version of another class.
    [ 'compile-java17', 'default-testCompile' ],
    []
]
