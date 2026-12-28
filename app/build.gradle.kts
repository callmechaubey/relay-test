// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val rustAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64")

android {
    namespace = "org.teleset.app"
    compileSdk = libs.versions.compileSdk.get().toInt()
    compileSdkMinor = libs.versions.compileSdkMinor.get().toInt()
    ndkVersion = libs.versions.ndk.get()

    defaultConfig {
        applicationId = "org.teleset.app"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += rustAbis }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }
}

/**
 * Builds the Rust core for every ABI with cargo-ndk. Always an optimised build:
 * the core sits on the video and input hot paths, so a debug build would distort
 * latency measurements even in debug APKs.
 */
abstract class CargoNdkBuild : DefaultTask() {
    @get:Inject abstract val execOps: ExecOperations

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Input abstract val abis: ListProperty<String>
    @get:Input abstract val platform: Property<Int>
    @get:Internal abstract val crateDir: DirectoryProperty
    @get:Internal abstract val ndkDir: DirectoryProperty
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun build() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()
        val cargoBin = File(System.getProperty("user.home"), ".cargo/bin")
        execOps.exec {
            workingDir = crateDir.get().asFile
            environment("ANDROID_NDK_HOME", ndkDir.get().asFile.absolutePath)
            environment("PATH", "${cargoBin.absolutePath}${File.pathSeparator}${System.getenv("PATH")}")
            commandLine(
                buildList {
                    add("cargo"); add("ndk")
                    abis.get().forEach { add("-t"); add(it) }
                    add("--platform"); add(platform.get().toString())
                    add("-o"); add(out.absolutePath)
                    add("build"); add("--release")
                },
            )
        }
    }
}

val cargoBuild = tasks.register<CargoNdkBuild>("cargoBuild") {
    val core = rootProject.layout.projectDirectory.dir("core")
    crateDir.set(core)
    sources.from(core.file("Cargo.toml"), core.file("Cargo.lock"), core.dir("src"))
    abis.set(rustAbis)
    platform.set(libs.versions.minSdk.get().toInt())
    ndkDir.set(androidComponents.sdkComponents.ndkDirectory)
    outputDir.set(layout.buildDirectory.dir("rustJniLibs"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.jniLibs?.addGeneratedSourceDirectory(cargoBuild, CargoNdkBuild::outputDir)
    }
}

/**
 * Builds the embedded tailnet library (Go, `tailnet/`) into `libs/tailnet.aar` with gomobile,
 * through tools/tailnet/build-aar.sh. Reruns only when the Go sources or module files change.
 */
abstract class GoMobileBind : DefaultTask() {
    @get:Inject abstract val execOps: ExecOperations

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Internal abstract val script: RegularFileProperty
    @get:OutputFile abstract val aar: RegularFileProperty

    @TaskAction
    fun build() {
        execOps.exec { commandLine(script.get().asFile.absolutePath) }
    }
}

val tailnetAar = tasks.register<GoMobileBind>("tailnetAar") {
    val module = rootProject.layout.projectDirectory.dir("tailnet")
    sources.from(module.asFileTree.matching { include("*.go", "go.mod", "go.sum") })
    script.set(rootProject.layout.projectDirectory.file("tools/tailnet/build-aar.sh"))
    aar.set(layout.projectDirectory.file("libs/tailnet.aar"))
}

dependencies {
    implementation(project(":helper"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(files(tailnetAar.flatMap { it.aar }))

    testImplementation(libs.junit)
}
