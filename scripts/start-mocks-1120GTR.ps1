# start-mocks-1120GTR: map1120GTR 32 台混合压测车队
#   - 30 台新 mock（RB_SIM_101..130）：随机出生在 30 个归巢点（H1..H30，parking）
#   - 2 台仿真机器人复用身份（同 SN 注册刷新，保持原 robot_code 与 t_robot_runtime 驻留）：
#       RB_20261113_00033 (SN jy-agv003-20261113-multicar)  出生在原驻留 W5
#       RB_20261112_00032 (SN jy-devlopment-202611051255-txss) 出生在原驻留 H22
#   - 电量：27 台 80-95 随机 + 3 台 15-19 低电（启动即触发充电链路）
#   - 端口 8095-8126；-Xmx256m（32 JVM 并存）
# 前置：调度(8877)已激活 map1120GTR；sim-robot-config.yml 已指向 map1120GTR
# ASCII only (PS 5.1 + no-BOM safe)
$jar = "D:\workspace\qc-robot\qcrobotmock_new\target\qcrobotmock-0.0.1-SNAPSHOT.jar"
$config = "D:\robotscheduler\robot-scheduler\scripts\sim-robot-config.yml"
$base = "http://127.0.0.1:8877"
$logDir = "D:\robotscheduler\robot-scheduler\logs"

# ---- 出生点：当前地图全部 parking 点（H1..H30）----
$map = Invoke-RestMethod -Uri "$base/api/v1/maps/current/detail" -TimeoutSec 10
$waypoints = @()
foreach ($floor in $map.data.floors) { $waypoints += $floor.waypoints }
$homes = @($waypoints | Where-Object { $_.type -eq "parking" })
"parking (home) points: $($homes.Count)"
if ($homes.Count -lt 30) { Write-Error "home points lt 30"; exit 1 }
$homes = $homes | Get-Random -Count $homes.Count   # 洗牌：随机归巢

# ---- 30 台新 mock 的电量：27 高 + 3 低（洗牌分配）----
$batteries = @()
for ($i = 0; $i -lt 27; $i++) { $batteries += (Get-Random -Minimum 80 -Maximum 95) }
$batteries += 15..19 | Get-Random -Count 3
$batteries = $batteries | Get-Random -Count $batteries.Count

function Start-Mock([string]$code, [string]$sn, [string]$name, [double]$x, [double]$y, [int]$battery, [int]$port) {
  $p = Start-Process java -ArgumentList @(
    "-Xmx256m", "-jar", $jar, "--config=$config", "--server.port=$port",
    "--robot.robot-code=$code", "--robot.serial-no=$sn", "--robot.robot-name=$name",
    "--motion.initial-x=$x", "--motion.initial-y=$y",
    "--motion.home-x=$x", "--motion.home-y=$y",
    "--simulation.initial-battery-percent=$battery"
  ) -RedirectStandardOutput "$logDir\mock-$name.log" -RedirectStandardError "$logDir\mock-$name-err.log" -PassThru
  "started $name (code=$code sn=$sn) at ($x, $y) battery=$battery port=$port pid=$($p.Id)"
}

# ---- 30 台新 mock：随机归巢点 ----
$port = 8095
for ($i = 0; $i -lt 30; $i++) {
  $n = 101 + $i
  $wp = $homes[$i]
  Start-Mock "RB_SIM_$n" "SN_RB_SIM_$n" "RB_SIM_$n" ([double]$wp.x) ([double]$wp.y) ([int]$batteries[$i]) $port
  $port++
}

# ---- 2 台仿真机器人：同 SN 复用身份，出生在原驻留点（占用恢复一致）----
Start-Mock "RB_SIM_031" "jy-agv003-20261113-multicar" "SIM-AGV003" 10.5942 19.5965 85 $port; $port++
Start-Mock "RB_SIM_032" "jy-devlopment-202611051255-txss" "SIM-TXSS" -6.6236 19.4282 85 $port

"waiting 35s for auto-register..."
Start-Sleep -Seconds 35

# ---- 发现未分组的新 RB_SIM_1xx 并分组（两台复用的已有分组）----
$resp = Invoke-WebRequest -Uri "http://127.0.0.1:18083/api/v1/robot-management/robots?page_num=1&page_size=100&keyword=RB_SIM_1" -UseBasicParsing
$json = [Text.Encoding]::UTF8.GetString($resp.RawContentStream.ToArray()) | ConvertFrom-Json
$newCodes = @($json.data.list | Where-Object { -not $_.group_no } | ForEach-Object { $_.robot_code })
"ungrouped new codes: $($newCodes.Count)"
if ($newCodes.Count -gt 0) {
  & powershell -ExecutionPolicy Bypass -File "D:\robotscheduler\robot-scheduler\scripts\assign-group.ps1" $newCodes
} else {
  "WARN: no ungrouped RB_SIM_1xx found; check register keyword search"
}
"done. verify: curl http://127.0.0.1:8877/api/v1/scheduler/fleets/status"
