<#
.SYNOPSIS
  Ставит HealthBridge на Galaxy Watch (Wear OS) по Wi-Fi через adb. Инструкция: docs/WATCH.md.

.DESCRIPTION
  1. Находит adb (%LOCALAPPDATA%\Android\Sdk\platform-tools или adb из PATH).
  2. Сопряжение: adb pair <IP:порт> <код> — данные с экрана часов «Беспроводная отладка → Сопряжение нового устройства».
     Нужно один раз; часы запоминают ПК.
  3. Подключение: adb connect <IP:порт> — IP и порт с главного экрана «Беспроводной отладки» (порт другой, чем у сопряжения).
  4. adb install -r <APK часов>, затем открывает приложение на часах (так ставятся фоновые проверки заряда).
  Чего не хватает в параметрах, скрипт спросит. Ничего не скачивает, секретов не использует.

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File android\tools\install-watch.ps1
.EXAMPLE
  powershell -ExecutionPolicy Bypass -File android\tools\install-watch.ps1 -Pair 192.168.1.50:37123 -Code 123456 -Connect 192.168.1.50:41234
#>
[CmdletBinding()]
param(
    # IP:порт из окна «Сопряжение нового устройства» на часах (только при первом подключении).
    [string]$Pair,
    # Шестизначный код из того же окна.
    [string]$Code,
    # IP:порт с главного экрана «Беспроводная отладка» на часах.
    [string]$Connect,
    # APK часов. По умолчанию — healthbridge-wear.apk из папки «Загрузки».
    [string]$Apk,
    # Не спрашивать недостающее (для запуска из других скриптов).
    [switch]$NoPrompt
)

$ErrorActionPreference = 'Stop'
$Package = 'io.github.maximiliandelesion.healthbridge'
$Activity = "$Package/$Package.wear.MainActivity"
$GuideUrl = 'https://github.com/MaximilianDeLesion/HealthBridge/blob/main/docs/WATCH.md'

function Write-Step([string]$text) { Write-Host "==> $text" -ForegroundColor Cyan }
function Stop-WithHint([string]$text) {
    Write-Host ""
    Write-Host "ОШИБКА: $text" -ForegroundColor Red
    Write-Host "Подробно: $GuideUrl"
    exit 1
}
function Test-HostPort([string]$s) { return $s -match '^\s*[0-9a-fA-F:.\[\]]+:\d{2,5}\s*$' }
function Ask([string]$prompt) {
    if ($NoPrompt) { return '' }
    return (Read-Host $prompt).Trim()
}
function Invoke-Adb([string[]]$adbArgs) {
    # Windows PowerShell 5.1 при Stop превращает вывод adb в stderr («daemon started…») в ошибку — здесь это не ошибка.
    $ErrorActionPreference = 'Continue'
    $out = (& $script:adb @adbArgs 2>&1 | ForEach-Object { "$_" }) -join "`n"
    return $out.Trim()
}

# --- 1. adb ---
Write-Step 'Ищу adb'
# Папки Android SDK по порядку: переменные окружения, обычная папка, затем папка Claude Desktop из Microsoft Store
# (MSIX): если SDK ставила сессия Claude, Windows перенаправила запись в %LOCALAPPDATA%\Packages\Claude_*\LocalCache\Local,
# и из обычного окна PowerShell по пути %LOCALAPPDATA%\Android\Sdk его не видно.
function Get-SdkCandidates {
    $list = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, (Join-Path $env:LOCALAPPDATA 'Android\Sdk'))
    $list += Get-ChildItem (Join-Path $env:LOCALAPPDATA 'Packages') -Directory -Filter 'Claude_*' -ErrorAction SilentlyContinue |
        ForEach-Object { Join-Path $_.FullName 'LocalCache\Local\Android\Sdk' }
    return $list | Where-Object { $_ }
}
$adb = Get-SdkCandidates | ForEach-Object { Join-Path $_ 'platform-tools\adb.exe' } | Where-Object { Test-Path $_ } | Select-Object -First 1
if (-not $adb -and (Get-Command adb -ErrorAction SilentlyContinue)) { $adb = (Get-Command adb).Source }
if (-not $adb) {
    Stop-WithHint ("Не найден adb (искал: $((Get-SdkCandidates) -join '; '); и adb в PATH).`n" +
        'Поставьте Android SDK Platform-Tools одной командой в окне PowerShell:' + "`n" +
        '  winget install Google.PlatformTools' + "`n" +
        'затем откройте новое окно PowerShell и запустите скрипт ещё раз. Или: Android Studio → SDK Manager → SDK Tools → ' +
        'Android SDK Platform-Tools.')
}
Write-Host "    $adb"
# Сервер adb — отдельным процессом без перехвата вывода: иначе запущенный им фоновый процесс держит канал вывода
# и скрипт ждёт вечно.
$srv = Start-Process -FilePath $adb -ArgumentList 'start-server' -WindowStyle Hidden -PassThru
[void]$srv.WaitForExit(20000)

