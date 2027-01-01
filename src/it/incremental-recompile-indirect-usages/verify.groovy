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
assert !content.contains( 'Recompiling all files' ) : 'The modification of a class caused a full rebuild'

// The build log contains the output of all invocations. Check the files listed by the last compilation.
def marker = 'The source files to compile are:'
def lastList = content.substring( content.lastIndexOf( marker ) + marker.length() )
        .readLines().drop( 1 ).takeWhile { it.startsWith( ' ' ) }*.trim()
def compiled = lastList.collect { new File( it ).name } as Set
assert compiled == [ 'Service.java', 'InAnonymousClass.java', 'InFieldType.java',
        'InTypeArgument.java' ] as Set : "Unexpected files recompiled: $compiled"
