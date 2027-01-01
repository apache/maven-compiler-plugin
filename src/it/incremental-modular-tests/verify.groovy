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
// The source file of the two helpers and the tests which use them are recompiled, not the unrelated test.
// This is done twice. Each time is followed by the compilation of all tests, first because the value of a constant
// changed, then because the compilation failed while a modified source file declares a constant.
assert content.count( 'Compiling 3 modified source files.' ) == 2
assert content.count( 'Recompiling all files because' ) == 2
// The main classes and the tests in the two builds without change, then the main classes in the last two builds.
assert content.count( 'Nothing to compile - all classes are up to date.' ) == 6
// The layout is the one of Maven 3, without module name.
assert new File( basedir, 'target/test-classes/it/Helper.class' ).exists()
assert !new File( basedir, 'target/test-classes/it/it' ).exists()