# --- 2. APK ---
if (-not $Apk) { $Apk = Join-Path ([Environment]::GetFolderPath('UserProfile')) 'Downloads\healthbridge-wear.apk' }
if (-not (Test-Path $Apk)) {
    Stop-WithHint ("Нет файла APK часов: $Apk`n" +
        'Укажите путь параметром -Apk или положите healthbridge-wear.apk в «Загрузки». APK часов должен быть подписан тем же ' +
        'ключом, что и приложение на телефоне (оба из одной сборки: build-with-sdk.ps1 на этом ПК или оба из релиза GitHub).')
}
$Apk = (Resolve-Path $Apk).Path
Write-Host "    APK: $Apk"

function Get-Watches {
    $lines = (Invoke-Adb @('devices')) -split "`n" | Select-Object -Skip 1 | Where-Object { $_ -match '\S+\s+device\s*$' }
    $serials = $lines | ForEach-Object { ($_ -split '\s+')[0] }
    $watches = @()
    foreach ($s in $serials) {
        $ch = Invoke-Adb @('-s', $s, 'shell', 'getprop', 'ro.build.characteristics')
        if ($ch -match 'watch') { $watches += $s }
    }
    return ,$watches
}

# --- 3. Сопряжение и подключение ---
$watches = Get-Watches
if ($watches.Count -eq 0 -and -not $Connect) {
    if (-not $Pair) {
        Write-Host ''
        Write-Host 'Часы не подключены к adb. На часах: Настройки → Параметры разработчика → Беспроводная отладка.' -ForegroundColor Yellow
        Write-Host 'Если ПК ещё не сопряжён с часами — нажмите там «Сопряжение нового устройства» и введите IP:порт и код из этого окна.'
        Write-Host 'Если уже сопряжён — просто нажмите Enter.'
        $Pair = Ask 'IP:порт сопряжения (например 192.168.1.50:37123) или Enter'
    }
}
if ($Pair) {
    if (-not (Test-HostPort $Pair)) { Stop-WithHint "«$Pair» не похоже на IP:порт (например 192.168.1.50:37123)." }
    if (-not $Code) { $Code = Ask 'Код сопряжения (6 цифр)' }
    if ($Code -notmatch '^\d{6}$') { Stop-WithHint "Код сопряжения — 6 цифр с экрана часов, получено: «$Code»." }
    Write-Step "Сопряжение с часами: adb pair $Pair"
    $out = Invoke-Adb @('pair', $Pair.Trim(), $Code)
    Write-Host "    $out"
    if ($out -notmatch 'Successfully paired') {
        if ($out -match 'Wrong password|wrong password|PAIRING_CODE') {
            Stop-WithHint 'Часы не приняли код. Код и порт меняются при каждом открытии «Сопряжение нового устройства» — откройте окно заново и введите новые.'
        }
        Stop-WithHint ('Сопряжение не прошло. Проверьте: часы и ПК в одной сети Wi-Fi; окно «Сопряжение нового устройства» на часах ' +
            'ещё открыто (порт и код действуют, пока оно открыто); в Параметрах разработчика включено «Отключить автоматический Wi-Fi», ' +
            'иначе часы выключают Wi-Fi рядом с телефоном.')
    }
    if (-not $Connect) {
        Write-Host ''
        Write-Host 'Теперь закройте окно сопряжения на часах. На экране «Беспроводная отладка» указаны IP-адрес и порт (порт другой).' -ForegroundColor Yellow
        $Connect = Ask 'IP:порт с экрана «Беспроводная отладка» (например 192.168.1.50:41234)'
    }
}
if (-not $Connect -and $watches.Count -eq 0) {
    $Connect = Ask 'IP:порт с экрана «Беспроводная отладка» на часах (например 192.168.1.50:41234)'
}
if ($Connect) {
    if (-not (Test-HostPort $Connect)) { Stop-WithHint "«$Connect» не похоже на IP:порт (например 192.168.1.50:41234)." }
    Write-Step "Подключаюсь к часам: adb connect $Connect"
    $out = Invoke-Adb @('connect', $Connect.Trim())
    Write-Host "    $out"
    if ($out -notmatch 'connected to') {
        Stop-WithHint ('Не удалось подключиться к часам. Проверьте: порт — с главного экрана «Беспроводная отладка» (не из окна сопряжения); ' +
            'часы и ПК в одной сети Wi-Fi; ПК сопряжён с часами (список «Сопряжённые устройства» на том же экране). ' +
            'Если не сопряжён — запустите скрипт с -Pair и -Code.')
    }
    Start-Sleep -Seconds 1
    $watches = Get-Watches
}
if ($watches.Count -eq 0) {
    $all = Invoke-Adb @('devices')
    if ($all -match 'unauthorized') { Stop-WithHint 'Часы видны, но не разрешили отладку: подтвердите запрос на экране часов и запустите скрипт ещё раз.' }
    Stop-WithHint ("adb не видит часов. Список устройств adb:`n$all`n" +
        'Включите на часах «Отладка ADB» и «Беспроводная отладка» и укажите -Connect <IP:порт>.')
}
if ($watches.Count -gt 1) {
    if ($Connect -and ($watches -contains $Connect.Trim())) { $watches = @($Connect.Trim()) }
    else { Stop-WithHint "Подключено несколько часов: $($watches -join ', '). Укажите нужные параметром -Connect <IP:порт>." }
}
$watch = $watches[0]
$model = Invoke-Adb @('-s', $watch, 'shell', 'getprop', 'ro.product.model')
$sdkInt = Invoke-Adb @('-s', $watch, 'shell', 'getprop', 'ro.build.version.sdk')
Write-Host "    Часы: $model ($watch), API $sdkInt"
if ($sdkInt -match '^\d+$' -and [int]$sdkInt -lt 30) { Stop-WithHint "На часах Wear OS ниже 3 (API $sdkInt). HealthBridge для часов нужен Wear OS 3 или новее (Galaxy Watch4 и новее)." }

