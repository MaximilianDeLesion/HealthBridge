import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Samsung Health Data SDK — необязательная часть сборки (ТЗ A-2).
// AAR пользователь скачивает сам и кладёт в android/libs/ (в git не попадает: условия Samsung не разрешают
// распространять SDK). Нет AAR (CI) или задан -PnoSamsungSdk — собирается APK без SDK с заглушкой пробы.
val samsungSdkAar: File? = rootProject.file("libs")
    .listFiles { f -> f.isFile && f.name.startsWith("samsung-health-data-api") && f.name.endsWith(".aar") }
    ?.maxByOrNull { it.name }
    ?.takeUnless { providers.gradleProperty("noSamsungSdk").isPresent }
val withSamsungSdk = samsungSdkAar != null
logger.lifecycle("HealthBridge: Samsung Health Data SDK " + (samsungSdkAar?.let { "включён (${it.name})" } ?: "не включён"))

android {
    namespace = "io.github.maximiliandelesion.healthbridge"
    // Compose из BOM 2026.11 требует compileSdk не ниже 37.1.
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "io.github.maximiliandelesion.healthbridge"
        // SDK Samsung требует API 29; сборка без SDK остаётся на minSdk 28 (ТЗ).
        minSdk = if (withSamsungSdk) 29 else 28
        targetSdk = 37
        versionCode = 15
        versionName = "1.3.1"
    }

    // Подпись релиза (S7). Ключ в git не лежит: путь и пароли приходят из переменных окружения
    // (в GitHub Actions — из секретов, см. .github/workflows/release.yml). Нет ключа — релиз подписывается
    // отладочным ключом: такой APK ставится, но обновление поверх APK с другой подписью Android не примет.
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

    // android.util.Log в юнит-тестах — заглушка (поиск ПК и очередь пишут в журнал).
    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    // lintVitalRelease (входит в assembleRelease) ругается на registerForActivityResult из-за старого androidx.fragment
    // в зависимостях. Fragment в приложении не используется: MainActivity — ComponentActivity.
    lint {
        disable += "InvalidFragmentVersionForActivityResult"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    defaultConfig.buildConfigField("boolean", "SAMSUNG_SDK", withSamsungSdk.toString())

    sourceSets.getByName("main").kotlin.directories +=
        if (withSamsungSdk) "src/samsungSdk/kotlin" else "src/noSamsungSdk/kotlin"
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

base {
    archivesName = "healthbridge"
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.health.connect.client)
    implementation(libs.kotlinx.serialization.json)
    // S4: фоновая синхронизация (A-10) и сканер QR-кода сопряжения из Google Play services (A-14, без разрешения камеры).
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.play.services.code.scanner)
    // S8: заряд часов из Wearable Data Layer (приложение на часах — модуль wear/).
    implementation(libs.play.services.wearable)
    debugImplementation(libs.androidx.compose.ui.tooling)

    if (samsungSdkAar != null) {
        implementation(files(samsungSdkAar))
        // Зависимости, которые AAR не объявляет сам (видно по ссылкам в classes.jar).
        implementation(libs.gson)
        implementation(libs.kotlin.parcelize.runtime)
        implementation(libs.kotlinx.coroutines.android)
    }

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
}

// S9: снимки экранов Compose на JVM (Robolectric + Roborazzi), без телефона:
//   gradlew testDebugUnitTest -PrecordShots --tests "*ScreenshotTest"
// Снимки пишутся в папку сборки (она вне Google Диска), а не в репозиторий. Без -PrecordShots экраны только
// отрисовываются (так в CI): проверка, что ни один не падает. Gradle-плагин Roborazzi не подключаем: он не
// принимает папку сборки на другом диске, чем проект (а сборка с SDK идёт с subst-буквы).
tasks.withType<Test>().configureEach {
    systemProperty("hb.shots.dir", layout.buildDirectory.dir("outputs/roborazzi").get().asFile.absolutePath)
    if (providers.gradleProperty("recordShots").isPresent) systemProperty("roborazzi.test.record", "true")
}
