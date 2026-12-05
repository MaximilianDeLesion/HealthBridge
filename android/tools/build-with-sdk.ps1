<#
.SYNOPSIS
  Собирает HealthBridge (debug-APK) с Samsung Health Data SDK на своём ПК. Инструкция: docs/SDK_SETUP.md.

.DESCRIPTION
  1. Проверяет JDK 17+ и Android SDK (ANDROID_HOME) и говорит, чего не хватает.
  2. Копирует AAR Samsung Health Data SDK в android/libs/ (из .aar или из zip-архива SDK).
  3. Если в пути к проекту есть не-ASCII символы (кириллица, «Мой диск»), временно монтирует проект
     на свободную букву диска через subst — Android Gradle Plugin не собирает из таких путей.
  4. Запускает gradlew assembleDebug и проверяет, что SDK попал в APK.
  5. С ключом -Install ставит APK на телефон через adb.
  Скрипт ничего не скачивает и не использует секретов. SDK скачивается вручную с developer.samsung.com.

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File android\tools\build-with-sdk.ps1 -Sdk "$HOME\Downloads\samsung-health-data-sdk-1.1.0.zip"
.EXAMPLE
  powershell -ExecutionPolicy Bypass -File android\tools\build-with-sdk.ps1 -Install
#>
[CmdletBinding()]
param(
    # Путь к samsung-health-data-api-*.aar или к zip-архиву SDK. Без него берётся AAR, уже лежащий в android/libs/.
    [string]$Sdk,
    # Поставить собранный APK на подключённый телефон (adb install -r).
    [switch]$Install,
    # Собрать без SDK (как в CI) — для проверки.
    [switch]$NoSdk,
    # Скопировать готовый APK в эту папку.
    [string]$OutDir
)

$ErrorActionPreference = 'Stop'
$RequiredPlatform = 'android-37.2'     # compileSdk из android/app/build.gradle.kts
$RequiredBuildTools = '37.0.0'
$GuideUrl = 'https://github.com/MaximilianDeLesion/HealthBridge/blob/main/docs/SDK_SETUP.md'

function Write-Step([string]$text) { Write-Host "==> $text" -ForegroundColor Cyan }
function Stop-WithHint([string]$text) {
    Write-Host ""
    Write-Host "ОШИБКА: $text" -ForegroundColor Red
    Write-Host "Подробно: $GuideUrl"
    exit 1
}
function Test-NonAscii([string]$s) { return $s -match '[^\x20-\x7E]' }

$androidDir = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$repoDir = (Resolve-Path (Join-Path $androidDir '..')).Path
$libsDir = Join-Path $androidDir 'libs'

