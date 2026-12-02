plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Endereço do servidor embutido no app (usado quando o colaborador abre o app
// direto, sem link). Passado pelo build: -PserverUrl=wss://seu-servidor/ws
val serverUrl = (project.findProperty("serverUrl") as String?)?.trim().orEmpty()
val appVersionCode = (project.findProperty("versionCode") as String?)?.toIntOrNull() ?: 1

android {
    namespace = "com.suporte.remoto"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.suporte.remoto"
        minSdk = 24
        targetSdk = 34
        versionCode = appVersionCode
        versionName = "1.0.$appVersionCode"
        buildConfigField("String", "DEFAULT_SERVER", "\"$serverUrl\"")
    }

    buildFeatures { buildConfig = true }

    signingConfigs {
        create("release") {
            val ks = System.getenv("KEYSTORE_FILE")
            if (!ks.isNullOrBlank() && file(ks).exists()) {
                storeFile = file(ks)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            val release = signingConfigs.getByName("release")
            signingConfig = if (release.storeFile != null) release else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
