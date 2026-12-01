import java.security.KeyStore

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "pl.reverb.npu"
    compileSdk = 36

    defaultConfig {
        applicationId = "pl.reverb.npu"
        // ExecuTorch Vulkan & QNN binaries require API 26+; API 28+ ensures Vulkan 1.1 & Hexagon CDSP support.
        minSdk = 28
        targetSdk = 36
        versionCode = 3
        versionName = "1.0.2"

        ndk {
            // Mobile NPUs (Qualcomm Hexagon HTP / MediaTek APU) & Vulkan int4 kernels are arm64-v8a only.
            abiFilters += "arm64-v8a"
        }

        externalNativeBuild {
            cmake {
                cppFlags("-std=c++20", "-fexceptions", "-frtti", "-O3", "-Wall")
                arguments(
                    "-DANDROID_STL=c++_shared",
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"
                )
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    signingConfigs {
        val keystorePath = providers.gradleProperty("KEYSTORE_PATH").orNull
            ?: providers.environmentVariable("KEYSTORE_PATH").orNull
            ?: "C:/Users/Malcerz/Documents/Malcerz_android_rsa.p12"
        val keystoreFile = file(keystorePath)
        val ksPass = providers.gradleProperty("KEYSTORE_PASSWORD").orNull
            ?: providers.environmentVariable("KEYSTORE_PASSWORD").orNull

        if (keystoreFile.exists() && ksPass != null) {
            create("release") {
                storeFile = keystoreFile
                storeType = "PKCS12"
                storePassword = ksPass
                val explicitAlias = providers.gradleProperty("KEY_ALIAS").orNull
                    ?: providers.environmentVariable("KEY_ALIAS").orNull
                val resolvedAlias = if (!explicitAlias.isNullOrBlank()) {
                    explicitAlias
                } else {
                    val ks = KeyStore.getInstance("PKCS12")
                    keystoreFile.inputStream().use { ks.load(it, ksPass.toCharArray()) }
                    val aliases = ks.aliases()
                    if (aliases.hasMoreElements()) aliases.nextElement() else "key0"
                }
                keyAlias = resolvedAlias
                keyPassword = providers.gradleProperty("KEY_PASSWORD").orNull
                    ?: providers.environmentVariable("KEY_PASSWORD").orNull
                    ?: ksPass
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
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

    buildFeatures {
        compose = true
        buildConfig = true
        prefab = true
    }

    packaging {
        jniLibs {
            // CRITICAL for Qualcomm Hexagon NPU (including Snapdragon 8s Gen 3 SM8635 V73):
            // Extracts libQnnHtpV*Skel.so to nativeLibraryDir on disk so Hexagon DSP can load them via ADSP_LIBRARY_PATH.
            useLegacyPackaging = true
            // Strictly exclude any CPU XNNPACK backend — GPU Vulkan Compute & NPU QNN only!
            excludes += "**/libxnnpack_executorch_backend.so"
            pickFirsts += "**/libc++_shared.so"
            pickFirsts += "**/libfbjni.so"
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons)
    implementation(libs.kotlinx.coroutines.android)

    // ExecuTorch Java/Kotlin classes required by libexecutorch.so JNI_OnLoad
    implementation(files("libs/executorch.jar"))

    // Required shared dependency of prebuilt libexecutorch.so
    implementation(libs.fbjni)

    // Qualcomm AI Engine Direct (QNN) runtime + Hexagon V69/V73/V75/V79/V81 skels & stubs
    implementation(libs.qnn.runtime)

    // Resumable HTTP downloader for HuggingFace .pte accelerators
    implementation(libs.okhttp)

    debugImplementation(libs.androidx.compose.ui.tooling)
}
