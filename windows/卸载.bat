@echo off
chcp 65001 >nul
cd /d "%~dp0"
"%~dp0LanLock.exe" --uninstall
