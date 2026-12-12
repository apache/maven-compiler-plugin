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

new File(basedir, 'target/classes/Target.class').withDataInputStream { input ->
  assert input.readInt() == 0xCAFEBABE as int
  input.readUnsignedShort()
  assert input.readUnsignedShort() == 55 // Java 11, after initially targeting Java 8
}

def buildLog = new File(basedir, 'build.log').text
// The changed source/target triggers a recompile.
assert buildLog.contains('changed compilation target')

// The unchanged third build remains up to date.
assert buildLog.count('Nothing to compile - all classes are up to date.') == 1
