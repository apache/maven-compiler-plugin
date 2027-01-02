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

// One entry for each execution of a compile goal, in order, over all builds.
def executions = []
def current = null
new File( basedir, 'build.log' ).eachLine { line ->
    def header = line =~ /compiler:[^:]+:(?:compile|testCompile) \([^)]*\) @ (\S+)/
    if ( header.find() ) {
        current = [ id: header.group(1) + ( line.contains( ':testCompile' ) ? '/test' : '/main' ), log: new StringBuilder() ]
        executions << current
    } else if ( line.contains( 'BUILD ' ) ) {
        current = null
    } else if ( current != null ) {
        current.log.append( line ).append( '\n' )
    }
}
def of = { String id -> executions.findAll { it.id == id }.collect { it.log.toString() } }
def nothing = 'Nothing to compile - all classes are up to date.'
def rebuild = 'Recompiling all files because some dependencies changed'
def sameApi = ~/The API of .*classes did not change\./

def downstream = of( 'downstream/main' )
def upstreamTest = of( 'upstream/test' )
assert downstream.size() == 5
assert upstreamTest.size() == 5

// After the change of a method body in the upstream module.
assert !of( 'upstream/main' )[1].contains( nothing )
assert downstream[1].contains( nothing )
assert downstream[1] =~ sameApi
assert upstreamTest[1].contains( nothing )
assert upstreamTest[1] =~ sameApi

// A forked compiler may run annotation processors, and doclint verifies links to private members.
for ( id in [ 'forked/main', 'doclint/main' ] ) {
    def log = of( id )
    assert log.size() == 4
    assert log[1].contains( rebuild )
    assert log[2].contains( nothing )
}

// Without any change, the dependencies are seen as identical to the ones saved by the previous build.
assert downstream[2].contains( nothing )
assert !( downstream[2] =~ sameApi )
assert upstreamTest[2].contains( nothing )
assert !( upstreamTest[2] =~ sameApi )

// After the change of a constant.
assert downstream[3].contains( rebuild )
assert !downstream[3].contains( nothing )
assert upstreamTest[3].contains( rebuild )

// After the change of a signature.
assert downstream[4].contains( rebuild )
def content = new File( basedir, 'build.log' ).text
assert content.contains( 'COMPILATION ERROR' )
assert content =~ /downstream[\/\\]src[\/\\]main[\/\\]java[\/\\]down[\/\\]User\.java/

// An automatically started compiler plugin can execute code from a different dependency.
def consumer = of( 'consumer/main' )
assert consumer[0].contains( 'Observer saw 10' )
assert consumer[1].contains( 'Observer saw 11' )
assert consumer[2].contains( nothing )
