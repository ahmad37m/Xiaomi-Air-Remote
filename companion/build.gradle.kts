import java.util.Base64

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// One fixed signing key for every CI build. CI runners are fresh
// machines, so the default debug keystore was regenerated each run
// and every new APK conflicted with the installed one, forcing an
// uninstall (and losing pairing/data) for each test version. The
// keystore is stored base64-encoded so it can live in the repo as
// text; it is a personal sideload key, not a store key.
val fixedKeystore = file("fixed-signing.jks")
fixedKeystore.writeBytes(
    Base64.getMimeDecoder().decode(
        rootProject.file("keystore/mi-remote.jks.b64").readText()
    )
)

android {
    namespace = "com.xiaomi.airremote.companion"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.xiaomi.airremote.companion"
        minSdk = 28
        targetSdk = 36
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 9
        versionName = "1.0.10"
    }
    // Same fixed key as the phone app (see app/build.gradle.kts):
    // updates install over the previous companion without uninstall.
    signingConfigs {
        getByName("debug") {
            storeFile = fixedKeystore
            storeType = "JKS"
            storePassword = "mi-remote-fixed-signing"
            keyAlias = "mi-remote"
            keyPassword = "mi-remote-fixed-signing"
        }
        create("fixed") {
            storeFile = fixedKeystore
            storeType = "JKS"
            storePassword = "mi-remote-fixed-signing"
            keyAlias = "mi-remote"
            keyPassword = "mi-remote-fixed-signing"
        }
    }
    buildTypes {
        debug { signingConfig = signingConfigs.getByName("fixed") }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("fixed")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies { testImplementation("junit:junit:4.13.2") }
tasks.configureEach {
    if (name == "assembleDebug") dependsOn("testDebugUnitTest", "lintDebug")
}
