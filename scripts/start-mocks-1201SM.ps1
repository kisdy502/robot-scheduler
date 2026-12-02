# start-mocks-1201SM: 3 车定向交管测试（map1201SM 小图，2 mock + 历飞雨仿真）
#   - mock A (RB_SIM_201/H1 东侧) + mock B (RB_SIM_202/H2 中南)；历飞雨仿真由用户侧管理（应出生 H3 西侧）
#   - 电量全高（充电链路排除：内部充电任务会占用车队干扰交管观测）
#   - 端口 8095-8096
# 前置：调度(8877)已激活 map1201SM；sim-robot-config-1201SM.yml 指向开发 zenoh (qc-robot namespace)
# ASCII only (PS 5.1 + no-BOM safe)
$jar = "D:\workspace\qc-robot\qcrobotmock_new\target\qcrobotmock-0.0.1-SNAPSHOT.jar"
$config = "D:\robotscheduler\robot-scheduler\scripts\sim-robot-config-1201SM.yml"
$base = "http://127.0.0.1:8877"
$logDir = "D:\robotscheduler\robot-scheduler\logs"

# ---- guard: active map must be map1201SM ----
$cur = Invoke-RestMethod -Uri "$base/api/v1/maps/current" -TimeoutSec 10
if ($cur.data.map_name -ne "map1201SM") {
  Write-Error ("active map is {0}, expected map1201SM" -f $cur.data.map_name)
  exit 1
}
"active map: $($cur.data.map_name) $($cur.data.version)"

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

# ---- 2 mocks: H1 east / H2 south-center (H3 west belongs to the simulation robot) ----
Start-Mock "RB_SIM_201" "SN_RB_SIM_201" "RB_SIM_201" 11.3 1.36 0.0 90 8095
Start-Mock "RB_SIM_202" "SN_RB_SIM_202" "RB_SIM_202" 4.76 -4.34 0.0 90 8096

"waiting 35s for auto-register..."
Start-Sleep -Seconds 35

# ---- safety net: assign group if ungrouped (dev RMS new registrations) ----
$resp = Invoke-WebRequest -Uri "https://sz-robot-admin.zioneer.com/robot-management-service/api/v1/robot-management/robots?page_num=1&page_size=100&keyword=RB_SIM_2" -UseBasicParsing
$json = [Text.Encoding]::UTF8.GetString($resp.RawContentStream.ToArray()) | ConvertFrom-Json
$newCodes = @($json.data.list | Where-Object { -not $_.group_no } | ForEach-Object { $_.robot_code })
"ungrouped codes: $($newCodes.Count)"
foreach ($code in $newCodes) {
  & powershell -ExecutionPolicy Bypass -Command `
    "\$r = Invoke-RestMethod -Uri 'https://sz-robot-admin.zioneer.com/robot-management-service/api/v1/robot-management/robots?keyword=$code&page_num=1&page_size=10' -UseBasicParsing; \$robot = \$r.data.list | Where-Object { \$_.robot_code -eq '$code' }; if (\$robot) { \$detail = (Invoke-RestMethod -Uri ('https://sz-robot-admin.zioneer.com/robot-management-service/api/v1/robot-management/robots/' + \$robot.id) -UseBasicParsing).data; \$body = @{ robot_name=\$detail.robot_name; robot_sn=\$detail.robot_sn; ip=\$detail.ip; model=\$detail.model; firmware_version=\$detail.firmware_version; robot_type=\$detail.robot_type; robot_type_no=\$detail.robot_type_no; group_no='RG_20260407_00001'; status=\$detail.status } | ConvertTo-Json; Invoke-RestMethod -Method Put -Uri ('https://sz-robot-admin.zioneer.com/robot-management-service/api/v1/robot-management/robots/' + \$robot.id) -ContentType 'application/json' -Body \$body | Out-Null; \"grouped $code\" }"
}
"done. verify: curl http://127.0.0.1:8877/api/v1/runtime/fleets/snapshot"
