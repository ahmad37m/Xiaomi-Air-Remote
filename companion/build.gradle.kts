plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.xiaomi.airremote.companion"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.xiaomi.airremote.companion"
        minSdk = 28
        targetSdk = 36
        versionCode = 9
        versionName = "1.0.9"
    }
    // No release signingConfig yet: assembleRelease produces
    // companion-release-unsigned.apk, which the phone Release build
    // embeds (see app/build.gradle.kts). It cannot be installed on
    // the TV until both modules share a release signing key.
    buildTypes { release { isMinifyEnabled = false } }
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
