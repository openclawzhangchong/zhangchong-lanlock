$ErrorActionPreference = 'Stop'
$dir = Split-Path -Parent $MyInvocation.MyCommand.Path
$exe = Join-Path $dir 'LanLock-Silent.exe'

if (-not (Test-Path $exe)) {
    Write-Host "错误：未找到 LanLock-Silent.exe，请把脚本和 exe 放在同一目录。" -ForegroundColor Red
    exit 1
}

$startup = [Environment]::GetFolderPath('Startup')
$shortcut = Join-Path $startup 'LanLock.lnk'
$ws = New-Object -ComObject WScript.Shell
$sc = $ws.CreateShortcut($shortcut)
$sc.TargetPath = $exe
$sc.WorkingDirectory = $dir
$sc.Description = 'LAN lock screen service'
$sc.Save()

Write-Host "已写入开机启动目录：$shortcut" -ForegroundColor Green

$running = Get-Process -Name 'LanLock-Silent' -ErrorAction SilentlyContinue
if (-not $running) {
    Start-Process -FilePath $exe -WorkingDirectory $dir -WindowStyle Hidden
    Write-Host "服务已立即启动。" -ForegroundColor Green
} else {
    Write-Host "服务已经在运行中。" -ForegroundColor Green
}
Write-Host "以后每次登录 Windows 都会自动在后台运行。" -ForegroundColor Green
