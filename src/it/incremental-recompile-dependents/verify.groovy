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
def logFile = new File( basedir, 'build.log' )
assert logFile.exists()
def content = logFile.text

// The modification of Service must cause the recompilation of Service and Client, but not Utils.
assert content.contains( 'Compiling 2 modified source files.' ) :
        'Expected Service and its dependent Client to be recompiled'
assert !content.contains( 'Recompiling all files' ) :
        'The modification of a single class caused a full rebuild'

// The build log contains the output of all invocations. Check the files listed by the last compilation.
def marker = 'The source files to compile are:'
def lastList = content.substring( content.lastIndexOf( marker ) + marker.length() )
        .readLines().drop( 1 ).takeWhile { it.startsWith( ' ' ) }*.trim()
def compiled = lastList.collect { new File( it ).name } as Set
assert compiled == [ 'Service.java', 'Client.java' ] as Set : "Unexpected files recompiled: $compiled"

// Verify also with the modification times of the class files recorded after the first build.
def times = new Properties()
new File( basedir, 'target/class-times.properties' ).withInputStream { times.load( it ) }
def lastModified = { name -> new File( basedir, "target/classes/it/${name}.class" ).lastModified() }
assert lastModified( 'Utils' )   == times.getProperty( 'Utils' ).toLong()   : 'Utils.class should not have been rewritten'
assert lastModified( 'Service' ) >  times.getProperty( 'Service' ).toLong() : 'Service.class should have been rewritten'
assert lastModified( 'Client' )  >  times.getProperty( 'Client' ).toLong()  : 'Client.class should have been rewritten'
