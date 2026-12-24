# KSMT MathSAT module

These Kotlin files match `ksmt-mathsat/src/main/kotlin` from local KSMT
commit `74d60ddb602d8f12876725f525a96a8634b47e14`, based on
[UnitTestBot/ksmt 0.5.26](https://github.com/UnitTestBot/ksmt/tree/0.5.26).
The source adapter is distributed under Apache 2.0. See [LICENSE](../../../LICENSE)
and [NOTICE](../../../NOTICE.txt).

The [MathSAT executable](https://mathsat.fbk.eu/download.html) is a separate
dependency with its own license for research and evaluation. It is not bundled.

To update this snapshot, refresh the whole `io` directory from the module
and verify it using `diff -r`. Test the standalone build and the separate
KSMT JAR selected by the `ksmtMathSatJar` Gradle property.
