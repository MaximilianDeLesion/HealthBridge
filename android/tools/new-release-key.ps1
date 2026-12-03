<#
.SYNOPSIS
  Создаёт ключ подписи релизных APK HealthBridge и (по вашему согласию) кладёт его в секреты GitHub-репозитория.

.DESCRIPTION
  Зачем: чтобы каждая следующая версия APK из GitHub Releases ставилась поверх предыдущей, подпись должна быть
  всегда одна и та же. Ключ создаёте вы, на своём ПК; в git он не попадает (*.jks в .gitignore, да и лежит он вне репозитория).

  Что делает:
    1. Создаёт keystore %USERPROFILE%\HealthBridge-release-key\healthbridge-release.jks (RSA 4096, 100 лет)
       и файл с паролем рядом. Если keystore уже есть — ничего не перезаписывает.
    2. Печатает, что сохранить: КОПИЮ ПАПКИ СДЕЛАЙТЕ В НАДЁЖНОМ МЕСТЕ (менеджер паролей, флешка).
       Потеряете ключ — новые версии придётся ставить, удалив старую.
    3. С ключом -SetGitHubSecrets записывает четыре секрета в репозиторий через `gh` (значения не печатаются):
       HB_KEYSTORE_BASE64, HB_KEYSTORE_PASSWORD, HB_KEY_ALIAS, HB_KEY_PASSWORD.

  Нужны: keytool (JDK 17+, он же в Android Studio) и, для -SetGitHubSecrets, GitHub CLI (`gh auth login`).

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File android\tools\new-release-key.ps1
  powershell -ExecutionPolicy Bypass -File android\tools\new-release-key.ps1 -SetGitHubSecrets
#>
[CmdletBinding()]
param(
    [switch]$SetGitHubSecrets,
    [string]$Repo = 'MaximilianDeLesion/HealthBridge'
)
$ErrorActionPreference = 'Stop'

$dir = Join-Path $env:USERPROFILE 'HealthBridge-release-key'
$jks = Join-Path $dir 'healthbridge-release.jks'
$pwFile = Join-Path $dir 'password.txt'
$alias = 'healthbridge'

$keytool = $null
if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\keytool.exe'))) { $keytool = Join-Path $env:JAVA_HOME 'bin\keytool.exe' }
elseif (Get-Command keytool -ErrorAction SilentlyContinue) { $keytool = (Get-Command keytool).Source }
if (-not $keytool) { Write-Host 'Не найден keytool: поставьте JDK 17+ или задайте JAVA_HOME (JDK из Android Studio: <папка>\jbr).' -ForegroundColor Red; exit 1 }

if (Test-Path $jks) {
    Write-Host "Ключ уже есть: $jks (не перезаписываю)." -ForegroundColor Yellow
    if (-not (Test-Path $pwFile)) { Write-Host "Нет файла пароля $pwFile — без него секреты не задать." -ForegroundColor Red; exit 1 }
} else {
    New-Item -ItemType Directory -Force $dir | Out-Null
    # Случайный пароль из 32 символов; в командной строке keytool не светится (читается из переменной окружения).
    $bytes = New-Object byte[] 24
    [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
    $pw = [Convert]::ToBase64String($bytes).Replace('+', 'A').Replace('/', 'B').Replace('=', 'C')
    $env:HB_KS_PW = $pw
    $prev = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    & $keytool -genkeypair -keystore $jks -storetype PKCS12 -alias $alias -keyalg RSA -keysize 4096 -validity 36500 `
        -dname 'CN=HealthBridge' -storepass:env HB_KS_PW -keypass:env HB_KS_PW 2>&1 | Out-Null
    $code = $LASTEXITCODE
    $ErrorActionPreference = $prev
    Remove-Item Env:HB_KS_PW
    if ($code -ne 0 -or -not (Test-Path $jks)) { Write-Host 'keytool не создал ключ.' -ForegroundColor Red; exit 1 }
    Set-Content -Path $pwFile -Value $pw -Encoding ASCII -NoNewline
    Write-Host "Ключ создан: $jks" -ForegroundColor Green
}

Write-Host ''
Write-Host "СОХРАНИТЕ КОПИЮ ПАПКИ $dir в надёжном месте (не в репозитории, не в публичном облаке)." -ForegroundColor Yellow
Write-Host 'Без этого ключа новые версии APK не встанут поверх старых.'

if ($SetGitHubSecrets) {
    if (-not (Get-Command gh -ErrorAction SilentlyContinue)) { Write-Host 'Не найден gh (GitHub CLI).' -ForegroundColor Red; exit 1 }
    $pw = (Get-Content $pwFile -Raw).Trim()
    [Convert]::ToBase64String([IO.File]::ReadAllBytes($jks)) | & gh secret set HB_KEYSTORE_BASE64 --repo $Repo
    $pw | & gh secret set HB_KEYSTORE_PASSWORD --repo $Repo
    $alias | & gh secret set HB_KEY_ALIAS --repo $Repo
    $pw | & gh secret set HB_KEY_PASSWORD --repo $Repo
    Write-Host "Секреты записаны в $Repo. Дальше релиз подписывается этим ключом." -ForegroundColor Green
} else {
    Write-Host ''
    Write-Host 'Секреты GitHub не записаны. Чтобы записать, запустите скрипт ещё раз с ключом -SetGitHubSecrets.'
}
