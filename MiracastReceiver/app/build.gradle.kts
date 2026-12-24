plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// ABIs: -PbuildArm64 / -PbuildArm32 for one, default both (plus universal)
val targetAbis = when {
    project.hasProperty("buildArm64") -> listOf("arm64-v8a")
    project.hasProperty("buildArm32") -> listOf("armeabi-v7a")
    else -> listOf("arm64-v8a", "armeabi-v7a")
}
val buildUniversalApk = targetAbis.size > 1
val useUxPlay = providers.gradleProperty("useUxPlay").isPresent
val uibcEnabled = providers.gradleProperty("uibc").orNull?.toBoolean() ?: true
if (useUxPlay) require(targetAbis.all { it in listOf("armeabi-v7a", "arm64-v8a") }) {
    "UxPlay libraries are available for ARM32 and ARM64 only"
}

android {
    namespace = "com.cognizaunce.miracastreceiver"
    compileSdk = 36

    defaultConfig {
        applicationId = providers.gradleProperty("jmgoPackageId").orNull
            ?: "com.cognizaunce.miracastreceiver"
        minSdk = 21
        targetSdk = 36
        versionCode = 30
        versionName = "1.2.21"
        buildConfigField("boolean", "USE_UXPLAY", useUxPlay.toString())
        buildConfigField("boolean", "UIBC_ENABLED", uibcEnabled.toString())
        if (useUxPlay) minSdk = 23

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Only the app's own languages; drops other library translations
        resourceConfigurations += listOf("en", "es", "fr", "hi", "ja", "ko", "ru", "th")

        // universal needs ndk.abiFilters to exclude x86/x86_64;
        // AGP forbids it with splits.abi in single-ABI builds
        if (buildUniversalApk) {
            ndk {
                abiFilters += targetAbis
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include(*targetAbis.toTypedArray())
            isUniversalApk = buildUniversalApk
        }
    }

    packaging {
        jniLibs {
            // Extract at install: root runs libwfdctl.so from nativeLibraryDir
            useLegacyPackaging = true
        }
    }

    // Language is switchable in-app; splitting the AAB by language would lose strings
    bundle {
        language {
            enableSplit = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        // Protocol tests construct ContextWrapper without calling Android services.
        unitTests.isReturnDefaultValues = true
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
    if (useUxPlay) sourceSets["main"].jniLibs.srcDir("src/uxplay/jniLibs")
}

dependencies {
    implementation("com.google.zxing:core:3.5.3")

    // AndroidX Core
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")

    // Android TV Leanback
    implementation("androidx.leanback:leanback:1.2.0-alpha04")
    implementation("androidx.tvprovider:tvprovider:1.1.0-alpha01")

    // Lifecycle
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-livedata-ktx:2.8.7")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")

    // Network
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.retrofit2:retrofit:2.11.0")
    implementation("com.squareup.retrofit2:converter-gson:2.11.0")

    // JSON
    implementation("com.google.code.gson:gson:2.11.0")

    // Video Player - ExoPlayer
    implementation("androidx.media3:media3-exoplayer:1.5.0")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.0")
    implementation("androidx.media3:media3-ui:1.5.0")
    implementation("androidx.media3:media3-common:1.5.0")

    // Logging
    implementation("com.jakewharton.timber:timber:5.0.1")

    // AirPlay 2 handshake dependencies
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
    implementation("com.googlecode.plist:dd-plist:1.28")

    // Testing
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}
