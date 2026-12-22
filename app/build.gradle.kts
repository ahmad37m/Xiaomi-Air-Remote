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
        // Increases every CI run so each test build installs over the
        // previous one as an update, keeping pairing and data.
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 2
        versionName = "1.1.0"
    }


    buildTypes {
        debug {
        }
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
    implementation("androidx.mediarouter:mediarouter:1.7.0")
    implementation("com.google.android.gms:play-services-cast-framework:22.3.0")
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
// No signing configuration: builds use the default signing. The
// copy task accepts both the signed and unsigned companion Release
// names.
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
            // Both names present at once means a stale output:
            // fail instead of embedding either one unpredictably;
            // a clean build resolves it.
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
        name.contains("Debug") && name != "copyCompanionDebugApk" ->
            dependsOn(copyCompanionDebugApk)
        name.contains("Release") && name != "copyCompanionReleaseApk" ->
            dependsOn(copyCompanionReleaseApk)
    }
}
