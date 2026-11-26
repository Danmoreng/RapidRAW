plugins {
    kotlin("jvm") version "2.4.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.0"
    id("org.jetbrains.compose") version "1.11.1"
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation("org.jetbrains.compose.material3:material3:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("net.java.dev.jna:jna:5.19.1")
    implementation("com.drewnoakes:metadata-extractor:2.19.0")
}

val nativeProject = layout.projectDirectory.dir("native")
val previewLibrary = nativeProject.file("target/debug/librapidraw_compose_preview.so")
val buildPreview = tasks.register<Exec>("buildPreview") {
    workingDir(nativeProject)
    commandLine("cargo", "build", "--locked", "--target-dir", nativeProject.dir("target").asFile.path)
    inputs.files(nativeProject.file("Cargo.toml"), nativeProject.file("Cargo.lock"))
    inputs.dir(nativeProject.dir("src"))
    outputs.file(previewLibrary)
}

compose.desktop {
    application {
        mainClass = "rapidraw.compose.MainKt"
        jvmArgs += "-Drapidraw.preview.library=${previewLibrary.asFile.absolutePath}"
    }
}

tasks.withType<JavaExec>().configureEach {
    if (name == "run") dependsOn(buildPreview)
}
