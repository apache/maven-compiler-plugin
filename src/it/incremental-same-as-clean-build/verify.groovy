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

// The comparison of class files is done by the "reference" module. This script only verifies which edits
// caused a full rebuild: neither a method body nor a method signature should, even in a file declaring constants.
def content = new File( basedir, 'build.log' ).text
assert content.count( 'Recompiling all files because a source file declaring constants or annotations changed' ) == 3
// No full rebuild for another reason. The only other occurrence would be a cache that cannot be reused.
assert content.count( 'Recompiling all files because' ) == 3
