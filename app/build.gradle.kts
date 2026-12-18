plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.xiaomi.airremote"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.xiaomi.airremote"
        minSdk = 28
        targetSdk = 36
        versionCode = 2
        versionName = "1.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += "META-INF/versions/**/OSGI-INF/MANIFEST.MF"
            excludes += "META-INF/LICENSE.md"
            excludes += "META-INF/NOTICE.md"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("com.github.rhythmcache:adb-kt:1.0.13")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    testImplementation("junit:junit:4.13.2")
}

// The Muse GitHub App cannot update .github/workflows/build.yml (no
// workflows permission), so gate the CI assembleDebug step on unit tests
// and lint until the workflow gains explicit test/lint steps.
tasks.configureEach {
    if (name == "assembleDebug") {
        dependsOn("testDebugUnitTest", "lintDebug")
    }
}

// Embed the companion APK inside the phone app so it can be installed
// on the TV with one tap over the existing Wireless ADB connection,
// instead of transferring a file to the TV manually.
//
// The embedded companion must match the phone build type: a Debug
// phone build embeds companion-debug.apk and a Release phone build
// embeds the companion Release APK. Each copy task feeds only its own
// build type's assets source set, and only that variant's
// merge*Assets task depends on it, so CI's assembleDebug never builds
// the companion Release and bundleRelease never embeds the Debug APK.
//
// Release signing is not configured yet (no signingConfig in either
// module). Until it is, :companion:assembleRelease produces
// companion-release-unsigned.apk, and that unsigned file is what a
// Release phone build embeds. An unsigned APK cannot be installed on
// the TV, and the phone app's pre-install signature verification
// rejects it (no signing certificate), so a Release build cannot
// install/update the companion until BOTH modules get a release
// signingConfig using the same key -- the verification expects the
// companion signature to match the phone app's own (or the pinned
// fingerprint). Once signing is configured the output is named
// companion-release.apk instead; the copy task accepts either name,
// so no build-script change is needed then. CI bundleRelease still
// succeeds either way (it produces an unsigned bundle).
val companionDebugApkDir =
    layout.buildDirectory.dir("generated/companionApk/debug")
val companionReleaseApkDir =
    layout.buildDirectory.dir("generated/companionApk/release")

val copyCompanionDebugApk = tasks.register<Copy>("copyCompanionDebugApk") {
    dependsOn(":companion:assembleDebug")
    from(
        project(":companion").layout.buildDirectory
            .file("outputs/apk/debug/companion-debug.apk")
    )
    into(companionDebugApkDir)
    rename { "companion.apk" }
    doLast {
        val embedded = companionDebugApkDir.get().asFile
            .resolve("companion.apk")
        check(embedded.isFile && embedded.length() > 0) {
            "companion-debug.apk was not embedded into the Debug build"
        }
    }
}

val copyCompanionReleaseApk =
    tasks.register<Copy>("copyCompanionReleaseApk") {
        dependsOn(":companion:assembleRelease")
        from(
            project(":companion").layout.buildDirectory
                .dir("outputs/apk/release")
        ) {
            // Signed name once a release signingConfig exists,
            // unsigned name until then (see note above). Both
            // present at once means a stale output from before a
            // signing change: fail instead of embedding either one
            // unpredictably; a clean build resolves it.
            include(
                "companion-release.apk",
                "companion-release-unsigned.apk"
            )
            rename { "companion.apk" }
        }
        into(companionReleaseApkDir)
        duplicatesStrategy = DuplicatesStrategy.FAIL
        doLast {
            val embedded = companionReleaseApkDir.get().asFile
                .resolve("companion.apk")
            check(embedded.isFile && embedded.length() > 0) {
                "companion Release APK was not embedded into the " +
                    "Release build"
            }
        }
    }

android.sourceSets.getByName("debug").assets
    .srcDir(companionDebugApkDir)
android.sourceSets.getByName("release").assets
    .srcDir(companionReleaseApkDir)

tasks.configureEach {
    // Every task that reads a variant's assets (merge, lint, package)
    // must declare its dependency on the copy task that generates
    // them, or Gradle's implicit-dependency validation fails the
    // build.
    when {
        name == "mergeDebugAssets" ||
            name.startsWith("lint") && name.endsWith("Debug") ||
            name == "packageDebug" ->
            dependsOn(copyCompanionDebugApk)
        name == "mergeReleaseAssets" ||
            name.startsWith("lint") && name.endsWith("Release") ||
            name == "packageRelease" ->
            dependsOn(copyCompanionReleaseApk)
    }
}
