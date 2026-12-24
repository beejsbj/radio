// soniqo/speech-android's SDK, copied from v0.0.29 (see UPSTREAM.md). The Kotlin layer builds from
// this copy. Its native libraries (speech-core, LiteRT, libc++_shared) are taken from soniqo's own
// published AAR of the same tag, patched with NativeLogPatch so libspeech_android.so never logs
// transcript text.
//
// libonnxruntime.so is intentionally excluded: the app supplies a single copy of ONNX Runtime
// (libs.versions.toml, currently 1.29.0) shared by :privacy, Smart Turn, and libspeech_android.so
// via the versioned OrtGetApiBase C API.

import dev.burooj.cockpitradio.buildlogic.NativeLogPatch
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "audio.soniqo.speech"
    compileSdk = 37

    defaultConfig {
        minSdk = 31
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    sourceSets {
        named("test") {
            kotlin.directories += "../../buildSrc/src/main/kotlin"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

/** soniqo's published AAR for the copied tag. Only its jni/ folder (minus libonnxruntime.so) is used. */
val soniqoNative: Configuration by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}

dependencies {
    soniqoNative("audio.soniqo:speech:${libs.versions.soniqoSpeech.get()}@aar")

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.core.ktx)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter.api)
    testRuntimeOnly(libs.junit.jupiter.engine)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.okhttp.mockwebserver3)
}

tasks.withType<Test> {
    useJUnitPlatform()
}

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
                // Keep a single ONNX Runtime copy in the app (supplied by onnxruntime-android).
                exclude("jni/*/libonnxruntime.so")
                eachFile { path = path.removePrefix("jni/") }
                includeEmptyDirs = false
            }
            into(outputDir)
        }
        val speechLibs = outputDir.get().asFile.walkTopDown().filter { it.isFile && it.name == "libspeech_android.so" }.toList()
        check(speechLibs.isNotEmpty()) { "no libspeech_android.so in $file: nothing to patch, so the AAR's layout changed" }
        for (lib in speechLibs) {
            lib.writeBytes(NativeLogPatch.patch(lib.readBytes(), "${lib.parentFile.name}/${lib.name} from ${file.name}"))
        }
    }
}

val extractSoniqoNative =
    tasks.register<ExtractSoniqoNative>("extractSoniqoNative") {
        aar.from(soniqoNative)
        // sha256 of audio.soniqo:speech:0.0.29 from Maven Central, checked 2026-12-13 and 2026-12-22.
        sha256.set("6a216af6b48671a29130455ac37c9c93403a04cb291d205d0c2c16f2b4f4b026")
        outputDir.set(layout.buildDirectory.dir("soniqo-native"))
    }

androidComponents {
    onVariants { variant ->
        variant.sources.jniLibs?.addGeneratedSourceDirectory(extractSoniqoNative, ExtractSoniqoNative::outputDir)
    }
}
