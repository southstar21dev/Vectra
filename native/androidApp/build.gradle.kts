import com.android.build.api.variant.BuildConfigField
import com.android.build.api.variant.HostTestBuilder

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.metro)
    alias(libs.plugins.baselineprofile)
    alias(libs.plugins.detekt)
}

// The version lives in gradle.properties (CI writes the release version there); the code is derived
// so the two can't drift. 1.2.3 -> 1020399. Prereleases sort below their release and dev below rc:
// 1.2.3-dev.4 -> 1020304, 1.2.3-rc.2 -> 1020352. The same rule is in iosApp/scripts/version.sh.
// Debug builds are versioned from git instead (see the root build.gradle.kts and androidComponents below).
val appVersionName: String = providers.gradleProperty("vectra.versionName").get()
val appVersionCode: Int = versionCodeOf(appVersionName)

@Suppress("UNCHECKED_CAST")
val debugBaseVersion = rootProject.extra["debugBaseVersion"] as Provider<String>

@Suppress("UNCHECKED_CAST")
val debugVersionName = rootProject.extra["debugVersionName"] as Provider<String>

// The AltStore source script (.github/scripts/altstore-source.mjs, bundleVersions) repeats this
// version-to-build-number rule for iOS; change them together.
fun versionCodeOf(versionName: String): Int {
    val match = Regex("""(\d+)\.(\d{1,2})\.(\d{1,2})(?:-(dev|rc)\.(\d+))?""").matchEntire(versionName)
        ?: error("vectra.versionName must be major.minor.patch[-dev.N|-rc.N] with minor and patch below 100, got '$versionName'")
    val (major, minor, patch) = match.groupValues.subList(1, 4).map(String::toInt)
    val pre = match.groupValues[5].toIntOrNull() ?: 0
    // Past dev.49 or rc.48 two builds would share a code and the later one couldn't install as an update.
    val build = when (match.groupValues[4]) {
        "dev" -> pre.takeIf { it <= 49 } ?: error("dev prereleases stop at dev.49 (versionCode clash), got '$versionName'")
        "rc" -> 50 + (pre.takeIf { it <= 48 } ?: error("rc prereleases stop at rc.48 (versionCode clash), got '$versionName'"))
        else -> 99
    }
    return (major * 10_000 + minor * 100 + patch) * 100 + build
}

// Type-resolved detekt: the root detekt task has no classpath, so UnusedImport and other rules that
// need types stay silent there. The root detekt task depends on these, so `./gradlew detekt` runs them.
detekt {
    config.setFrom(rootProject.file("config/detekt/type-resolved.yml"))
    buildUponDefaultConfig = false
}

