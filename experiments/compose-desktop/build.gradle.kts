import groovy.json.JsonSlurper

plugins {
    kotlin("jvm") version "2.4.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.0"
    id("org.jetbrains.compose") version "1.12.2"
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(compose.desktop.currentOs)
    // Exposes the alert dialog window override and remains compatible with Compose 1.12.
    implementation("org.jetbrains.compose.material3:material3:1.12.0-alpha03")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.10.0")
    implementation("net.java.dev.jna:jna:5.19.1")
    implementation("com.drewnoakes:metadata-extractor:2.19.0")
}

val nativeProject = layout.projectDirectory.dir("native")
// The Linux build can use a filesystem with executable files while reading shared sources.
val localBuildRoot = providers.gradleProperty("rapidraw.localBuildRoot").orNull?.let { file(it) }
if (localBuildRoot != null) {
    layout.buildDirectory.set(localBuildRoot.resolve("build"))
}
val nativeTarget = localBuildRoot?.resolve("cargo-target") ?: nativeProject.dir("target").asFile
val localBuildJdk = localBuildRoot?.let { file(System.getProperty("java.home")) }
val windowsX64 = System.getProperty("os.name").startsWith("Windows", ignoreCase = true) &&
    System.getProperty("os.arch") in listOf("amd64", "x86_64")
val libraryName = System.mapLibraryName("rapidraw_compose_preview")
val previewLibrary = nativeTarget.resolve("debug/$libraryName")
val packageResources = layout.buildDirectory.dir("generated/package-resources")
val appIcons = layout.projectDirectory.dir("../../src-tauri/icons")
val distributableName = "RapidRAW-Compose"

tasks.processResources {
    from(appIcons) {
        include("32x32.png", "64x64.png", "icon.png")
        into("rapidraw/icons")
    }
}

val buildPreview = tasks.register<Exec>("buildPreview") {
    workingDir(nativeProject)
    commandLine("cargo", "build", "--locked", "--target-dir", nativeTarget.path)
    inputs.files(nativeProject.file("Cargo.toml"), nativeProject.file("Cargo.lock"))
    inputs.dir(nativeProject.dir("src"))
    val upstream = layout.projectDirectory.dir("../../src-tauri")
    inputs.dir(upstream.dir("src/decode"))
    inputs.dir(upstream.dir("lensfun_db"))
    inputs.files(
        upstream.file("src/masks/shapes.rs"),
        upstream.file("src/masks/face.rs"),
        upstream.file("src/library/culling/quality.rs"),
        upstream.file("src/masks/morphology.rs"),
        upstream.file("src/ai/segmentation.rs"),
        upstream.file("src/ai/guided_filter.rs"),
        upstream.file("src/ai/bm3d.rs"),
        upstream.file("src/ai/denoise_post.rs"),
        upstream.file("src/ai/denoise_grid.rs"),
        upstream.file("src/ai/tiling.rs"),
        upstream.file("src/ai/esam3.rs"),
        upstream.file("src/adjustments/lens_profile.rs"),
        upstream.file("src/adjustments/guided_perspective_math.rs"),
        upstream.file("src/adjustments/line_math.rs"),
        upstream.file("src/adjustments/straighten_detection.rs"),
        upstream.file("src/retouch/clone_heal.rs"),
        upstream.file("src/merge/raster.rs"),
        upstream.file("src/merge/focus/align.rs"),
        upstream.file("src/render/lens_warp.rs"),
        upstream.file("src/shaders/lens_warp.wgsl"),
        upstream.file("src/render/agx.rs"),
        upstream.file("src/render/color_space.rs"),
        upstream.file("src/render/color_grading.rs"),
        upstream.file("src/render/scope_analysis.rs"),
        upstream.file("src/shaders/color_grading.wgsl"),
        upstream.file("src/render/monochrome.rs"),
        upstream.file("src/shaders/hue_ranges.wgsl"),
        upstream.file("src/shaders/monochrome.wgsl"),
        upstream.file("src/render/lut_table.rs"),
        upstream.file("src/shaders/lut_table.wgsl"),
        upstream.file("src/render/hdr.rs"),
        upstream.file("src/shaders/raw_display.wgsl"),
        upstream.file("src/shaders/detail.wgsl"),
        upstream.file("src/shaders/color.wgsl"),
        upstream.file("src/shaders/demosaic.wgsl"),
        upstream.file("src/shaders/hot_pixels.wgsl"),
        upstream.file("src/metadata/photo_exif.rs"),
        upstream.file("src/metadata/tiff_metadata.rs"),
        upstream.file("src/shaders/develop.wgsl"),
    )
    inputs.dir(upstream.dir("icc"))
    outputs.file(previewLibrary)
}

