<#
.SYNOPSIS
  Запуск healthbridge с окружением Python вне Google Диска; автозапуск приёмника с иконкой в трее.

.DESCRIPTION
  Задаёт UV_PROJECT_ENVIRONMENT = %LOCALAPPDATA%\HealthBridge\venv (как требует CLAUDE.md: Диск не должен
  синхронизировать окружение) и выполняет `uv run healthbridge <аргументы>` в папке pc.
  Первый запуск сам создаст окружение (uv sync).

  Свои команды скрипта:
    install-autostart    приёмник с иконкой в трее при входе в Windows (ярлык в папке «Автозагрузка») и запуск сейчас
    uninstall-autostart  убрать ярлык и остановить приёмник в трее

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File pc\tools\hb.ps1 receiver
  powershell -ExecutionPolicy Bypass -File pc\tools\hb.ps1 pair
  powershell -ExecutionPolicy Bypass -File pc\tools\hb.ps1 install-autostart
  powershell -ExecutionPolicy Bypass -File pc\tools\hb.ps1 uninstall-autostart
#>
$ErrorActionPreference = 'Stop'
$pcDir = Split-Path -Parent $PSScriptRoot
$hbLocal = Join-Path $env:LOCALAPPDATA 'HealthBridge'
$venv = Join-Path $hbLocal 'venv'
$env:UV_PROJECT_ENVIRONMENT = $venv
$launcher = Join-Path $hbLocal 'autostart.pyw'
$shortcut = Join-Path ([Environment]::GetFolderPath('Startup')) 'HealthBridge.lnk'
$pythonw = Join-Path $venv 'Scripts\pythonw.exe'

function Assert-Uv {
    if (-not (Get-Command uv -ErrorAction SilentlyContinue)) {
        Write-Host 'Не найден uv. Установите: winget install --id=astral-sh.uv -e' -ForegroundColor Red
        exit 1
    }
}

function Stop-Tray {
    # Процессы приёмника в трее: лаунчер автозапуска и `healthbridge tray` (и их дочерние python из venv).
    $procs = Get-CimInstance Win32_Process -Filter "Name like 'python%'" |
        Where-Object { $_.CommandLine -and ($_.CommandLine -like '*autostart.pyw*' -or $_.CommandLine -match 'healthbridge(\.exe)?"?\s+tray') }
    foreach ($p in $procs) {
        Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue
    }
    return @($procs).Count
}

function Install-Autostart {
    Assert-Uv
    Push-Location $pcDir
    try {
        & uv sync --quiet
        if ($LASTEXITCODE -ne 0) { throw "uv sync завершился с кодом $LASTEXITCODE" }
    } finally {
        Pop-Location
    }
    if (-not (Test-Path $pythonw)) { throw "Нет $pythonw — окружение не создано" }
    New-Item -ItemType Directory -Force $hbLocal | Out-Null
    Copy-Item (Join-Path $PSScriptRoot 'autostart.pyw') $launcher -Force

    $shell = New-Object -ComObject WScript.Shell
    $lnk = $shell.CreateShortcut($shortcut)
    $lnk.TargetPath = $pythonw
    $lnk.Arguments = "`"$launcher`" `"$pcDir`""
    $lnk.WorkingDirectory = $hbLocal
    $lnk.Description = 'HealthBridge: приёмник данных телефона (иконка в трее)'
    $lnk.Save()

    $stopped = Stop-Tray
    if ($stopped) { Write-Host "Остановлен прежний приёмник в трее (процессов: $stopped)." }
    Start-Process -FilePath $pythonw -ArgumentList "`"$launcher`"", "`"$pcDir`"" -WorkingDirectory $hbLocal
    Write-Host "Автозапуск включён: $shortcut" -ForegroundColor Green
    Write-Host 'Приёмник запущен: иконка HealthBridge в трее (может прятаться под стрелкой ^ у часов).'
    Write-Host 'Если открыто окно «hb.ps1 receiver» — закройте его: порт 8765 может занимать только один приёмник.'
    Write-Host 'Если Windows спросит про брандмауэр для pythonw.exe — разрешите доступ в частных сетях.'
}

function Uninstall-Autostart {
    $removed = $false
    if (Test-Path $shortcut) { Remove-Item $shortcut -Force; $removed = $true }
    if (Test-Path $launcher) { Remove-Item $launcher -Force }
    $stopped = Stop-Tray
    if ($removed) { Write-Host "Автозапуск выключен: удалён $shortcut" -ForegroundColor Green }
    else { Write-Host 'Ярлыка автозапуска не было.' }
    if ($stopped) { Write-Host "Приёмник в трее остановлен (процессов: $stopped)." }
    Write-Host "Данные и сопряжение не тронуты (папка $env:USERPROFILE\HealthBridge)."
}

switch ($args[0]) {
    'install-autostart' { Install-Autostart; exit 0 }
    'uninstall-autostart' { Uninstall-Autostart; exit 0 }
}

Assert-Uv
Push-Location $pcDir
try {
    & uv run healthbridge @args
    exit $LASTEXITCODE
} finally {
    Pop-Location
}
