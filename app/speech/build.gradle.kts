// soniqo/speech-android's SDK, copied from v0.0.29 (see UPSTREAM.md). The Kotlin layer builds from
// this copy. Its native libraries (speech-core, ONNX Runtime, LiteRT) are taken from soniqo's own
// published AAR of the same tag, because building speech-core needs NDK r29, CMake 4.1 and ONNX
// Runtime headers, more than bjslab's 2 GiB build slot holds.
// shortcut: native code is prebuilt, not built from src/main/cpp; build it from source (soniqo's
// setup.sh + externalNativeBuild) when Radio first needs to change speech-core or the JNI bridge.

import dev.burooj.cockpitradio.buildlogic.NativeLogPatch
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

    // The binary patch (T-284) is plain Kotlin in buildSrc, which the build scripts use. Compiling that
    // folder into the unit tests too lets `:speech:testDebugUnitTest` test it. Keep Gradle-API code out of it.
    sourceSets {
        named("test") {
            kotlin.directories += "../buildSrc/src/main/kotlin"
        }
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

/**
 * Unpacks the AAR's arm64-v8a native libraries after checking the AAR's SHA-256, then patches
 * libspeech_android.so (T-284). This is the earliest point the build owns the libraries: the output
 * folder is a generated jniLibs source, so merge<Variant>NativeLibs, stripping and packaging all see
 * the patched copy, and the AAR in Gradle's cache stays as published.
 *
 * shortcut: the binary is patched, not rebuilt. soniqo's published libspeech_android.so still logs
 * `text='%.60s'` (the first 60 characters of every transcript and reply) at INFO; jni_bridge.cpp was fixed
 * (T-282) but this module does not compile it. The 12 bytes are rewritten to `text='%.0s' `, the same
 * length, so nothing in the ELF file moves. The build fails unless the original occurs exactly once in
 * each library, so an AAR upgrade makes someone look again. app/app/build.gradle.kts reads the finished
 * APK back. Upgrade path: build the native code from source (UPSTREAM.md, "How it builds"), then delete
 * this patch, buildSrc's NativeLogPatch and the APK check. The modification is noted in UPSTREAM.md and NOTICE.
 */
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
        // Every ABI that was unpacked, not just arm64-v8a, so adding an ABI above can't skip the patch.
        val speechLibs = outputDir.get().asFile.walkTopDown().filter { it.isFile && it.name == "libspeech_android.so" }.toList()
        check(speechLibs.isNotEmpty()) { "no libspeech_android.so in $file: nothing to patch, so the AAR's layout changed" }
        for (lib in speechLibs) {
            lib.writeBytes(NativeLogPatch.patch(lib.readBytes(), "${lib.parentFile.name}/${lib.name} from ${file.name}"))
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
