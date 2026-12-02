# One-shot: clean all mocks -> start 3 -> wait online -> clear old data -> start stress
$ErrorActionPreference = "Continue"
$logDir = "D:\robotscheduler\robot-scheduler\logs"
$jar = "D:\workspace\qc-robot\qcrobotmock_new\target\qcrobotmock-0.0.1-SNAPSHOT.jar"
$config = "D:\robotscheduler\robot-scheduler\scripts\sim-robot-config-1201SM.yml"
$Scheduler = "http://127.0.0.1:8877"

Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
    Where-Object { $_.CommandLine -match 'qcrobotmock' } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
Get-CimInstance Win32_Process -Filter "Name='powershell.exe'" |
    Where-Object { $_.CommandLine -like '*sim-stress.ps1*' } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
Start-Sleep -Seconds 3
Write-Output "cleaned old processes"

$specs = @(
    @{ code = "RB_SIM_201"; sn = "SN_RB_SIM_201"; name = "RB_SIM_201"; x = 11.3; y = 1.36; port = 8095 },
    @{ code = "RB_SIM_202"; sn = "SN_RB_SIM_202"; name = "RB_SIM_202"; x = 4.76; y = -4.34; port = 8096 },
    @{ code = "RB_SIM_203"; sn = "SN_RB_SIM_203"; name = "RB_SIM_203"; x = -10.06; y = -4.63; port = 8097 }
)
foreach ($s in $specs) {
    $p = Start-Process java -ArgumentList @(
        "-Xmx256m", "-jar", $jar, "--config=$config", "--server.port=$($s.port)",
        "--robot.robot-code=$($s.code)", "--robot.serial-no=$($s.sn)", "--robot.robot-name=$($s.name)",
        "--motion.initial-x=$($s.x)", "--motion.initial-y=$($s.y)",
        "--motion.home-x=$($s.x)", "--motion.home-y=$($s.y)",
        "--simulation.initial-battery-percent=90"
    ) -RedirectStandardOutput "$logDir\mock-$($s.name).log" -RedirectStandardError "$logDir\mock-$($s.name)-err.log" -PassThru
    Write-Output "started $($s.name) port=$($s.port) pid=$($p.Id)"
}

$deadline = (Get-Date).AddSeconds(120)
$online = 0
while ((Get-Date) -lt $deadline) {
    Start-Sleep -Seconds 10
    try {
        $j = Invoke-RestMethod -Uri "$Scheduler/api/v1/runtime/fleets/snapshot" -TimeoutSec 8
        $online = @($j.data.robots | Where-Object { $_.online_status -eq "online" }).Count
    } catch { $online = 0 }
    if ($online -ge 3) { break }
}
Write-Output "online robots: $online"
if ($online -lt 3) { Write-Error "expected 3 online, got $online"; exit 1 }

Remove-Item "$logDir\sim-stress-results.jsonl", "$logDir\sim-stress-stats.log", "$logDir\sim-stress.stop" -Force -ErrorAction SilentlyContinue
$parent = Start-Process powershell -ArgumentList @("-NoProfile", "-ExecutionPolicy", "Bypass", "-File", "D:\robotscheduler\robot-scheduler\scripts\sim-stress.ps1") -WindowStyle Minimized -PassThru
Start-Sleep -Seconds 8
Write-Output "stress parent pid=$($parent.Id)"
