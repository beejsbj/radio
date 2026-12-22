import com.android.build.api.artifact.SingleArtifact
import dev.burooj.cockpitradio.buildlogic.NativeLogPatch
import java.net.URI
import java.util.Properties
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Where the build finds the cockpit plugin: bjslab's tailnet address, which is not in the repository (T-274).
// In order: -Pcockpit.backendUrl=..., COCKPIT_BACKEND_URL, or cockpit.backendUrl in this machine's private settings
// (COCKPIT_RADIO_CONFIG, default ~/.cockpit-radio/local.properties; docs/dev.md "Machine-local settings").
// Without any of them the build still works, for CI and tests, but talks to a placeholder that reaches nothing,
// and plugin/publish-app.sh refuses to publish it.
val placeholderBackendUrl = "http://cockpit-backend.invalid:8643/cockpit/v0"
val localSettings = Properties().apply {
    val file = file(System.getenv("COCKPIT_RADIO_CONFIG") ?: "${System.getProperty("user.home")}/.cockpit-radio/local.properties")
    if (file.isFile) file.reader().use { load(it) }
}
val backendUrl: String = listOf(
    findProperty("cockpit.backendUrl") as String?,
    System.getenv("COCKPIT_BACKEND_URL"),
    localSettings.getProperty("cockpit.backendUrl"),
).firstOrNull { !it.isNullOrBlank() }?.trim() ?: placeholderBackendUrl.also {
    logger.warn("No cockpit.backendUrl on this machine: this build talks to $it and can't be published. See docs/dev.md, \"Machine-local settings\".")
}

// The debug signing key lives outside the repository (T-233): a key in a repo that may go public lets
// anyone sign an APK Android accepts as an update to Radio, with Radio's data and device key. Every
// build host keeps the one file at the same path, so every debug build is signed alike and installs over
// any other. Override the path with -Pradio.debugKeystore=... or RADIO_DEBUG_KEYSTORE; see docs/dev.md.
val debugKeystore = file(
    (findProperty("radio.debugKeystore") as String?)
        ?: System.getenv("RADIO_DEBUG_KEYSTORE")
        ?: "${System.getProperty("user.home")}/.cockpit-radio/debug.keystore",
)

// Version (T-235): versionCode is the number of commits on main the build contains, so every build from a
// later main commit is a newer version and the updater can tell. A branch build counts where the branch
// left main (app/git-version.sh says why), so a build installed for a proof never outranks main's next one.
// versionName carries the short SHA of the commit built, which is what Burooj reads.
// Builds without a .git (a Daytona upload leaves it out) or from a shallow clone take both from
// -Pcockpit.versionCode= and -Pcockpit.sha=; without them they get versionCode 1, which no updater offers.
val versionOverride = (findProperty("cockpit.versionCode") as String?)?.toIntOrNull()
val shaOverride = findProperty("cockpit.sha") as String?
val gitVersion: List<String>? = if (versionOverride != null && shaOverride != null) null else {
    val run = providers.exec {
        commandLine("bash", "$rootDir/git-version.sh", rootDir.absolutePath)
        isIgnoreExitValue = true
    }
    when (val status = run.result.get().exitValue) {
        0 -> run.standardOutput.asText.get().trim().split(" ")
        3 -> throw GradleException(run.standardError.asText.get().trim())
        else -> { logger.warn("No git version (exit $status): building as versionCode 1 unless -Pcockpit.versionCode= is given."); null }
    }
}
val buildNumber = versionOverride ?: gitVersion?.get(0)?.toIntOrNull() ?: 1
val buildSha = shaOverride ?: gitVersion?.get(1) ?: "nogit"

// Only private verification builds include Core-Telecom or its manifest.
val experimentalTelecom = providers.gradleProperty("radio.experimentalTelecom").orNull == "true"

