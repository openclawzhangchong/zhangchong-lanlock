@echo off
chcp 65001 >nul
cd /d "%~dp0"
start "" "LanLock-Silent.exe"
echo.
echo   局域网锁屏服务已启动。
echo   请查看同目录下的 lanlock.log 获取手机访问地址。
echo.
timeout /t 4