# --- 4. Установка ---
Write-Step 'Ставлю HealthBridge на часы (adb install -r)'
$out = Invoke-Adb @('-s', $watch, 'install', '-r', $Apk)
Write-Host "    $out"
if ($out -match 'INSTALL_FAILED_UPDATE_INCOMPATIBLE') {
    Stop-WithHint ('На часах уже стоит HealthBridge с другой подписью. Удалите его и запустите скрипт ещё раз:' + "`n" +
        "  & `"$adb`" -s $watch uninstall $Package")
}
if ($out -match 'INSTALL_FAILED_VERSION_DOWNGRADE') {
    Stop-WithHint "На часах стоит более новая версия HealthBridge. Если нужно поставить эту — удалите старую: & `"$adb`" -s $watch uninstall $Package"
}
if ($out -match 'INSTALL_FAILED_OLDER_SDK') { Stop-WithHint 'Версия Wear OS на часах ниже, чем нужна приложению (Wear OS 3+).' }
if ($out -match 'INSTALL_FAILED_INSUFFICIENT_STORAGE') { Stop-WithHint 'На часах не хватает места. Удалите ненужные приложения или циферблаты.' }
if ($out -notmatch 'Success') { Stop-WithHint 'adb install не удался — сообщение выше.' }
Write-Host 'Установлено.' -ForegroundColor Green

# --- 5. Первый запуск: ставит фоновые проверки и сразу шлёт заряд на телефон ---
Write-Step 'Открываю HealthBridge на часах'
$out = Invoke-Adb @('-s', $watch, 'shell', 'am', 'start', '-n', $Activity)
if ($out -match 'Error') { Write-Host "    Не открылось само ($out) — откройте HealthBridge на часах вручную один раз." -ForegroundColor Yellow }
else { Write-Host '    Открыто. На часах нажмите «Отправить сейчас» — заряд появится в «Сводке» на телефоне.' }

Write-Host ''
Write-Host 'Готово. Когда закончите, выключите на часах «Беспроводную отладку» и «Отладку ADB»' -ForegroundColor Green
Write-Host '(Настройки → Параметры разработчика): с включённой отладкой часы держат Wi-Fi и тратят больше батареи.'
