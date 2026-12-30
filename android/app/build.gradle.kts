import org.gradle.api.GradleException
import java.util.Locale

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Dedicated KinoX signing key ONLY (never P2M/P2MDEX keys, never committed or logged).
// Fail-closed: release builds (and CI builds with -PkinoxRequireSigning=true) MUST NOT
// fall back to Android's default debug keystore.
val ksPath = System.getenv("KINOX_KEYSTORE_PATH")?.trim().orEmpty()
val ksPass = System.getenv("KINOX_KEYSTORE_PASSWORD")?.trim().orEmpty()
val ksAlias = (System.getenv("KINOX_KEY_ALIAS") ?: "kinox-test").trim()
val ksKeyPass = (System.getenv("KINOX_KEY_PASSWORD") ?: ksPass).trim()
val hasValidKinoxKeystore = ksPath.isNotEmpty() && file(ksPath).isFile &&
    ksPass.isNotEmpty() && ksAlias.isNotEmpty() && ksKeyPass.isNotEmpty()
val requireSigningProp = (project.findProperty("kinoxRequireSigning") as String?)
    ?.equals("true", ignoreCase = true) == true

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
        versionCode = 443
        versionName = "1.3.16"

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

    signingConfigs {
        if (hasValidKinoxKeystore) {
            create("kinox") {
                storeFile = file(ksPath)
                storePassword = ksPass
                keyAlias = ksAlias
                keyPassword = ksKeyPass
            }
            getByName("debug") {
                storeFile = file(ksPath)
                storePassword = ksPass
                keyAlias = ksAlias
                keyPassword = ksKeyPass
            }
        }
    }

    buildFeatures { buildConfig = true }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.findByName("kinox")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
}

tasks.configureEach {
    val isReleasePackageTask = name.contains("Release") &&
        (name.startsWith("assemble") || name.startsWith("package") || name.startsWith("bundle"))
    val isDebugPackageTask = requireSigningProp && name.contains("Debug") &&
        (name.startsWith("assemble") || name.startsWith("package") || name.startsWith("bundle"))
    if (isReleasePackageTask || isDebugPackageTask) {
        doFirst {
            if (!hasValidKinoxKeystore) {
                throw GradleException(
                    "FAIL-CLOSED: Missing valid KinoX signing keystore (KINOX_KEYSTORE_PATH / KINOX_KEYSTORE_PASSWORD). " +
                        "Refusing to fall back to default debug keystore."
                )
            }
        }
    }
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
