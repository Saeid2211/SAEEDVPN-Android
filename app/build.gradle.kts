plugins { id("com.android.application"); id("org.jetbrains.kotlin.plugin.compose") }

val requestedRelease = gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) }
val signingPath = System.getenv("KALAN_KEYSTORE_PATH")
val signingStorePassword = System.getenv("KALAN_KEYSTORE_PASSWORD")
val signingAlias = System.getenv("KALAN_KEY_ALIAS")
val signingKeyPassword = System.getenv("KALAN_KEY_PASSWORD")
if (requestedRelease) {
    require(!signingPath.isNullOrBlank() && file(signingPath).isFile) {
        "Release build requires KALAN_KEYSTORE_PATH pointing to an existing keystore file."
    }
    require(!signingStorePassword.isNullOrBlank() && !signingAlias.isNullOrBlank() && !signingKeyPassword.isNullOrBlank()) {
        "Release build requires KALAN_KEYSTORE_PASSWORD, KALAN_KEY_ALIAS and KALAN_KEY_PASSWORD."
    }
}

android {
    namespace = "app.kalan"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "app.kalan"; minSdk = 24; targetSdk = 36
        versionCode = (System.getenv("KALAN_VERSION_CODE") ?: "1").toInt()
        versionName = System.getenv("KALAN_VERSION_NAME") ?: "1.0"
        ndk { abiFilters.add("arm64-v8a") }
    }
    signingConfigs {
        create("release") {
            val ks = signingPath
            if (!ks.isNullOrBlank()) {
                storeFile = file(ks)
                storePassword = signingStorePassword
                keyAlias = signingAlias
                keyPassword = signingKeyPassword
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (!signingPath.isNullOrBlank()) signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    buildFeatures { compose = true }
}
dependencies {
    implementation("com.wireguard.android:tunnel:1.0.20230706")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation(fileTree("libs") { include("*.aar") })
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.material:material:1.6.8")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.3")
    implementation("androidx.core:core-ktx:1.13.1")
}

// Kotlin compiler target (migrated from deprecated android.kotlinOptions).
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.fromTarget("17"))
    }
}
