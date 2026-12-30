plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val appVersionCode = (project.findProperty("VERSION_CODE") as String?)?.toIntOrNull() ?: 1
val appVersionName = (project.findProperty("VERSION_NAME") as String?) ?: "1.0.0"

android {
    namespace = "com.antbms.monitor"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.antbms.monitor"
        minSdk = 24
        targetSdk = 34
        versionCode = appVersionCode
        versionName = appVersionName
    }

    signingConfigs {
        val ksPath = System.getenv("KEYSTORE_FILE")
        val ksPass = System.getenv("KEYSTORE_PASS")
        val ksAlias = System.getenv("KEY_ALIAS") ?: "antbms"
        if (!ksPath.isNullOrBlank() && !ksPass.isNullOrBlank()) {
            create("persistent") {
                storeFile = file(ksPath)
                storePassword = ksPass
                keyAlias = ksAlias
                keyPassword = ksPass
                storeType = "PKCS12"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfigs.findByName("persistent")?.let {
                signingConfig = it
            }
        }
        debug {
            signingConfigs.findByName("persistent")?.let {
                signingConfig = it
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

dependencies {
    // 零第三方 MQTT 库依赖，内置纯 Kotlin MQTT 3.1.1 TCP 客户端，编译极快且稳定
}
