# start-mocks-1123HD-5: map1123HD N-car mock fleet (default 5, low-memory repeated stress)
#   - N mocks (RB_SIM_101..1XX, SN reuse: re-register refreshes existing grouped RMS identities)
#   - born at first N shuffled parking points, battery 80-95 (charge chain excluded)
#   - ports 8095..8094+N
# Prereq: scheduler(8877) has map1123HD ACTIVE
# ASCII only (PS 5.1 + no-BOM safe)
param([int]$Count = 5)
if ($Count -lt 1 -or $Count -gt 29) { Write-Error "Count must be 1..29"; exit 1 }
$jar = "D:\workspace\qc-robot\qcrobotmock_new\target\qcrobotmock-0.0.1-SNAPSHOT.jar"
$config = "D:\robotscheduler\robot-scheduler\scripts\sim-robot-config-1123HD.yml"
$base = "http://127.0.0.1:8877"
$logDir = "D:\robotscheduler\robot-scheduler\logs"

$cur = Invoke-RestMethod -Uri "$base/api/v1/maps/current" -TimeoutSec 10
if ($cur.data.map_name -ne "map1123HD") {
  Write-Error ("active map is {0}, expected map1123HD" -f $cur.data.map_name)
  exit 1
}
"active map: $($cur.data.map_name) $($cur.data.version)"

$map = Invoke-RestMethod -Uri "$base/api/v1/maps/current/detail" -TimeoutSec 10
$waypoints = @()
foreach ($floor in $map.data.floors) { $waypoints += $floor.waypoints }
$homes = @($waypoints | Where-Object { $_.type -eq "parking" })
"homes: $($homes.Count), launching: $Count"
$homes = $homes | Get-Random -Count $homes.Count

$batteries = @()
for ($i = 0; $i -lt $Count; $i++) { $batteries += (Get-Random -Minimum 80 -Maximum 95) }

function Start-Mock([string]$code, [string]$sn, [string]$name, [double]$x, [double]$y, [double]$yaw, [int]$battery, [int]$port) {
  $p = Start-Process java -ArgumentList @(
    "-Xmx256m", "-jar", $jar, "--config=$config", "--server.port=$port",
    "--robot.robot-code=$code", "--robot.serial-no=$sn", "--robot.robot-name=$name",
    "--motion.initial-x=$x", "--motion.initial-y=$y", "--motion.initial-yaw=$yaw",
    "--motion.home-x=$x", "--motion.home-y=$y", "--motion.home-yaw=$yaw",
    "--simulation.initial-battery-percent=$battery"
  ) -RedirectStandardOutput "$logDir\mock-$name.log" -RedirectStandardError "$logDir\mock-$name-err.log" -PassThru
  "started $name (sn=$sn) at ($x, $y) battery=$battery port=$port pid=$($p.Id)"
}

$port = 8095
for ($i = 0; $i -lt $Count; $i++) {
  $n = 101 + $i
  $wp = $homes[$i]
  $yaw = 0.0
  if ($wp.theta) { $yaw = [double]$wp.theta }
  Start-Mock "RB_SIM_$n" "SN_RB_SIM_$n" "RB_SIM_$n" ([double]$wp.x) ([double]$wp.y) $yaw ([int]$batteries[$i]) $port
  $port++
}

"waiting 35s for auto-register..."
Start-Sleep -Seconds 35

$resp = Invoke-WebRequest -Uri "https://sz-robot-admin.zioneer.com/robot-management-service/api/v1/robot-management/robots?page_num=1&page_size=100&keyword=RB_SIM_1" -UseBasicParsing
$json = [Text.Encoding]::UTF8.GetString($resp.RawContentStream.ToArray()) | ConvertFrom-Json
$newCodes = @($json.data.list | Where-Object { -not $_.group_no } | ForEach-Object { $_.robot_code })
"ungrouped codes: $($newCodes.Count)"
if ($newCodes.Count -gt 0) {
  & powershell -ExecutionPolicy Bypass -File "D:\robotscheduler\robot-scheduler\scripts\assign-group.ps1" $newCodes
}
"done. verify fleet: curl http://127.0.0.1:8877/api/v1/runtime/fleets/snapshot"
