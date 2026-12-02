Get-CimInstance Win32_Process -Filter "Name='powershell.exe'" |
    Where-Object { $_.CommandLine -like '*sim-stress.ps1*' } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
Start-Sleep 1
Remove-Item 'D:\robotscheduler\robot-scheduler\logs\sim-stress-parent.log' -Force -ErrorAction SilentlyContinue
Remove-Item 'D:\robotscheduler\robot-scheduler\logs\sim-stress-parent-err.log' -Force -ErrorAction SilentlyContinue
Write-Output "old stress processes killed, logs freed"