# --- 1. JDK ---
Write-Step 'Проверяю JDK'
$java = $null
if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\java.exe'))) { $java = Join-Path $env:JAVA_HOME 'bin\java.exe' }
elseif (Get-Command java -ErrorAction SilentlyContinue) { $java = (Get-Command java).Source }
if (-not $java) {
    Stop-WithHint 'Не найден Java. Установите JDK 17 или новее (например, Eclipse Temurin 17) или Android Studio и задайте JAVA_HOME.'
}
$javaVersionLine = (& cmd /c "`"$java`" -version 2>&1") | Select-Object -First 1
$javaMajor = 0
if ($javaVersionLine -match 'version "(\d+)(\.(\d+))?') {
    $javaMajor = [int]$Matches[1]
    if ($javaMajor -eq 1 -and $Matches[3]) { $javaMajor = [int]$Matches[3] }
}
if ($javaMajor -lt 17) { Stop-WithHint "Нужен JDK 17 или новее, найден: $javaVersionLine ($java). Задайте JAVA_HOME на JDK 17+." }
Write-Host "    $javaVersionLine"

# --- 2. Android SDK ---
Write-Step 'Проверяю Android SDK'
# Кроме обычных мест — папка Claude Desktop из Microsoft Store (MSIX): если SDK ставила сессия Claude, Windows перенаправила
# запись в %LOCALAPPDATA%\Packages\Claude_*\LocalCache\Local, и из обычного окна PowerShell %LOCALAPPDATA%\Android\Sdk пуст.
$sdkCandidates = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, (Join-Path $env:LOCALAPPDATA 'Android\Sdk'))
$sdkCandidates += Get-ChildItem (Join-Path $env:LOCALAPPDATA 'Packages') -Directory -Filter 'Claude_*' -ErrorAction SilentlyContinue |
    ForEach-Object { Join-Path $_.FullName 'LocalCache\Local\Android\Sdk' }
$sdkExisting = @($sdkCandidates | Where-Object { $_ -and (Test-Path $_) })
# Предпочтительно SDK, где уже есть нужная платформа.
$sdkRoot = ($sdkExisting | Where-Object { Test-Path (Join-Path $_ "platforms\$RequiredPlatform") } | Select-Object -First 1)
if (-not $sdkRoot) { $sdkRoot = $sdkExisting | Select-Object -First 1 }
if (-not $sdkRoot) {
    Stop-WithHint ('Не найден Android SDK. Установите Android Studio или command-line tools и задайте ANDROID_HOME ' +
        '(обычно %LOCALAPPDATA%\Android\Sdk).')
}
$missing = @()
if (-not (Test-Path (Join-Path $sdkRoot "platforms\$RequiredPlatform"))) { $missing += "platforms;$RequiredPlatform" }
if (-not (Test-Path (Join-Path $sdkRoot "build-tools\$RequiredBuildTools"))) { $missing += "build-tools;$RequiredBuildTools" }
if ($missing.Count -gt 0) {
    $sdkmanager = Join-Path $sdkRoot 'cmdline-tools\latest\bin\sdkmanager.bat'
    Stop-WithHint ("В Android SDK ($sdkRoot) не хватает пакетов: $($missing -join ', ').`n" +
        "Поставьте их в Android Studio (SDK Manager) или командой:`n" +
        "  & `"$sdkmanager`" " + (($missing | ForEach-Object { "`"$_`"" }) -join ' '))
}
$env:ANDROID_HOME = $sdkRoot
Write-Host "    $sdkRoot"

# --- 3. AAR ---
if ($NoSdk) {
    Write-Step 'Сборка БЕЗ Samsung Health Data SDK (-NoSdk)'
} else {
    Write-Step 'Готовлю AAR Samsung Health Data SDK'
    New-Item -ItemType Directory -Force -Path $libsDir | Out-Null
    if ($Sdk) {
        if (-not (Test-Path $Sdk)) { Stop-WithHint "Файл не найден: $Sdk" }
        $Sdk = (Resolve-Path $Sdk).Path
        Get-ChildItem $libsDir -Filter 'samsung-health-data-api*.aar' | Remove-Item -Force
        if ($Sdk -like '*.zip') {
            Add-Type -AssemblyName System.IO.Compression.FileSystem
            $zip = [System.IO.Compression.ZipFile]::OpenRead($Sdk)
            try {
                $entry = $zip.Entries | Where-Object { $_.Name -like 'samsung-health-data-api*.aar' } | Select-Object -First 1
                if (-not $entry) { Stop-WithHint "В архиве $Sdk нет файла samsung-health-data-api*.aar — это архив Samsung Health Data SDK?" }
                [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, (Join-Path $libsDir $entry.Name), $true)
            } finally { $zip.Dispose() }
        } elseif ($Sdk -like '*.aar') {
            Copy-Item $Sdk -Destination $libsDir -Force
        } else {
            Stop-WithHint "Ожидался .aar или .zip Samsung Health Data SDK, получено: $Sdk"
        }
    }
    $aar = Get-ChildItem $libsDir -Filter 'samsung-health-data-api*.aar' -ErrorAction SilentlyContinue | Select-Object -First 1
    if (-not $aar) {
        Stop-WithHint ('В android\libs\ нет AAR. Скачайте Samsung Health Data SDK на developer.samsung.com/health/data ' +
            'и укажите путь: -Sdk <путь к zip или aar>.')
    }
    Write-Host "    $($aar.Name) (в git не попадает: android/libs/*.aar в .gitignore)"
}

