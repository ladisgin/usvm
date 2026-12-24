# KSMT dReal module

The Kotlin files here match `ksmt-dreal/src/main/kotlin` from
[ladisgin/ksmt](https://github.com/ladisgin/ksmt) at commit `de28ecf`
on `feature/dreal-intervals`, based on KSMT 0.6.7.
They compile against USVM's KSMT 0.5.26.
The module is distributed under Apache 2.0. See [LICENSE](../../../LICENSE)
and [NOTICE](../../../NOTICE.txt). The dReal executable is a separate dependency.

To refresh the snapshot, copy the complete `io` directory from the module
and check with `diff -r` before running the module tests and both USVM builds.
The optional Gradle property `ksmtDrealJar` selects the separately built jar
and excludes this source directory.
