@echo off
setlocal
if exist "%~dp0dist\QCBY-ESP32-Flasher.exe" (
    "%~dp0dist\QCBY-ESP32-Flasher.exe" %*
) else if exist "%~dp0.venv\Scripts\python.exe" (
    "%~dp0.venv\Scripts\python.exe" "%~dp0flasher_app.py" %*
) else (
    python "%~dp0flasher_app.py" %*
)
if errorlevel 1 (
    echo Flasher failed. See pc-flasher\README.md for setup instructions.
    pause
    exit /b 1
)
