<#
.SYNOPSIS
  Запуск healthbridge с окружением Python вне Google Диска.

.DESCRIPTION
  Задаёт UV_PROJECT_ENVIRONMENT = %LOCALAPPDATA%\HealthBridge\venv (как требует CLAUDE.md: Диск не должен
  синхронизировать окружение) и выполняет `uv run healthbridge <аргументы>` в папке pc.
  Первый запуск сам создаст окружение (uv sync).

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File pc\tools\hb.ps1 receiver
  powershell -ExecutionPolicy Bypass -File pc\tools\hb.ps1 pair
  powershell -ExecutionPolicy Bypass -File pc\tools\hb.ps1 install-claude
#>
$ErrorActionPreference = 'Stop'
$pcDir = Split-Path -Parent $PSScriptRoot
$env:UV_PROJECT_ENVIRONMENT = Join-Path $env:LOCALAPPDATA 'HealthBridge\venv'
if (-not (Get-Command uv -ErrorAction SilentlyContinue)) {
    Write-Host 'Не найден uv. Установите: winget install --id=astral-sh.uv -e' -ForegroundColor Red
    exit 1
}
Push-Location $pcDir
try {
    & uv run healthbridge @args
    exit $LASTEXITCODE
} finally {
    Pop-Location
}
