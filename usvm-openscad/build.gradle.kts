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

dependencies {
    implementation(project(":usvm-core"))
    implementation(Libs.gson)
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
