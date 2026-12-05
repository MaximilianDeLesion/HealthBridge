import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// S8: приложение HealthBridge для часов (Wear OS, Galaxy Watch). Читает заряд часов и передаёт его на телефон через
// Wearable Data Layer. Data Layer доставляет данные только приложению с тем же applicationId и той же подписью, что
// у телефонного: applicationId — общий, подпись — та же схема, что в app/ (ключ релиза из переменных окружения,
// иначе отладочный ключ этого ПК, %USERPROFILE%\.android\debug.keystore).
plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "io.github.maximiliandelesion.healthbridge.wear"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "io.github.maximiliandelesion.healthbridge" // как у телефона: иначе Data Layer не доставит
        minSdk = 30 // Wear OS 3 — Galaxy Watch4 и новее
        targetSdk = 36
        versionCode = 14
        versionName = "1.3.0"
    }

    val releaseKeystore = System.getenv("HB_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }?.let { file(it) }
    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = System.getenv("HB_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("HB_KEY_ALIAS")
                keyPassword = System.getenv("HB_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

base {
    archivesName = "healthbridge-wear"
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.play.services.wearable)

    testImplementation(libs.junit)
}
