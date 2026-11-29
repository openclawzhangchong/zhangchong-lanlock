$ErrorActionPreference = 'Stop'

$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $isAdmin) {
    Start-Process -FilePath powershell.exe -Verb RunAs -ArgumentList @('-NoProfile','-ExecutionPolicy','Bypass','-File',('"' + $MyInvocation.MyCommand.Path + '"'))
    exit
}

$rules = @(
    @{ Name = 'LanLock Discovery UDP 51777'; Port = 51777; Proto = 'UDP' },
    @{ Name = 'LanLock Control TCP 51780';   Port = 51780; Proto = 'TCP' }
)

foreach ($r in $rules) {
    Remove-NetFirewallRule -DisplayName $r.Name -ErrorAction SilentlyContinue
    New-NetFirewallRule -DisplayName $r.Name -Direction Inbound -Protocol $r.Proto -LocalPort $r.Port -RemoteAddress LocalSubnet -Action Allow -Profile Any | Out-Null
    Write-Host ("已放行 {0} 端口 {1}（仅局域网）" -f $r.Proto, $r.Port) -ForegroundColor Green
}
Write-Host "防火墙规则设置完成。" -ForegroundColor Green
