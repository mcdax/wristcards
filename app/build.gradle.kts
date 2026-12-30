import java.util.Properties
import javax.inject.Inject

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Credentials for the throwaway sync server; only in local.properties, never in the repo.
val local = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

android {
    namespace = "de.mcdax.wristcards"
    // The current AndroidX libraries require at least 37.1.
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "de.mcdax.wristcards"
        minSdk = 30
        targetSdk = 36
        // Raise versionCode for every upload to Google Play.
        versionCode = 10
        versionName = "1.2.0"
        // Google Play requires 64-bit (arm64-v8a); some watches like the Galaxy Watch Ultra 2 run a 32-bit
        // userspace (armeabi-v7a). x86_64 only for the emulator (debug build or -Pemulator). The app bundle
        // gives every watch only its own ABI.
        // With -PabiSplits the splits below choose the ABIs instead (both at once are not allowed).
        if (!project.hasProperty("abiSplits")) ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
            if (project.hasProperty("emulator")) abiFilters += "x86_64"
        }
        // The built-in test account exists only in the debug build; release always signs in via the settings.
        buildConfigField("String", "SYNC_ENDPOINT", "\"\"")
        buildConfigField("String", "SYNC_USER", "\"\"")
        buildConfigField("String", "SYNC_PASSWORD", "\"\"")
        // "Set up on phone": page and relays, see gradle.properties.
        fun setupProperty(name: String) = "\"${providers.gradleProperty("wristcards.$name").getOrElse("").trim()}\""
        buildConfigField("String", "SETUP_PAGE_ORIGIN", setupProperty("setupPageOrigin"))
        buildConfigField("String", "SETUP_PAGE_FALLBACK", setupProperty("setupPageFallback"))
        buildConfigField("String", "SETUP_RELAY_A", setupProperty("setupRelayA"))
        buildConfigField("String", "SETUP_RELAY_B", setupProperty("setupRelayB"))
    }

    // Release key, from local.properties (signing.storeFile, signing.storePassword, signing.keyAlias,
    // signing.keyPassword) or the environment (SIGNING_STORE_FILE, ...). Never in the repo. The upload key for an
    // app bundle for Google Play, the app signing key for the APKs of GitHub releases.
    fun signing(key: String) = local.getProperty("signing.$key")
        ?: System.getenv("SIGNING_" + key.replace(Regex("([A-Z])"), "_$1").uppercase())
    val signingStore = signing("storeFile")?.let { file(it) }
    if (signingStore != null) {
        signingConfigs.create("release") {
            storeFile = signingStore
            storePassword = signing("storePassword")
            keyAlias = signing("keyAlias")
            keyPassword = signing("keyPassword")
        }
    }

    // GitHub releases: one APK per ABI (./gradlew assembleRelease -PabiSplits) instead of one with both.
    splits {
        abi {
            isEnable = project.hasProperty("abiSplits")
            reset()
            include("armeabi-v7a", "arm64-v8a")
            isUniversalApk = false
        }
    }

    buildTypes {
        debug {
            if (!project.hasProperty("abiSplits")) ndk { abiFilters += "x86_64" }
            buildConfigField("String", "SYNC_ENDPOINT", "\"${local.getProperty("sync.endpoint", "")}\"")
            buildConfigField("String", "SYNC_USER", "\"${local.getProperty("sync.user", "")}\"")
            buildConfigField("String", "SYNC_PASSWORD", "\"${local.getProperty("sync.password", "")}\"")
        }
        release {
            // R8 removes unused code and optimizes; on the weak watch the biggest lever for startup and jank.
            // Compose and Wear ship their baseline profiles, profileinstaller picks them up. The app's own rules
            // are in src/main/baselineProfiles/baseline-prof.txt.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // With the release key if one is configured, otherwise with the debug key, so that a locally built
            // release can still update a debug install without losing sign-in and collection.
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    // Generate the language list for the system's per-app language picker (Android 13+) from the values-* folders.
    androidResources {
        generateLocaleConfig = true
    }

    lint {
        // Calls to APIs newer than minSdk crash on old watches, and no emulator test runs that old. Release builds
        // only stop for fatal lint issues (lintVitalRelease), so this one is fatal. The Tests workflow runs the
        // whole lint (lintDebug).
        fatal += "NewApi"
    }

    // SetupProtocolTest reads the setup protocol's test vectors, the same file as the relay's tests.
    testOptions.unitTests.all { it.inputs.file(rootProject.file("relay/vectors-v1.txt")) }
    // ReviewSessionTest runs code that logs and asks for the time; without this, Android's stubs throw.
    testOptions.unitTests.isReturnDefaultValues = true

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// "On the same Wi-Fi" the watch serves the setup page itself: the files of setup-page/public, with the config of
// setup-page/watch and what plain HTTP lacks.
abstract class WatchPageAssets : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val files: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val out: DirectoryProperty

    @get:Inject
    abstract val fs: FileSystemOperations

    @TaskAction
    fun copy() {
        fs.sync {
            from(files) { into("setup") }
            into(out)
        }
    }
}

val watchPageAssets = tasks.register<WatchPageAssets>("watchPageAssets") {
    files.from(
        fileTree(rootProject.file("setup-page/public")) { exclude("config.js", "_headers") },
        fileTree(rootProject.file("setup-page/watch")),
    )
}

androidComponents {
    onVariants { it.sources.assets?.addGeneratedSourceDirectory(watchPageAssets, WatchPageAssets::out) }
}

dependencies {
    implementation("io.github.david-allison:anki-backend-android:0.1.77-anki26.09.4")
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-splashscreen:1.0.1")
    implementation("androidx.wear.compose:compose-material3:1.7.2")
    implementation("androidx.wear.compose:compose-foundation:1.7.2")
    implementation("androidx.wear.compose:compose-navigation:1.7.2")
    implementation("com.caverock:androidsvg-aar:1.4")
    implementation("androidx.wear.watchface:watchface-complications-data-source-ktx:1.3.0")
    // Background sync for the watch face (periodic and after the day rollover); Apache 2.0.
    implementation("androidx.work:work-runtime:2.12.0")

    // "Set up on phone": QR code (MIT, no dependencies) and the WebSocket to the relay (Apache 2.0).
    implementation("io.nayuki:qrcodegen:1.8.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")

    // Pure JVM tests for logic without Android (deck list, numbers, text processing).
    testImplementation("junit:junit:4.13.2")
}
