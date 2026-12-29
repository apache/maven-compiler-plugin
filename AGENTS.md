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

# Maven Compiler Plugin

- Target `master` (Maven 3). Forward-port applicable changes to `maven-compiler-plugin-4.x`. Support Maven 3.9.0. Avoid Maven 3.10 and Resolver 2 APIs.
- Discuss parameter, default and behavior changes first on the issue or [dev list](https://maven.apache.org/mailing-lists.html). Preserve mojo class names, parameter names, types and defaults, and all protected mojo methods, including those with no known callers.
- For incremental compilation or stale-source changes, explain compatibility and test which sources rebuild after an edit and on an unchanged rebuild. Log per-file decisions at debug level.
- Run `mvn -P run-its verify -Dinvoker.test=<directory under src/it>`. Assert behavior in `verify.groovy` beyond build success.
- Write one sentence per line in Javadoc and site Markdown.

Follow [CONTRIBUTING.md](CONTRIBUTING.md). Keep one concern per PR and show failing then passing regression tests.

## Security

Report vulnerabilities privately via [SECURITY.md](SECURITY.md). Before reporting scan findings, read it and the linked threat model.

## Regression checks

For incremental compilation, change one source after a clean build and check the resulting
class files against a fresh build.
