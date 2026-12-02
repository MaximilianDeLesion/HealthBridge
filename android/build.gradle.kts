// Корневой build-файл HealthBridge (Android).
//
// Папка проекта лежит на Google Диске, поэтому build/ всех модулей выносится в
// %LOCALAPPDATA%\HealthBridge-build\<модуль>\ — так Диск не синхронизирует временные файлы сборки.
// В CI (переменная CI задана) и на машинах без LOCALAPPDATA используется обычный build/.

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}

// HEALTHBRIDGE_BUILD_DIR задаёт папку явно (например, если в пути профиля Windows есть кириллица —
// так делает android/tools/build-with-sdk.ps1).
val externalBuildRoot: File? = System.getenv("HEALTHBRIDGE_BUILD_DIR")?.takeIf { it.isNotBlank() }?.let { File(it) }
    ?: System.getenv("LOCALAPPDATA")
        ?.takeIf { it.isNotBlank() && System.getenv("CI").isNullOrBlank() }
        ?.let { File(it, "HealthBridge-build") }

if (externalBuildRoot != null) {
    allprojects {
        val moduleDir = if (this == rootProject) "root" else path.trimStart(':').replace(':', File.separatorChar)
        layout.buildDirectory.set(File(externalBuildRoot, moduleDir))
    }
}
