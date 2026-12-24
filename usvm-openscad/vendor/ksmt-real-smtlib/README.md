# KSMT real arithmetic and trigonometry

The Kotlin sources match the union of three branches in
[ladisgin/ksmt](https://github.com/ladisgin/ksmt) based on KSMT 0.6.7.
The shared module comes from `feature/real-smtlib` at `45ad90a`.
The cvc5 and Z3 classes come from `feature/cvc5-trigonometry` at
`ed6d2b7` and `feature/z3-trigonometry` at `d32b44f`.
Both classes are needed in a separately built jar. The executable solvers
are separate dependencies. These sources compile against USVM's KSMT 0.5.26.
See [LICENSE](../../../LICENSE) and [NOTICE](../../../NOTICE.txt) for Apache 2.0 terms.

Refresh the complete `io` directory from `ksmt-real-smtlib/src/main/kotlin`
in the combined tree and compare it with `diff -r`. The optional Gradle
property `ksmtRealSmtlibJar` selects the externally built jar and excludes
this source directory.
