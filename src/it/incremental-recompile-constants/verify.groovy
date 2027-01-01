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
def loader = new URLClassLoader( [ new File( basedir, 'target/classes' ).toURI().toURL() ] as URL[], (ClassLoader) null )
try {
    def accept = loader.loadClass( 'it.CaseLabel' ).getMethod( 'accept', int.class )
    assert accept.invoke( null, 2 ) : 'CaseLabel uses the old value of the constant'
    assert !accept.invoke( null, 1 ) : 'CaseLabel uses the old value of the constant'
    def annotation = loader.loadClass( 'it.Annotated' ).annotations.find { it.annotationType().name == 'it.Code' }
    assert annotation.annotationType().getMethod( 'value' ).invoke( annotation ) == 2 : 'Annotated uses the old value of the constant'
} finally {
    loader.close()
}

assert new File( basedir, 'build.log' ).text.contains( 'Recompiling all files because a source file declaring constants' )