val stagePreview = tasks.register<Sync>("stagePreview") {
    dependsOn(buildPreview)
    from(previewLibrary)
    providers.environmentVariable("RAPIDRAW_ONNX_RUNTIME").orNull?.takeIf(String::isNotBlank)?.let { location ->
        val runtime = file(location)
        val runtimeName = if (windowsX64) "onnxruntime.dll" else "libonnxruntime.so"
        from(runtime) { rename { runtimeName } }
        from(runtime.parentFile.resolve("ONNX-RUNTIME-LICENSE.txt"))
        from(runtime.parentFile.resolve("ONNX-RUNTIME-THIRD-PARTY-NOTICES.txt"))
        if (windowsX64) {
            from(runtime.parentFile) {
                include("DirectML.dll", "onnxruntime_providers_shared.dll", "DIRECTML-*.txt")
            }
        }
    }
    providers.environmentVariable("RAPIDRAW_ONNX_WEBGPU").orNull?.takeIf(String::isNotBlank)?.let { location ->
        val plugin = file(location)
        if (windowsX64) {
            from(plugin) { rename { "onnxruntime_providers_webgpu.dll" } }
            from(plugin.parentFile) {
                include("dxcompiler.dll", "D3D12/*.dll", "WEBGPU-LICENSE.txt", "WEBGPU-THIRD-PARTY-NOTICES.txt")
            }
        } else {
            from(plugin) { rename { "libonnxruntime_providers_webgpu.so" } }
            from(plugin.parentFile.resolve("LICENSE")) { rename { "WEBGPU-LICENSE.txt" } }
            from(plugin.parentFile.resolve("ThirdPartyNotices.txt")) { rename { "WEBGPU-THIRD-PARTY-NOTICES.txt" } }
        }
    }
    into(packageResources.map { it.dir("common/native") })
}

val stagePeople = tasks.register<Sync>("stagePeople") {
    val manifestFile = nativeProject.file("src/people-model.json").asFile
    val manifest = JsonSlurper().parse(manifestFile) as Map<*, *>
    val revision = (manifest["revision"] as String).take(12)
    from(manifestFile)
    providers.environmentVariable("RAPIDRAW_PEOPLE_MODELS").orNull?.takeIf(String::isNotBlank)?.let { models ->
        for (entry in manifest["files"] as List<*>) {
            val asset = file(models).resolve((entry as Map<*, *>)["path"] as String)
            inputs.file(asset)
            from(asset)
        }
    }
    into(packageResources.map { it.dir("common/models/people-$revision") })
}

compose.desktop {
    application {
        mainClass = "rapidraw.compose.MainKt"
        if (localBuildJdk != null) {
            javaHome = localBuildJdk.path
        }
        nativeDistributions {
            packageName = distributableName
            packageVersion = "0.1.0"
            appResourcesRootDir.set(packageResources)
            linux { iconFile.set(appIcons.file("icon.png")) }
            windows { iconFile.set(appIcons.file("icon.ico")) }
            modules("java.desktop", "java.logging", "java.net.http", "jdk.crypto.ec", "jdk.unsupported")
        }
    }
}

tasks.withType<JavaExec>().configureEach {
    if (name == "run") {
        dependsOn(buildPreview)
        jvmArgs("-Drapidraw.preview.library=${previewLibrary.absolutePath}")
    }
}

tasks.matching { it.name == "prepareAppResources" }.configureEach {
    dependsOn(stagePreview, stagePeople)
}

tasks.matching { it.name == "createDistributable" }.configureEach {
    dependsOn(stagePreview, stagePeople)
    inputs.dir(packageResources)
}

if (localBuildJdk != null) {
    tasks.matching { it.name in listOf("createRuntimeImage", "createDistributable") }.configureEach {
        inputs.file(localBuildJdk.resolve("release"))
    }
}

if (windowsX64) {
    tasks.register<Zip>("packagePortableWindows") {
        group = "distribution"
        description = "Package the Windows x64 editor and its bundled runtime in a portable ZIP."
        dependsOn("createDistributable")
        from(layout.buildDirectory.dir("compose/binaries/main/app/$distributableName")) {
            into(distributableName)
        }
        archiveFileName.set("rapidraw-compose-windows-x64.zip")
        destinationDirectory.set(layout.buildDirectory.dir("compose/portable"))
    }
}