# --- 4. Пути без не-ASCII символов ---
# Своя папка сборки для каждой копии проекта (по хешу пути): копии не путают кэши друг друга.
$sha = [System.Security.Cryptography.SHA256]::Create()
$repoHash = (($sha.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($repoDir.ToLowerInvariant())) |
    Select-Object -First 4 | ForEach-Object { $_.ToString('x2') }) -join '')
$buildDir = $env:HEALTHBRIDGE_BUILD_DIR
if (-not $buildDir) { $buildDir = Join-Path $env:LOCALAPPDATA "HealthBridge-build\sdk-$repoHash" }
if (Test-NonAscii $buildDir) {
    $buildDir = Join-Path $env:SystemDrive "HealthBridge-build\sdk-$repoHash"
    Write-Host "    В пути профиля есть не-ASCII символы — папка сборки: $buildDir" -ForegroundColor Yellow
}
$env:HEALTHBRIDGE_BUILD_DIR = $buildDir
if (-not $env:GRADLE_USER_HOME -and (Test-NonAscii $HOME)) {
    $env:GRADLE_USER_HOME = Join-Path $env:SystemDrive 'gradle-home'
    Write-Host "    В пути профиля есть не-ASCII символы — GRADLE_USER_HOME: $env:GRADLE_USER_HOME" -ForegroundColor Yellow
}

$substDrive = $null
$workDir = $androidDir
if (Test-NonAscii $repoDir) {
    $used = (Get-PSDrive -PSProvider FileSystem).Name
    $letter = 'HIJKLMNOPQRSTUVWXYZ'.ToCharArray() | Where-Object { $used -notcontains [string]$_ } | Select-Object -Last 1
    if (-not $letter) { Stop-WithHint 'Путь к проекту содержит не-ASCII символы, а свободной буквы диска для subst нет. Склонируйте проект в путь из латиницы.' }
    $substDrive = "$($letter):"
    Write-Step "Путь с не-ASCII символами — временно монтирую проект на $substDrive (subst)"
    & subst.exe $substDrive $repoDir
    if ($LASTEXITCODE -ne 0) { Stop-WithHint "subst $substDrive не удался." }
    $workDir = "$substDrive\android"
}

# --- 5. Сборка ---
$exitCode = 1
try {
    Write-Step 'Собираю debug-APK (первая сборка скачивает Gradle и зависимости — несколько минут)'
    # Буква subst может меняться от запуска к запуску — инкрементальная компиляция Kotlin этого не переносит.
    $gradleArgs = @('--no-daemon', '-Pkotlin.incremental=false', '--project-cache-dir', (Join-Path $buildDir 'gradle-cache'), 'assembleDebug')
    if ($NoSdk) { $gradleArgs = @('-PnoSamsungSdk') + $gradleArgs }
    Push-Location $workDir
    try {
        & .\gradlew.bat @gradleArgs
        $exitCode = $LASTEXITCODE
    } finally { Pop-Location }
} finally {
    if ($substDrive) { & subst.exe $substDrive /D | Out-Null }
}
if ($exitCode -ne 0) { Stop-WithHint "Gradle завершился с ошибкой (код $exitCode). Смотрите строки с «e:» и «What went wrong» выше." }

$apk = Get-ChildItem (Join-Path $buildDir 'app\outputs\apk\debug') -Filter '*.apk' -ErrorAction SilentlyContinue |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
if (-not $apk) { Stop-WithHint "Сборка прошла, но APK не найден в $buildDir\app\outputs\apk\debug." }