android {
    namespace = "dev.burooj.cockpitradio"
    // Compose 1.13 needs 37.1 or later (AGP's minor-API-level syntax).
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "dev.burooj.cockpitradio"
        minSdk = 31
        targetSdk = 37
        versionCode = buildNumber
        versionName = "0.1.$buildNumber+$buildSha"
        buildConfigField("String", "BACKEND_URL", "\"$backendUrl\"")
        // Radio runs on one arm64 phone, and soniqo's native libraries are arm64 only.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // soniqo's AAR and ONNX Runtime's both carry ONNX Runtime 1.27.0's libonnxruntime.so (the
    // same release; the two files differ only in 347 bytes of trailing metadata, checked
    // 2026-12-13). The app needs one copy: soniqo's native code and the Java API share it.
    packaging {
        jniLibs {
            pickFirsts += "**/libonnxruntime.so"
        }
    }

    signingConfigs {
        getByName("debug") {
            storeFile = debugKeystore
            storeType = "pkcs12"
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // The contract fixtures (contract/fixtures/v0: written by the plugin tests, or captured live) are the app's test data.
    sourceSets {
        named("main") {
            kotlin.directories += if (experimentalTelecom) "src/telecom/kotlin" else "src/standalone/kotlin"
        }
        named("test") {
            if (experimentalTelecom) kotlin.directories += "src/testTelecom/kotlin"
            resources.directories += "../../contract/fixtures"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = false
        // The conversation screen's Compose test runs under Robolectric, which needs the resources.
        unitTests.isIncludeAndroidResources = true
    }
}

// Signing a debug APK needs the shared key; say where to get it instead of failing in AGP's own words.
val checkDebugKeystore by tasks.registering {
    val keystore = debugKeystore
    doLast {
        if (!keystore.isFile) {
            throw GradleException(
                "No debug signing key at $keystore.\n" +
                    "Radio's debug builds all use one key kept outside the repo. Copy it from bjslab:\n" +
                    "  mkdir -p ~/.cockpit-radio && ssh bjslab 'cat ~/.android/debug.keystore' > ~/.cockpit-radio/debug.keystore && chmod 600 ~/.cockpit-radio/debug.keystore\n" +
                    "or point -Pradio.debugKeystore=PATH (or RADIO_DEBUG_KEYSTORE) at it. See docs/dev.md.",
            )
        }
    }
}
tasks.matching { it.name.startsWith("validateSigning") }.configureEach { dependsOn(checkDebugKeystore) }

// A signing key must never be committed. Fails every build while git tracks one (skipped where there is no
// git, such as a Daytona upload). The rule is app/check-tracked-keys.sh, which has its own test.
val checkNoTrackedKeys by tasks.registering {
    val repoDir = rootDir
    doLast {
        val run = providers.exec {
            commandLine("bash", "$repoDir/check-tracked-keys.sh", repoDir.absolutePath)
            isIgnoreExitValue = true
        }
        val status = run.result.get().exitValue
        if (status != 0) {
            val said = run.standardError.asText.get().trim()
            throw GradleException(said.ifEmpty { "app/check-tracked-keys.sh failed (exit $status) without saying why. Run it by hand: bash app/check-tracked-keys.sh" })
        }
    }
}
tasks.named("preBuild") { dependsOn(checkNoTrackedKeys) }

// The test JVM shares bjslab's 2 GiB job slot with Gradle's own. 512 MiB is enough for the
// Robolectric Compose test (the job peaked at 1.6 GB of the slot on 2026-12-13).
tasks.withType<Test>().configureEach {
    maxHeapSize = "512m"
}

dependencies {
    implementation(project(":call"))
    implementation(project(":speech"))
    implementation(libs.androidx.core.ktx)
    if (experimentalTelecom) implementation(libs.androidx.core.telecom)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.androidx.work.runtime)
    implementation(libs.onnxruntime.android)
    implementation(libs.unifiedpush.connector)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.work.testing)
    // Real SQLite on the JVM for the conversation store's tests (the app itself uses Android's).
    testImplementation(libs.sqlite.jdbc)
}

// T-274: what the backend URL decides, generated so the address lives only in the machine-local settings.
// res/xml/network_security_config.xml allows plain HTTP to the backend's host alone (the tailnet carries the encryption,
// docs/contract/v0.md); assets/cockpit-backend-url.txt lets plugin/publish-app.sh see which backend an APK talks to.
abstract class BackendFiles : DefaultTask() {
    @get:Input
    abstract val url: Property<String>

    @get:OutputDirectory
    abstract val resDir: DirectoryProperty

    @get:OutputDirectory
    abstract val assetsDir: DirectoryProperty

    @TaskAction
    fun write() {
        val uri = URI(url.get())
        val host = requireNotNull(uri.host) { "cockpit.backendUrl has no host: ${url.get()}" }
        val cleartext = if (uri.scheme == "http") {
            "    <domain-config cleartextTrafficPermitted=\"true\">\n        <domain includeSubdomains=\"false\">$host</domain>\n    </domain-config>\n"
        } else ""
        resDir.get().dir("xml").asFile.apply { mkdirs() }.resolve("network_security_config.xml").writeText(
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
                "<!-- Generated from cockpit.backendUrl (app/app/build.gradle.kts). Plain HTTP is allowed only to the backend's\n" +
                "     tailnet host: Tailscale (WireGuard) encrypts that link. Everything else stays HTTPS-only. -->\n" +
                "<network-security-config>\n$cleartext</network-security-config>\n",
        )
        assetsDir.get().asFile.apply { mkdirs() }.resolve("cockpit-backend-url.txt").writeText(url.get() + "\n")
    }
}

val backendFiles = tasks.register<BackendFiles>("backendFiles") {
    url.set(backendUrl)
    resDir.set(layout.buildDirectory.dir("generated/backend/res"))
    assetsDir.set(layout.buildDirectory.dir("generated/backend/assets"))
}

// T-284: soniqo's prebuilt libspeech_android.so is patched in :speech so it no longer logs transcript text.
// This reads the finished APK back, so a packaging change that bypasses the patch (another jniLibs source,
// a different AAR, a library that comes from somewhere else) fails the build too. Every ABI's copy is read.
// shortcut: goes with the patch; delete both when the native code is built from source (speech/UPSTREAM.md).
abstract class VerifySpeechLogPatched : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val apks: ConfigurableFileCollection

    @TaskAction
    fun verify() {
        val apkFiles = apks.asFileTree.matching { include("**/*.apk") }.files.sortedBy { it.name }
        check(apkFiles.isNotEmpty()) { "no APK to check under ${apks.files.joinToString()}" }
        for (apk in apkFiles) {
            ZipFile(apk).use { zip ->
                val libs = zip.entries().asSequence()
                    .filter { Regex("lib/[^/]+/libspeech_android\\.so").matches(it.name) }.toList()
                check(libs.isNotEmpty()) { "${apk.name} has no lib/<abi>/libspeech_android.so to check" }
                for (entry in libs) {
                    NativeLogPatch.requirePatched(zip.getInputStream(entry).use { it.readBytes() }, "${apk.name}!${entry.name}")
                    logger.lifecycle("${apk.name}!${entry.name}: text='%.60s' absent, text='%.0s' present once")
                }
            }
        }
    }
}