android {
    namespace = "dev.southstar21.vectra.android"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "dev.southstar21.vectra"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = appVersionCode
        versionName = appVersionName
        manifestPlaceholders["appLabel"] = "Vectra"
    }

    // Release signing comes from -Pvectra.keystore=… (+ storePassword/keyAlias/keyPassword). Without one a
    // local release build uses the debug key so it installs; on CI or with -Pvectra.distribution=true the
    // verifyReleaseSigning task below fails the build instead.
    val keystore = providers.gradleProperty("vectra.keystore").orNull
    signingConfigs {
        if (keystore != null) {
            create("release") {
                storeFile = file(keystore)
                storePassword = providers.gradleProperty("vectra.storePassword").get()
                keyAlias = providers.gradleProperty("vectra.keyAlias").get()
                keyPassword = providers.gradleProperty("vectra.keyPassword").get()
            }
        }
    }

    // PocketBase backend: debug builds use the dev backend, release builds production, so testing never
    // touches real accounts. -Pvectra.pocketbaseUrl=… overrides both. The defaults are in gradle.properties,
    // shared with iOS (shared/build.gradle.kts).
    // The transit catalog (<origin>/catalog/*.json) is served by the same backend, so its origin follows the
    // backend URL; -Pvectra.catalogOrigin=… overrides it on its own.
    val pocketbaseOverride = providers.gradleProperty("vectra.pocketbaseUrl").orNull
    val catalogOverride = providers.gradleProperty("vectra.catalogOrigin").orNull
    fun backendUrl(defaultProperty: String) = pocketbaseOverride ?: providers.gradleProperty(defaultProperty).get()
    fun pocketbaseUrl(defaultProperty: String) = "\"${backendUrl(defaultProperty)}\""
    fun catalogOrigin(defaultProperty: String) = "\"${catalogOverride ?: backendUrl(defaultProperty)}\""

    // Push (new sign-ins): the Firebase app is set up from these instead of google-services.json, so
    // a build without them still works, with push off. Not secrets: they ship in every APK.
    fun fcm(name: String) = "\"${providers.gradleProperty("vectra.fcm.$name").orNull.orEmpty()}\""
    defaultConfig {
        buildConfigField("String", "FCM_PROJECT_ID", fcm("projectId"))
        buildConfigField("String", "FCM_API_KEY", fcm("apiKey"))
        buildConfigField("String", "FCM_SENDER_ID", fcm("senderId"))
    }

    buildTypes {
        debug {
            // Installs next to the release app. Passkeys need this package in assetlinks.json.
            applicationIdSuffix = ".debug"
            manifestPlaceholders["appLabel"] = "Vectra Dev"
            buildConfigField("String", "POCKETBASE_URL", pocketbaseUrl("vectra.pocketbaseUrl.debug"))
            buildConfigField("String", "CATALOG_ORIGIN", catalogOrigin("vectra.pocketbaseUrl.debug"))
            buildConfigField("String", "FCM_APP_ID", fcm("appId.debug"))
        }
        release {
            buildConfigField("String", "POCKETBASE_URL", pocketbaseUrl("vectra.pocketbaseUrl.release"))
            buildConfigField("String", "CATALOG_ORIGIN", catalogOrigin("vectra.pocketbaseUrl.release"))
            buildConfigField("String", "FCM_APP_ID", fcm("appId.release"))
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }

    // Phones get per-ABI code two ways: Play splits the bundle by ABI itself, and sideloads use the
    // arm64 APK. The universal APK carries every ABI for local installs on anything else.
    // Off for bundle builds: AGP can't bundle shrunk resources from multiple APKs (issuetracker 402800800),
    // so run bundleRelease on its own, not in one invocation with assembleRelease.
    splits {
        abi {
            isEnable = gradle.startParameter.taskNames.none { it.contains("bundle", ignoreCase = true) }
            reset()
            include("arm64-v8a")
            isUniversalApk = true
        }
    }

    // AGP's Compose Preview tasks refuse to register without this, which breaks `gradlew tasks --all`.
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    lint {
        baseline = file("lint-baseline.xml")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

kotlin {
    jvmToolchain(17)
    compilerOptions { allWarningsAsErrors = true }
}

// The baseline profile plugin turns unit tests off for its own variants, and AGP's Compose Preview tasks
// fail on a variant without them; there are no tests in this module, so this only keeps task listing working.
androidComponents {
    beforeVariants { variant ->
        variant.hostTests[HostTestBuilder.UNIT_TEST_TYPE]?.enable = true
    }
    // The baseline profile variants (nonMinifiedRelease, benchmarkRelease) are release-derived and keep the
    // production package, but their journeys sign in and browse live data, so they talk to the dev backend.
    onVariants { variant ->
        if (variant.buildType in setOf("nonMinifiedRelease", "benchmarkRelease")) {
            val url = providers.gradleProperty("vectra.pocketbaseUrl")
                .orElse(providers.gradleProperty("vectra.pocketbaseUrl.debug")).get()
            variant.buildConfigFields?.put("POCKETBASE_URL", BuildConfigField("String", "\"$url\"", null))
            val catalog = providers.gradleProperty("vectra.catalogOrigin").orElse(url)
            variant.buildConfigFields?.put("CATALOG_ORIGIN", BuildConfigField("String", "\"${catalog.get()}\"", null))
        }
    }
    // Debug: the newest release plus the commit (1.8.2+92e0b25), with that release's code, so a
    // rebuild installs over the last one and a new release tag moves it forward.
    onVariants(selector().withBuildType("debug")) { variant ->
        variant.outputs.forEach { output ->
            output.versionName.set(debugVersionName)
            // Resolved now: a lambda calling a script function can't go into the configuration cache.
            // The cache still tracks the git output, so a new tag invalidates it.
            output.versionCode.set(versionCodeOf(debugBaseVersion.get()))
        }
    }
}

baselineProfile {
    // Generated on demand (:androidApp:generateBaselineProfile) and checked in, not rebuilt on every release.
    automaticGenerationDuringBuild = false
    saveInSrc = true
}

// Only release variants hook this, so debug builds and lint on CI don't need signing secrets.
val verifyReleaseSigning = tasks.register("verifyReleaseSigning") {
    val hasKeystore = providers.gradleProperty("vectra.keystore").isPresent
    val mustBeSigned = providers.environmentVariable("CI").isPresent ||
        providers.gradleProperty("vectra.distribution").map(String::toBoolean).getOrElse(false)
    doLast {
        check(hasKeystore || !mustBeSigned) {
            "Release build without a keystore: pass -Pvectra.keystore=… with vectra.storePassword, vectra.keyAlias " +
                "and vectra.keyPassword. The debug-key fallback is for local installs only."
        }
        if (!hasKeystore) logger.warn("Release build signed with the debug key (local install only).")
    }
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(verifyReleaseSigning) }

dependencies {
    implementation(projects.shared)
    baselineProfile(projects.baselineprofile)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.glance.appwidget)
    implementation(libs.androidx.work.runtime)
    implementation(libs.firebase.messaging)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
}
