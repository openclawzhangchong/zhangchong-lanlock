@echo off
chcp 65001 >nul
cd /d "%~dp0"
echo 调试模式：窗口会显示手机访问地址，关闭窗口即停止服务。
echo.
LanLock.exe
pause
