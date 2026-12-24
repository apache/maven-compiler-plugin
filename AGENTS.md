<!--
Licensed to the Apache Software Foundation (ASF) under one
or more contributor license agreements.  See the NOTICE file
distributed with this work for additional information
regarding copyright ownership.  The ASF licenses this file
to you under the Apache License, Version 2.0 (the
"License"); you may not use this file except in compliance
with the License.  You may obtain a copy of the License at

  http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing,
software distributed under the License is distributed on an
"AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
KIND, either express or implied.  See the License for the
specific language governing permissions and limitations
under the License.
-->

# AGENTS.md for maven-compiler-plugin

[CONTRIBUTING.md](CONTRIBUTING.md) covers the build, formatting and pull requests. In short: one concern per pull request, a bug fix carries a test that fails without it, and ask on the issue or the [dev list](https://maven.apache.org/mailing-lists.html) before changing a parameter, a default or user-visible behaviour. This file adds only what is easy to miss here.

- This is the Maven 3 line; the Maven 4 line is on `maven-compiler-plugin-4.x`. New work targets `master`, and a change that also applies to Maven 4 is forward-ported.
- The plugin builds against the Maven 3.9 API and runs on Maven 3.9.0 and later. Do not use Maven 3.10 or Resolver 2.x API.
- Changes to incremental compilation (`incrementalCompilation`, stale-source detection) need a compatibility argument and a test in the pull request, because they change what users rebuild. Log per-file recompilation and change-detection decisions at debug level.
- An integration test's `verify.groovy` asserts the behaviour under test, not only that the build succeeded. Run one test with `mvn -P run-its verify -Dinvoker.test=<directory under src/it>`.
- Mojo parameter names, types and defaults, and mojo class names, are public API. Keep the protected methods of the mojo classes for subclasses.
- Write one sentence per line in Javadoc and site Markdown, so a diff shows which sentence changed.

## Security

Report a vulnerability privately, as [SECURITY.md](SECURITY.md) describes. If you scan this repository, read that file and the threat model it links before you report an issue.
