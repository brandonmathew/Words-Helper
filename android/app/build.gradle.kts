plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val signingFile = System.getenv("WH_KEYSTORE_FILE")
val hasSigning = !signingFile.isNullOrBlank()

android {
    namespace = "com.makoallc.wordshelper"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.makoallc.wordshelper"
        minSdk = 26
        targetSdk = 35
        // CI assigns versionCode (git commit count, monotonic across
        // channels) and versionName (semver; betas are <target>-beta.N).
        // Feature branches never set these.
        versionCode = System.getenv("WH_VERSION_CODE")?.toIntOrNull() ?: 1
        versionName = System.getenv("WH_VERSION_NAME") ?: "1.0.0-beta.1"
    }

    signingConfigs {
        if (hasSigning) {
            create("release") {
                storeFile = file(signingFile)
                storePassword = System.getenv("WH_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("WH_KEY_ALIAS")
                keyPassword = System.getenv("WH_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (hasSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

// The per-game dictionaries ship inside the APK as assets, copied at
// build time from the canonical sources in shared/dictionary/ (the
// same files the Windows build compiles in). Shipping them in the APK
// is the Android form of the beta.10 lesson: an update replaces the
// whole APK atomically, so the lists can never be dropped the way
// loose files were on Windows.
val dictionaryAssets = layout.buildDirectory.dir("generated/dictionaryAssets")
val copyDictionaries by tasks.registering(Copy::class) {
    from("../../shared/dictionary") {
        include("nwl2023.txt", "wwf.txt")
        into("dictionaries")
    }
    into(dictionaryAssets)
}

android {
    sourceSets {
        getByName("main") {
            assets.srcDir(dictionaryAssets)
        }
    }
}

tasks.named("preBuild") {
    dependsOn(copyDictionaries)
}

dependencies {
    implementation(project(":core"))
    implementation("androidx.core:core:1.13.1")
    implementation("androidx.activity:activity:1.9.3")
}
