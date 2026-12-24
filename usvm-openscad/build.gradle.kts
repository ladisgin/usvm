plugins {
    id("usvm.kotlin-conventions")
    application
}

application {
    mainClass.set("org.usvm.openscad.FrontendCliKt")
    applicationDistribution.into("python") {
        from("src/main/python") { include("*.py") }
        from(zipTree("vendor/python-dependencies.zip"))
    }
}

// Use the matching source snapshot for standalone builds. A local KSMT
// build can supply its module jar to exercise the published API directly.
val ksmtDRealJar = providers.gradleProperty("ksmtDrealJar").orNull
if (ksmtDRealJar == null) {
    kotlin.sourceSets.getByName("main").kotlin.srcDir("vendor/ksmt-dreal")
}

val ksmtRealSmtlibJar = providers.gradleProperty("ksmtRealSmtlibJar").orNull
if (ksmtRealSmtlibJar == null) {
    kotlin.sourceSets.getByName("main").kotlin.srcDir("vendor/ksmt-real-smtlib")
}

val ksmtMathSatJar = providers.gradleProperty("ksmtMathSatJar").orNull
if (ksmtMathSatJar == null) {
    kotlin.sourceSets.getByName("main").kotlin.srcDir("vendor/ksmt-mathsat")
}

dependencies {
    if (ksmtRealSmtlibJar != null) implementation(files(ksmtRealSmtlibJar))
    if (ksmtDRealJar != null) implementation(files(ksmtDRealJar))
    if (ksmtMathSatJar != null) implementation(files(ksmtMathSatJar))
    implementation(project(":usvm-core"))
    implementation(Libs.gson)
}

// On POSIX the source frontend only needs Python. Start the JVM lazily,
// when the frontend actually has a machine query. Keep Gradle's symlink
// resolution, Java options and classpath for the machine subcommands.
tasks.startScripts {
    doLast {
        val file = unixScript
        val script = file.readText()
        val anchor = "\nCLASSPATH="
        check(anchor in script) { "Unexpected Gradle launcher layout" }
        val dispatch = """
            if [ "${'$'}cygwin" = false ] && [ "${'$'}msys" = false ]; then
                case "${'$'}1" in
                    analyze|inspect)
                        export USVM_OPENSCAD_MACHINE="${'$'}APP_HOME/bin/usvm-openscad"
                        python=${'$'}(command -v "${'$'}{USVM_OPENSCAD_PYTHON-python3}" 2>/dev/null)
                        if [ ! -f "${'$'}python" ] || [ ! -x "${'$'}python" ]; then
                            echo "Set USVM_OPENSCAD_PYTHON to a Python 3.11+ executable." >&2
                            exit 2
                        fi
                        exec "${'$'}python" -E -S -B "${'$'}APP_HOME/python/source_pipeline.py" "${'$'}@"
                        ;;
                esac
            fi
        """.trimIndent()
        file.writeText(script.replaceFirst(anchor, "\n$dispatch\n$anchor"))
    }
}

tasks.register<Exec>("sourceTest") {
    group = "verification"
    description = "Exercise OpenSCAD source inputs through the installed CLI."
    val distribution = tasks.named<Sync>("installDist")
    dependsOn(distribution)
    val windows = File.separatorChar == '\\'
    val launcher = if (windows) "usvm-openscad.bat" else "usvm-openscad"
    environment("USVM_OPENSCAD_TEST_CLI", distribution.get().destinationDir.resolve("bin/$launcher"))
    environment("PYTHONPATH", listOf(file("src/main/python"), file("vendor/python-dependencies.zip"))
        .joinToString(File.pathSeparator))
    val python = System.getenv("USVM_OPENSCAD_PYTHON") ?: if (windows) "python" else "python3"
    commandLine(python, "-B", "-S", "-m", "unittest", "discover", "-s", "src/test/python")
}
