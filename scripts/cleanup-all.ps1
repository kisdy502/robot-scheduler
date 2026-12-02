$lanes = Get-CimInstance Win32_Process -Filter "Name='powershell.exe'" |
    Where-Object { $_.CommandLine -like '*sim-stress.ps1*' }
foreach ($p in $lanes) { Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue }
Start-Sleep 1
$left = (Get-CimInstance Win32_Process -Filter "Name='powershell.exe'" |
    Where-Object { $_.CommandLine -like '*sim-stress.ps1*' } | Measure-Object).Count
Write-Output "lanes left: $left"

$mocks = Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
    Where-Object { $_.CommandLine -match 'qcrobotmock' }
foreach ($m in $mocks) { Stop-Process -Id $m.ProcessId -Force -ErrorAction SilentlyContinue }
Start-Sleep 2
$mocksLeft = (Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
    Where-Object { $_.CommandLine -match 'qcrobotmock' } | Measure-Object).Count
Write-Output "mocks left: $mocksLeft"

$sched = Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
    Where-Object { $_.CommandLine -match 'robot-scheduler-boot.*SNAPSHOT.jar' }
foreach ($s in $sched) { Stop-Process -Id $s.ProcessId -Force -ErrorAction SilentlyContinue }
Start-Sleep 2
$schedLeft = (Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
    Where-Object { $_.CommandLine -match 'robot-scheduler-boot.*SNAPSHOT.jar' } | Measure-Object).Count
Write-Output "my scheduler procs left: $schedLeft"
