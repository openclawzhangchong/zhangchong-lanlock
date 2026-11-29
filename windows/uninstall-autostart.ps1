$ErrorActionPreference = 'SilentlyContinue'
$startup = [Environment]::GetFolderPath('Startup')
$shortcut = Join-Path $startup 'LanLock.lnk'

if (Test-Path $shortcut) {
    Remove-Item $shortcut -Force
    Write-Host "已移除开机自启。" -ForegroundColor Green
} else {
    Write-Host "没有找到开机自启项。" -ForegroundColor Yellow
}

Get-Process -Name 'LanLock-Silent' -ErrorAction SilentlyContinue | Stop-Process -Force
Write-Host "已停止后台服务。" -ForegroundColor Green