// The manifest merger can add to a service declaration from a library or build type (T-352).
abstract class VerifyReleaseCallServiceManifest : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val mergedManifest: RegularFileProperty

    @TaskAction
    fun verify() {
        val factory = DocumentBuilderFactory.newDefaultInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        val manifest = factory.newDocumentBuilder().parse(mergedManifest.get().asFile)
        val androidNamespace = "http://schemas.android.com/apk/res/android"
        val serviceName = "dev.burooj.cockpitradio.calling.CallService"
        val services = manifest.getElementsByTagName("service")
        val callService = (0 until services.length)
            .asSequence()
            .map { services.item(it) as Element }
            .singleOrNull { it.getAttributeNS(androidNamespace, "name") == serviceName }
        check(callService != null) { "The merged release manifest must declare exactly one $serviceName." }
        check(callService.getAttributeNS(androidNamespace, "exported") == "false") {
            "CallService must have android:exported=\"false\" in the merged release manifest."
        }
        check(callService.getElementsByTagName("intent-filter").length == 0) {
            "CallService must have no intent filter in the merged release manifest."
        }
    }
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        val name = variant.name.replaceFirstChar { it.uppercase() }
        tasks.register<VerifyReleaseCallServiceManifest>("verify${name}CallServiceManifest") {
            group = "verification"
            description = "Checks that the merged $name manifest keeps CallService private."
            mergedManifest.set(variant.artifacts.get(SingleArtifact.MERGED_MANIFEST))
        }
    }

    onVariants { variant ->
        if (experimentalTelecom) variant.sources.manifests.addStaticManifestFile("src/telecom/AndroidManifest.xml")
        variant.sources.res?.addGeneratedSourceDirectory(backendFiles, BackendFiles::resDir)
        variant.sources.assets?.addGeneratedSourceDirectory(backendFiles, BackendFiles::assetsDir)
        val name = variant.name.replaceFirstChar { it.uppercase() }
        val verify = tasks.register<VerifySpeechLogPatched>("verify${name}SpeechLogPatched") {
            apks.from(variant.artifacts.get(SingleArtifact.APK))
        }
        // Whenever the APK is packaged (assemble, install), it is checked right after.
        // (AGP registers its package task after this callback, hence matching.)
        tasks.matching { it.name == "package$name" }.configureEach { finalizedBy(verify) }
    }
}
