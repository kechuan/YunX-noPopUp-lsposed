plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val releaseKeystorePath: String? = System.getenv("YUNX_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }
val releaseSigningReady: Boolean = releaseKeystorePath != null &&
    file(releaseKeystorePath).isFile &&
    !System.getenv("YUNX_KEYSTORE_PASSWORD").isNullOrBlank() &&
    !System.getenv("YUNX_KEY_ALIAS").isNullOrBlank() &&
    !System.getenv("YUNX_KEY_PASSWORD").isNullOrBlank()

android {
    namespace = "com.yunx.nopopup"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.yunx.nopopup"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }

    signingConfigs {
        getByName("debug") {
            storeFile = file("../debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        if (releaseSigningReady) {
            create("release") {
                storeFile = releaseKeystorePath?.let { file(it) }
                storePassword = System.getenv("YUNX_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("YUNX_KEY_ALIAS")
                keyPassword = System.getenv("YUNX_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            // 优先使用环境变量中的正式签名；本地无发布证书时使用 debug.keystore 签名，确保产物可直接安装
            signingConfig = if (releaseSigningReady) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    packaging {
        jniLibs {
            // 保持 libdexkit.so 未压缩直接存储在 APK 中，便于 Android 6+ linker 直接从 modulePath!/lib/<abi>/ 加载
            useLegacyPackaging = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.fromTarget("17"))
        }
    }
}

dependencies {
    compileOnly("de.robv.android.xposed:api:82")
    implementation("org.luckypray:dexkit:2.0.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