# --- 6. Проверка: SDK внутри APK ---
Add-Type -AssemblyName System.IO.Compression.FileSystem
$marker = [System.Text.Encoding]::ASCII.GetBytes('Lcom/samsung/android/sdk/health/data/HealthDataService;')
$hasSdk = $false
$zip = [System.IO.Compression.ZipFile]::OpenRead($apk.FullName)
try {
    foreach ($e in ($zip.Entries | Where-Object { $_.Name -like 'classes*.dex' })) {
        $ms = New-Object System.IO.MemoryStream
        $s = $e.Open(); $s.CopyTo($ms); $s.Dispose()
        $text = [System.Text.Encoding]::ASCII.GetString($ms.ToArray())
        if ($text.Contains([System.Text.Encoding]::ASCII.GetString($marker))) { $hasSdk = $true; break }
    }
} finally { $zip.Dispose() }
if (-not $NoSdk -and -not $hasSdk) { Stop-WithHint 'APK собран, но классов Samsung Health Data SDK в нём нет. Проверьте, что AAR лежит в android\libs\.' }
if ($NoSdk -and $hasSdk) { Stop-WithHint 'Сборка -NoSdk, но классы SDK в APK есть — проверьте android/app/build.gradle.kts.' }

Write-Host ""
Write-Host ("APK готов (" + $(if ($hasSdk) { 'с Samsung Health Data SDK' } else { 'без SDK' }) + "): $($apk.FullName)") -ForegroundColor Green
# S8: та же сборка собирает и приложение для часов (модуль wear), подписанное тем же ключом, что и телефонное.
$wearApk = Get-ChildItem (Join-Path $buildDir 'wear\outputs\apk\debug') -Filter '*.apk' -ErrorAction SilentlyContinue |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
if ($wearApk) { Write-Host "APK для часов: $($wearApk.FullName) (ставится на часы: android\tools\install-watch.ps1)" -ForegroundColor Green }
if ($OutDir) {
    New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
    Copy-Item $apk.FullName -Destination $OutDir -Force
    if ($wearApk) { Copy-Item $wearApk.FullName -Destination (Join-Path $OutDir 'healthbridge-wear.apk') -Force }
    Write-Host ("Скопирован в: $OutDir" + $(if ($wearApk) { ' (и healthbridge-wear.apk для часов)' } else { '' }))
}

# --- 7. Установка ---
if ($Install) {
    Write-Step 'Ставлю APK на телефон (adb)'
    $adb = Join-Path $sdkRoot 'platform-tools\adb.exe'
    if (-not (Test-Path $adb)) {
        $cmd = Get-Command adb -ErrorAction SilentlyContinue
        if ($cmd) { $adb = $cmd.Source } else { Stop-WithHint 'Не найден adb. Поставьте пакет platform-tools (winget install Google.PlatformTools, SDK Manager или sdkmanager "platform-tools").' }
    }
    $devices = (& $adb devices) | Select-Object -Skip 1 | Where-Object { $_ -match '\sdevice$' }
    if (-not $devices) {
        Stop-WithHint ('Телефон не виден в adb. Включите на телефоне «Отладку по USB» (или «Беспроводную отладку» и adb pair/connect), ' +
            'подключите кабель и подтвердите доступ на экране телефона.')
    }
    $out = (& $adb install -r $apk.FullName 2>&1) -join "`n"
    Write-Host $out
    if ($out -match 'INSTALL_FAILED_UPDATE_INCOMPATIBLE') {
        Stop-WithHint ('На телефоне стоит HealthBridge с другой подписью (например, APK из GitHub Actions). ' +
            'Удалите его (данные приложения пропадут, данные Samsung Health — нет) и запустите скрипт ещё раз.')
    }
    if ($out -notmatch 'Success') { Stop-WithHint 'adb install не удался — сообщение выше.' }
    Write-Host 'Установлено.' -ForegroundColor Green
}
