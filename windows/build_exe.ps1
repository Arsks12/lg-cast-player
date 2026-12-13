param(
    [switch]$CleanTemp = $true
)

$ErrorActionPreference = "Stop"
$winDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$rootDir = Split-Path -Parent $winDir
$iconPath = Join-Path $winDir "app_icon.ico"
Push-Location $winDir
try {
    Get-ChildItem -Path $winDir -Recurse -Filter *.py | ForEach-Object {
        python -m py_compile $_.FullName
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    }

    pyinstaller --noconfirm --clean --onefile --windowed `
        --name "LG Cast Player" `
        --icon $iconPath `
        --add-data "${iconPath};." `
        --distpath (Join-Path $rootDir "dist") `
        --workpath (Join-Path $rootDir "build") `
        --specpath $rootDir `
        --collect-submodules aiohttp --collect-data aiohttp `
        --exclude-module tkinter --exclude-module _tkinter `
        --exclude-module PySide6.QtNetwork --exclude-module PySide6.QtQml --exclude-module PySide6.QtQuick `
        --exclude-module PySide6.QtSql --exclude-module PySide6.QtTest --exclude-module PySide6.QtOpenGL `
        --exclude-module PySide6.QtDBus --exclude-module numpy --exclude-module pandas `
        --exclude-module numba --exclude-module matplotlib --exclude-module scipy `
        --exclude-module pydantic --exclude-module IPython --exclude-module PIL `
        --exclude-module rich --exclude-module setuptools --exclude-module pkg_resources `
        --exclude-module pytest --exclude-module cryptography `
        lg_cast_gui.py

    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    $rootExe = Join-Path $rootDir "LG Cast Player.exe"
    $distExe = Join-Path $rootDir "dist\LG Cast Player.exe"
    try {
        Copy-Item $distExe $rootExe -Force -ErrorAction Stop
        Write-Host "Built & copied: $rootExe"
    } catch {
        Write-Host "Built: $distExe (close running LG Cast Player.exe to overwrite root copy)"
    }

    if ($CleanTemp) {
        Remove-Item (Join-Path $rootDir "build") -Recurse -Force -ErrorAction SilentlyContinue
        Remove-Item (Join-Path $rootDir "LG Cast Player.spec") -Force -ErrorAction SilentlyContinue
    }

    Write-Host "Built: $(Join-Path $rootDir 'LG Cast Player.exe')"
} finally {
    Pop-Location
}
