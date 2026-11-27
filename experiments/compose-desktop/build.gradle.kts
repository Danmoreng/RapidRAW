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
    val upstream = layout.projectDirectory.dir("../../src-tauri")
    inputs.dir(upstream.dir("src/decode"))
    inputs.dir(upstream.dir("lensfun_db"))
    inputs.files(
        upstream.file("src/adjustments/lens_profile.rs"),
        upstream.file("src/adjustments/guided_perspective_math.rs"),
        upstream.file("src/adjustments/line_math.rs"),
        upstream.file("src/adjustments/straighten_detection.rs"),
        upstream.file("src/retouch/clone_heal.rs"),
        upstream.file("src/render/lens_warp.rs"),
        upstream.file("src/shaders/lens_warp.wgsl"),
        upstream.file("src/render/agx.rs"),
        upstream.file("src/render/color_space.rs"),
        upstream.file("src/render/hdr.rs"),
        upstream.file("src/shaders/raw_display.wgsl"),
        upstream.file("src/shaders/detail.wgsl"),
        upstream.file("src/shaders/color.wgsl"),
        upstream.file("src/shaders/demosaic.wgsl"),
        upstream.file("src/metadata/photo_exif.rs"),
        upstream.file("src/metadata/tiff_metadata.rs"),
        upstream.file("src/shaders/develop.wgsl"),
    )
    inputs.dir(upstream.dir("icc"))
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
