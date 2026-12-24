import java.util.Locale

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.phuc.kinox"
    compileSdk = 34
    ndkVersion = "27.2.12479018"

    val expectedCertSha256 = (
        (project.findProperty("kinoxExpectedCertSha256") as String?)
            ?: System.getenv("KINOX_EXPECTED_CERT_SHA256")
            ?: (project.findProperty("kinox.expectedCertSha256") as String?)
            ?: ""
    ).replace(":", "").replace(Regex("\\s+"), "").lowercase(Locale.ROOT)

    require(Regex("^[0-9a-f]{64}$").matches(expectedCertSha256)) {
        "Invalid kinox.expectedCertSha256 (must be 64 lowercase hex chars from apksigner; got len=${expectedCertSha256.length})"
    }

    defaultConfig {
        applicationId = "com.phuc.kinox"
        minSdk = 26
        targetSdk = 34
        versionCode = 432
        versionName = "1.3.5"

        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
                arguments += "-DKINOX_EXPECTED_CERT_SHA256=$expectedCertSha256"
            }
        }
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // v1.3.4: fixed signing key from CI secrets (env), never committed.
    // Local builds without env keep the default debug keystore.
    val ksPath = System.getenv("KINOX_KEYSTORE_PATH")
    signingConfigs {
        if (!ksPath.isNullOrBlank()) {
            getByName("debug") {
                storeFile = file(ksPath)
                storePassword = System.getenv("KINOX_KEYSTORE_PASSWORD")?.trim()
                keyAlias = (System.getenv("KINOX_KEY_ALIAS") ?: "kinox-test").trim()
                keyPassword = (System.getenv("KINOX_KEY_PASSWORD")
                    ?: System.getenv("KINOX_KEYSTORE_PASSWORD"))?.trim()
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Same fixed key as debug/test so updates install over previous builds.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
}
dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.media3:media3-session:1.4.1")
    implementation("androidx.media3:media3-datasource:1.4.1")
    implementation("com.github.Dimezis:BlurView:version-2.0.5")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
    testImplementation("org.json:json:20240303")
}
