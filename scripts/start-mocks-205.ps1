# start-mocks-205: launch 32 mocks on host 205 (map1120GTR fleet, same SN identity)
# ASCII ONLY comments (PS 5.1 + no-BOM: non-ASCII comment bytes can swallow newlines when
# misread as GBK and break the parser - do not add Chinese comments to this file)
# - zenoh/RMS/scheduler endpoints point to work PC 10.6.34.53 (sim-robot-config-205.yml)
# - javaw full path: 205 has no system Java, JDK shipped at C:\mock-fleet\jdk-21
# - launched via schtasks so processes survive ssh session exit
$jar = "C:\mock-fleet\qcrobotmock-0.0.1-SNAPSHOT.jar"
$config = "C:\mock-fleet\sim-robot-config-205.yml"
$logDir = "C:\mock-fleet\logs"
$base = "http://10.6.34.53:8091"
New-Item -ItemType Directory -Force -Path $logDir | Out-Null

$map = Invoke-RestMethod -Uri "$base/api/v1/maps/current/detail" -TimeoutSec 10
$waypoints = @()
foreach ($floor in $map.data.floors) { $waypoints += $floor.waypoints }
$homes = @($waypoints | Where-Object { $_.type -eq "parking" })
"parking points: $($homes.Count)"
if ($homes.Count -lt 30) { Write-Error "home points lt 30"; exit 1 }
$homes = $homes | Get-Random -Count $homes.Count

$batteries = @()
for ($i = 0; $i -lt 27; $i++) { $batteries += (Get-Random -Minimum 80 -Maximum 95) }
$batteries += 15..19 | Get-Random -Count 3
$batteries = $batteries | Get-Random -Count $batteries.Count

function Start-Mock([string]$code, [string]$sn, [string]$name, [double]$x, [double]$y, [int]$battery, [int]$port) {
  $p = Start-Process "C:\mock-fleet\jdk-21\bin\javaw.exe" -ArgumentList @(
    "-Xmx256m", "-jar", $jar, "--config=$config", "--server.port=$port",
    "--robot.robot-code=$code", "--robot.serial-no=$sn", "--robot.robot-name=$name",
    "--motion.initial-x=$x", "--motion.initial-y=$y",
    "--motion.home-x=$x", "--motion.home-y=$y",
    "--simulation.initial-battery-percent=$battery"
  ) -RedirectStandardOutput "$logDir\mock-$name.log" -RedirectStandardError "$logDir\mock-$name-err.log" -PassThru
  "started $name at ($x, $y) battery=$battery port=$port pid=$($p.Id)"
}

$port = 8095
for ($i = 0; $i -lt 30; $i++) {
  $n = 101 + $i
  $wp = $homes[$i]
  Start-Mock "RB_SIM_$n" "SN_RB_SIM_$n" "RB_SIM_$n" ([double]$wp.x) ([double]$wp.y) ([int]$batteries[$i]) $port
  $port++
}
Start-Mock "RB_SIM_031" "jy-agv003-20261113-multicar" "SIM-AGV003" 10.5942 19.5965 85 $port; $port++
Start-Mock "RB_SIM_032" "jy-devlopment-202611051255-txss" "SIM-TXSS" -6.6236 19.4282 85 $port
"all started; verify fleet at $base/api/v1/runtime/fleets/snapshot after ~40s"
