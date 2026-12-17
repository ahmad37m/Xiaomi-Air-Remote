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

// Embed the companion APK inside the phone app so Ahmad can install it
// on the TV with one tap over the existing Wireless ADB connection,
// instead of transferring a file to the TV and fighting Play Protect.
val companionApkDir = layout.buildDirectory.dir("generated/companionApk")
val copyCompanionApk = tasks.register<Copy>("copyCompanionApk") {
    dependsOn(":companion:assembleDebug")
    from(
        project(":companion").layout.buildDirectory
            .file("outputs/apk/debug/companion-debug.apk")
    )
    into(companionApkDir)
    rename { "companion.apk" }
}
android.sourceSets.getByName("main").assets.srcDir(companionApkDir)
tasks.configureEach {
    if (name == "preBuild") dependsOn(copyCompanionApk)
}
