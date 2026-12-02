# start-mocks-1123HD: map1123HD 29-car multi-robot scheduling fleet
#   - 29 mocks (RB_SIM_101..129, SN reuse: same SN re-register refreshes existing
#     RMS identities RB_20261120_00034..62, already grouped in RG_20260407_00001)
#   - born at all 29 parking points (H1..H29, shuffled)
#   - battery: 26 random 80-95 + 3 low 15-19 (charge-chain trigger)
#   - ports 8095-8123; -Xmx256m (29 JVMs coexist)
# Prereq: scheduler(8877) has map1123HD ACTIVE (sim-robot-config-1123HD.yml reports it)
# ASCII only (PS 5.1 + no-BOM safe)
$jar = "D:\workspace\qc-robot\qcrobotmock_new\target\qcrobotmock-0.0.1-SNAPSHOT.jar"
$config = "D:\robotscheduler\robot-scheduler\scripts\sim-robot-config-1123HD.yml"
$base = "http://127.0.0.1:8877"
$logDir = "D:\robotscheduler\robot-scheduler\logs"

# ---- guard: active map must be map1123HD (mocks report it as SLAM map code) ----
$cur = Invoke-RestMethod -Uri "$base/api/v1/maps/current" -TimeoutSec 10
if ($cur.data.map_name -ne "map1123HD") {
  Write-Error ("active map is {0}, expected map1123HD; upload map1123HD.zip first (upload = activate)" -f $cur.data.map_name)
  exit 1
}
"active map: $($cur.data.map_name) $($cur.data.version)"

# ---- birth points: all parking points of the active map ----
$map = Invoke-RestMethod -Uri "$base/api/v1/maps/current/detail" -TimeoutSec 10
$waypoints = @()
foreach ($floor in $map.data.floors) { $waypoints += $floor.waypoints }
$homes = @($waypoints | Where-Object { $_.type -eq "parking" })
"parking (home) points: $($homes.Count)"
if ($homes.Count -lt 29) { Write-Error "parking points lt 29"; exit 1 }
$homes = $homes | Get-Random -Count $homes.Count   # shuffle

# ---- 29 mocks: all high battery (charge chain excluded from traffic A/B test:
#      low-battery auto-charge supervisor retries every 30s and its charge tasks
#      intermittently hold the robot -> assign 409 storms pollute stress stats;
#      charge-chain testing is a separate scenario, not mixed into traffic model comparison) ----
$batteries = @()
for ($i = 0; $i -lt 29; $i++) { $batteries += (Get-Random -Minimum 80 -Maximum 95) }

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

# ---- SN reuse: RB_SIM_101..129 -> refresh existing grouped RMS identities ----
$port = 8095
for ($i = 0; $i -lt 29; $i++) {
  $n = 101 + $i
  $wp = $homes[$i]
  $yaw = 0.0
  if ($wp.theta) { $yaw = [double]$wp.theta }
  Start-Mock "RB_SIM_$n" "SN_RB_SIM_$n" "RB_SIM_$n" ([double]$wp.x) ([double]$wp.y) $yaw ([int]$batteries[$i]) $port
  $port++
}

"waiting 35s for auto-register..."
Start-Sleep -Seconds 35

# ---- safety net: assign group to any ungrouped RB_SIM_1xx (should be none: SN reuse) ----
$resp = Invoke-WebRequest -Uri "http://127.0.0.1:18083/api/v1/robot-management/robots?page_num=1&page_size=100&keyword=RB_SIM_1" -UseBasicParsing
$json = [Text.Encoding]::UTF8.GetString($resp.RawContentStream.ToArray()) | ConvertFrom-Json
$newCodes = @($json.data.list | Where-Object { -not $_.group_no } | ForEach-Object { $_.robot_code })
"ungrouped codes: $($newCodes.Count)"
if ($newCodes.Count -gt 0) {
  & powershell -ExecutionPolicy Bypass -File "D:\robotscheduler\robot-scheduler\scripts\assign-group.ps1" $newCodes
}
"done. verify fleet: curl http://127.0.0.1:8877/api/v1/scheduler/fleets/status"
