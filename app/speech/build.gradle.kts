// soniqo/speech-android's SDK, copied from v0.0.29 (see UPSTREAM.md). The Kotlin layer builds from
// this copy. Its native libraries (speech-core, ONNX Runtime, LiteRT) are taken from soniqo's own
// published AAR of the same tag, because building speech-core needs NDK r29, CMake 4.1 and ONNX
// Runtime headers, more than bjslab's 2 GiB build slot holds.
// shortcut: native code is prebuilt, not built from src/main/cpp; build it from source (soniqo's
// setup.sh + externalNativeBuild) when Radio first needs to change speech-core or the JNI bridge.

import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "audio.soniqo.speech"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        minSdk = 31
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Our tests of the one change made to the copy (UPSTREAM.md). Android stubs return defaults so a
    // plain ContextWrapper can stand in for the app's files directory.
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

/** soniqo's published AAR for the copied tag. Only its jni/ folder is used. */
val soniqoNative: Configuration by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}

dependencies {
    soniqoNative("audio.soniqo:speech:${libs.versions.soniqoSpeech.get()}@aar")

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.core.ktx)

    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
}

/** Unpacks the AAR's arm64-v8a native libraries after checking the AAR's SHA-256. */
abstract class ExtractSoniqoNative : DefaultTask() {
    @get:InputFiles
    abstract val aar: ConfigurableFileCollection

    @get:Input
    abstract val sha256: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Inject
    abstract val archives: ArchiveOperations

    @get:Inject
    abstract val files: FileSystemOperations

    @TaskAction
    fun extract() {
        val file = aar.singleFile
        val actual = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        check(actual == sha256.get()) { "soniqo AAR checksum mismatch: expected ${sha256.get()}, got $actual ($file)" }
        files.sync {
            from(archives.zipTree(file)) {
                include("jni/arm64-v8a/*.so")
                eachFile { path = path.removePrefix("jni/") }
                includeEmptyDirs = false
            }
            into(outputDir)
        }
    }
}

val extractSoniqoNative = tasks.register<ExtractSoniqoNative>("extractSoniqoNative") {
    aar.from(soniqoNative)
    // sha256 of audio.soniqo:speech:0.0.29 from Maven Central, checked 2026-12-13.
    sha256.set("6a216af6b48671a29130455ac37c9c93403a04cb291d205d0c2c16f2b4f4b026")
    outputDir.set(layout.buildDirectory.dir("soniqo-native"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.jniLibs?.addGeneratedSourceDirectory(extractSoniqoNative, ExtractSoniqoNative::outputDir)
    }
}
