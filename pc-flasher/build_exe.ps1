param([string] $Python)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$buildRoot = Join-Path $root '.build'
$venvPython = Join-Path $root '.venv\Scripts\python.exe'
$localPython = Join-Path $env:LOCALAPPDATA 'Programs\Python\Python313\python.exe'

function Invoke-Python {
    param([string] $Executable, [string[]] $Arguments)
    & $Executable @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "Python command failed with exit code $LASTEXITCODE."
    }
}

if (-not (Test-Path -LiteralPath $venvPython)) {
    if (-not $Python) {
        if (Test-Path -LiteralPath $localPython) { $Python = $localPython }
        else { $Python = (Get-Command python.exe -ErrorAction Stop).Source }
    }
    Invoke-Python $Python @('-m', 'venv', (Join-Path $root '.venv'))
}

New-Item -ItemType Directory -Path $buildRoot -Force | Out-Null
$previousCache = $env:PYINSTALLER_CONFIG_DIR
$env:PYINSTALLER_CONFIG_DIR = Join-Path $buildRoot 'cache'
Push-Location -LiteralPath $root
try {
    Invoke-Python $venvPython @('-m', 'pip', 'install', '--no-cache-dir', '--disable-pip-version-check',
        '-r', 'requirements.txt', 'pyinstaller==6.20.0')
    Invoke-Python $venvPython @('flasher_app.py', '--self-check')
    Invoke-Python $venvPython @('-m', 'PyInstaller', '--noconfirm', '--clean', '--onefile', '--console',
        '--name', 'QCBY-ESP32-Flasher', '--distpath', (Join-Path $root 'dist'),
        '--workpath', (Join-Path $buildRoot 'work'), '--specpath', $buildRoot,
        '--add-data', ("{0}:web" -f (Join-Path $root 'web')),
        '--add-data', ("{0}:firmware-bundles" -f (Join-Path $root 'firmware-bundles')),
        '--add-data', ("{0}:watch-assets" -f (Join-Path $root 'watch-assets')),
        '--exclude-module', 'serial.tools.list_ports_osx',
        '--collect-data', 'esptool',
        '--collect-binaries', 'unicorn',
        '--collect-submodules', 'unicorn', (Join-Path $root 'flasher_app.py'))
    $exePath = Join-Path $root 'dist\QCBY-ESP32-Flasher.exe'
    # Unicorn uses dynamic JIT code; match python.exe by clearing IMAGE_DLLCHARACTERISTICS_GUARD_CF on the built EXE.
    Invoke-Python $venvPython @('-c', "import pefile, sys; p=sys.argv[1]; pe=pefile.PE(p); pe.OPTIONAL_HEADER.DllCharacteristics &= ~0x4000; pe.OPTIONAL_HEADER.CheckSum=pe.generate_checksum(); pe.write(p); pe.close()", $exePath)
    & $exePath --self-check
    if ($LASTEXITCODE -ne 0) { throw "The standalone executable failed its self-check." }
}
finally {
    Pop-Location
    $env:PYINSTALLER_CONFIG_DIR = $previousCache
}
