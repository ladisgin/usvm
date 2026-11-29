plugins {
    id("usvm.kotlin-conventions")
    application
}

application {
    mainClass.set("org.usvm.openscad.FrontendCliKt")
}

dependencies {
    implementation(project(":usvm-core"))
    implementation(Libs.gson)
}
