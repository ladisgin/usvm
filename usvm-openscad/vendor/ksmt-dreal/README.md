# KSMT dReal module

The Kotlin files here match `ksmt-dreal/src/main/kotlin` at local KSMT
commit `77b1e63ca38a38334453ab106db366f407179b2e`, based on
[UnitTestBot/ksmt 0.5.26](https://github.com/UnitTestBot/ksmt/tree/0.5.26).
They compile against the same `ksmt-core` version used by USVM.
The module is distributed under Apache 2.0. See [LICENSE](../../../LICENSE)
and [NOTICE](../../../NOTICE.txt). The dReal executable is a separate dependency.

To refresh the snapshot, copy the complete `io` directory from the module
and check with `diff -r` before running the module tests and both USVM builds.
The optional Gradle property `ksmtDrealJar` selects the separately built jar
and excludes this source directory.
