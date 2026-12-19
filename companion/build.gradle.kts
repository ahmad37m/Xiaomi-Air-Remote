plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Signing key comes only from CI secrets (environment), never from
// the repository: the previous key was published in this public
// repo and must be considered exposed. CI provides
// MI_REMOTE_KEYSTORE_B64 + passwords; the workflow decodes it to
// MI_REMOTE_KEYSTORE_FILE and re-signs APKs with the committed
// signing lineage (certificates only) so the new key installs over
// builds signed with the exposed key, keeping pairing and data.
// Without the secrets (local/fork builds) the default debug key is
// used and the APK will not install over the signed builds.
val ciKeystorePath = System.getenv("MI_REMOTE_KEYSTORE_FILE")
val ciKeystore = ciKeystorePath?.let { file(it) }
    ?.takeIf { it.exists() }
val ciStorePassword = System.getenv("MI_REMOTE_STORE_PASSWORD")
val ciKeyAlias = System.getenv("MI_REMOTE_KEY_ALIAS") ?: "mi-remote"
val ciKeyPassword = System.getenv("MI_REMOTE_KEY_PASSWORD")
val hasCiSigning = ciKeystore != null &&
    !ciStorePassword.isNullOrEmpty() && !ciKeyPassword.isNullOrEmpty()

android {
    namespace = "com.xiaomi.airremote.companion"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.xiaomi.airremote.companion"
        minSdk = 28
        targetSdk = 36
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 9
        versionName = "1.0.11"
    }
    signingConfigs {
        if (hasCiSigning) {
            create("fixed") {
                storeFile = ciKeystore
                storeType = "JKS"
                storePassword = ciStorePassword
                keyAlias = ciKeyAlias
                keyPassword = ciKeyPassword
            }
        }
    }
    buildTypes {
        debug { if (hasCiSigning) signingConfig =
                signingConfigs.getByName("fixed") }
        release {
            isMinifyEnabled = false
            if (hasCiSigning) signingConfig =
                signingConfigs.getByName("fixed")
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
