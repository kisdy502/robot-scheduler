# 两台仿真机器人随机压测：轮流派发 移动/质检/充电 全业务流（抢占→goto-place→[start-activity]→释放）
# 用法：
#   powershell -File sim-stress.ps1                 # 父模式：自动发现在线机器人逐台拉起车道 + 汇总
#   powershell -File sim-stress.ps1 -LaneRobot RB_x # 车道模式（内部用）
# 停止：新建空文件 logs\sim-stress.stop
param(
    [string]$LaneRobot = "",
    # 父模式车道过滤（可选）：robot_name 前缀匹配。mock 改中文名后不要用 RB_SIM——
    # 留空 = 全部在线机器人参战（当前车队全 mock 无真机时用空）
    [string]$RobotNamePrefix = "",
    [int]$GapSeconds = 3,
    [int]$MaxRounds = 100000,
    [int]$LowBatteryPercent = 20,
    [int]$ResumeBatteryPercent = 50,
    [int]$MaxTotalTasks = 5000,
    [int]$MaxRunHours = 12,
    [int]$StatsIntervalMinutes = 30
)

$Scheduler = "http://127.0.0.1:8877"
# RMS 直连地址（start-activity / stop / 活动查询走这里）：开发环境网关部署
$Rms = "https://sz-robot-admin.zioneer.com/robot-management-service"
$QcTemplate = "LAD-28-A-not-lift"
# 充电模板：code "charge" 是上位机 RmsTemplateStore 内置兜底模板（内容不校验，全机通用）；
# 真机平台有正式充电模板 code 时替换（如 back-charge，需预置到上位机 data/rms-templates/）
$ChargeTemplate = "charge"
$StopFile = Join-Path $PSScriptRoot "..\logs\sim-stress.stop"
$ResultFile = Join-Path $PSScriptRoot "..\logs\sim-stress-results.jsonl"
$MoveTimeoutSec = 600
$ActionTimeoutSec = 600

# ---------------- 公共工具 ----------------
$script:seq = Get-Random -Maximum 900
function New-TaskFlowId {
    $script:seq = ($script:seq + 1) % 1000
    return [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() * 1000 + $script:seq
}
function New-BizTs { return (Get-Date -Format "yyyyMMddHHmmssfff") }
function ShouldStop { return (Test-Path $StopFile) }

function DetailOf($body, $raw) {
    if ($body -and $body.detail) { return "$($body.detail)" }
    if ($body -and $body.msg) { return "$($body.msg)" }
    return "$raw"
}
function MsgOf($body, $raw) {
    if ($body -and $body.msg) { return "$($body.msg)" }
    return "$raw"
}
function ThetaOf($wp) {
    if ($wp.theta) { return $wp.theta }
    return 0
}

function Get-Json([string]$Url) {
    try {
        $r = Invoke-WebRequest -Uri $Url -UseBasicParsing -TimeoutSec 10
        return ([Text.Encoding]::UTF8.GetString($r.RawContentStream.ToArray()) | ConvertFrom-Json)
    } catch { return $null }
}

function Post-Json([string]$Url, [string]$Json) {
    try {
        $r = Invoke-WebRequest -Uri $Url -Method Post -Body $Json `
            -ContentType "application/json; charset=utf-8" -UseBasicParsing -TimeoutSec 20
        $body = ([Text.Encoding]::UTF8.GetString($r.RawContentStream.ToArray()) | ConvertFrom-Json)
        return @{ ok = ($r.StatusCode -ge 200 -and $r.StatusCode -lt 300); status = $r.StatusCode; body = $body; raw = "" }
    } catch {
        $detail = $_.Exception.Message
        try {
            if ($_.Exception.Response) {
                $sr = New-Object IO.StreamReader($_.Exception.Response.GetResponseStream())
                $detail = $sr.ReadToEnd()
            }
        } catch { }
        return @{ ok = $false; status = 0; body = $null; raw = $detail }
    }
}

function Append-Result([string]$Robot, [string]$Type, [string]$TaskId, [string]$Result,
                       [string]$Stage, [string]$Reason, [long]$DurationMs) {
    $o = [ordered]@{
        ts = (Get-Date -Format "HH:mm:ss.fff"); robot = $Robot; type = $Type; task_id = $TaskId
        result = $Result; stage = $Stage; reason = $Reason; duration_ms = $DurationMs
    }
    Add-Content -Path $ResultFile -Value ($o | ConvertTo-Json -Compress) -Encoding UTF8
}

function Wait-MoveDone([string]$TaskId) {
    $deadline = (Get-Date).AddSeconds($MoveTimeoutSec)
    while ((Get-Date) -lt $deadline) {
        if (ShouldStop) { return @{ ok = $false; reason = "stopped" } }
        $j = Get-Json "$Scheduler/api/v1/scheduler/tasks/$TaskId/status"
        if ($j -and $j.data) {
            $st = $j.data.task_status
            if ($st -eq "completed") { return @{ ok = $true; reason = "" } }
            if ($st -eq "failed" -or $st -eq "canceled") {
                return @{ ok = $false; reason = ("move {0}: {1}" -f $st, $j.data.message) }
            }
        }
        Start-Sleep -Seconds 2
    }
    return @{ ok = $false; reason = "move timeout ${MoveTimeoutSec}s" }
}

# 客户端超时后强停任务并等终态（引擎可能仍在正常执行——超时≠任务死，直接释放会被 409 拒且占用成孤儿）
function Stop-And-WaitTerminal([string]$TaskId, [int]$GraceSec) {
    $null = Post-Json "$Scheduler/api/v1/scheduler/stop-task" ('{"task_id":"' + $TaskId + '","reason":"stress move timeout"}')
    $deadline = (Get-Date).AddSeconds($GraceSec)
    while ((Get-Date) -lt $deadline) {
        if (ShouldStop) { return }
        $j = Get-Json "$Scheduler/api/v1/scheduler/tasks/$TaskId/status"
        $st = $j.data.task_status
        if ($st -eq "completed" -or $st -eq "failed" -or $st -eq "canceled") { return }
        Start-Sleep -Seconds 3
    }
}

# 释放带退避重试：任务收尾有窄窗口，409 时重试而非放弃（放弃=占用孤儿=机器人死锁）。
# 注意：不做 ShouldStop 短路——停止时收尾轮次的释放是清理动作必须执行，否则占用成孤儿锁死机器人。
function Release-WithRetry([string]$Tf, [string]$Robot) {
    $body = ('{"taskflow_id":"' + $Tf + '","robot_code":"' + $Robot + '"}')
    for ($i = 1; $i -le 5; $i++) {
        $r = Post-Json "$Scheduler/api/v1/scheduler/release-robot" $body
        if ($r.ok) { return $true }
        Start-Sleep -Seconds (10 * $i)
    }
    return $false
}

function Wait-ActionDone([string]$Robot, [string]$BodyTaskId) {
    $deadline = (Get-Date).AddSeconds($ActionTimeoutSec)
    while ((Get-Date) -lt $deadline) {
        if (ShouldStop) { return @{ ok = $false; reason = "stopped" } }
        $j = Get-Json "$Scheduler/api/v1/observability/activities?task_id=$BodyTaskId&page_size=10"
        if ($j -and $j.data -and $j.data.list) {
            $found = @($j.data.list | Where-Object { $_.body_task_id -eq $BodyTaskId -and $_.robot_code -eq $Robot })
            if ($found.Count -gt 0) {
                $a = $found[0]
                if ($a.action_status -eq 3) { return @{ ok = $true; reason = "" } }
                return @{ ok = $false; reason = ("action_status={0}: {1}" -f $a.action_status, $a.failure_msg) }
            }
        }
        Start-Sleep -Seconds 2
    }
    return @{ ok = $false; reason = "action timeout ${ActionTimeoutSec}s" }
}

function Get-Waypoints([string]$Type) {
    $q = ""
    if ($Type) { $q = "?type=$Type" }
    $j = Get-Json "$Scheduler/api/v1/maps/current/waypoints$q"
    return @($j.data)
}

# 等机器人可派（充电中/停止确认中安静等待，不烧失败轮次；最多 15 分钟）
function Wait-RobotReady([string]$Robot) {
    $deadline = (Get-Date).AddMinutes(15)
    while ((Get-Date) -lt $deadline) {
        if (ShouldStop) { return $false }
        $j = Get-Json "$Scheduler/api/v1/runtime/fleets/snapshot"
        $r = @($j.data.robots | Where-Object { $_.robot_code -eq $Robot })
        if ($r.Count -gt 0 -and $r[0].dispatchable -eq $true) { return $true }
        Start-Sleep -Seconds 10
    }
    return $false
}

# 机器人快照（电量/mode/位置）；离线返回 null
function Get-RobotState([string]$Robot) {
    $j = Get-Json "$Scheduler/api/v1/runtime/fleets/snapshot"
    $r = @($j.data.robots | Where-Object { $_.robot_code -eq $Robot })
    if ($r.Count -eq 0) { return $null }
    return $r[0]
}

# 最近充电位（按机器人当前位置欧氏距离）
function Select-NearestCharger([object]$RobotState, [array]$Chargers) {
    $best = $null
    $bestD = [double]::MaxValue
    foreach ($c in $Chargers) {
        $dx = [double]$c.x - [double]$RobotState.pose.x
        $dy = [double]$c.y - [double]$RobotState.pose.y
        $d = [Math]::Sqrt($dx * $dx + $dy * $dy)
        if ($d -lt $bestD) { $bestD = $d; $best = $c }
    }
    return $best
}

function Select-NearestHome([object]$Wp, [array]$Homes) {
    $best = $null
    $bestD = [double]::MaxValue
    foreach ($h in $Homes) {
        $dx = [double]$h.x - [double]$Wp.x
        $dy = [double]$h.y - [double]$Wp.y
        $d = [Math]::Sqrt($dx * $dx + $dy * $dy)
        if ($d -lt $bestD) { $bestD = $d; $best = $h }
    }
    return $best
}

# 电量驱动回充：低电 → 移动到最近充电位 → 释放 → 等电量恢复 → RMS stop 取消充电 → 返回
function Ensure-Charged([string]$Robot, [array]$Chargers) {
    $state = Get-RobotState $Robot
    if ($null -eq $state -or $null -eq $state.battery) { return }
    if ([double]$state.battery -ge $LowBatteryPercent) { return }

    $bat = [double]$state.battery
    Write-Output ("[lane {0}] 低电回充: {1}% < {2}%，移动到最近充电位" -f $Robot, $bat, $LowBatteryPercent)
    $charger = Select-NearestCharger $state $Chargers
    if ($null -eq $charger) { Write-Output "[lane $Robot] 无充电位可用"; return }

    # 抢占 + 移动到充电位（纯移动，到位后显式启动充电）
    $tf = New-TaskFlowId
    $taskId = "$tf$(New-BizTs)"
    $ab = ('{"taskflow_id":' + $tf + ',"task_template_type_list":["charge"],"robot_code":"' + $Robot + '"}')
    $r = Post-Json "$Scheduler/api/v1/scheduler/assign-task" $ab
    if (-not $r.ok) { Write-Output ("[lane $Robot] 回充抢占失败: " + (DetailOf $r.body $r.raw)); return }
    $gb = ('{"taskflow_id":"' + $tf + '","task_id":"' + $taskId + '","robot_code":"' + $Robot + '","nav_target_point":"' + $charger.id + '"}')
    $r = Post-Json "$Scheduler/api/v1/scheduler/goto-place" $gb
    if ($r.ok) {
        $null = Wait-MoveDone $taskId
    }

    # 到位后启动充电（RMS start-activity，模板 code 用内置 "charge"——上位机 RmsTemplateStore 自带兜底模板，
    # 内容不校验，全机通用无需下发；真机平台模板另行预置时改 $ChargeTemplate）
    $batOnArrival = $bat
    $chargeStarted = $false
    if ($r.ok) {
        $desc = @{
            rmf_task_id = "stress.$taskId"; task_template_type = "charge"
            task_template_code = $ChargeTemplate; end_point = "$($charger.id)"
            destination = @{ x = [double]$charger.x; y = [double]$charger.y; yaw = [double](ThetaOf $charger) }
            task_id = $taskId; taskflow_id = "$tf"; nav_target_point = "$($charger.id)"
        }
        $payload = @{ activity = $ChargeTemplate; description = $desc; label = "$tf|$ChargeTemplate"; cmd_id = 1 }
        $r2 = Post-Json "$Rms/api/v1/robot-management/rmf/robots/$Robot/start-activity" ($payload | ConvertTo-Json -Depth 6)
        if ($r2.ok -and $r2.body -and $r2.body.status -eq 0) {
            $chargeStarted = $true
            Write-Output ("[lane {0}] 充电指令已受理（模板 {1}）" -f $Robot, $ChargeTemplate)
        } else {
            Write-Output ("[lane {0}] 充电指令被拒: {1}" -f $Robot, (MsgOf $r2.body $r2.raw))
        }
    }
    $null = Release-WithRetry $tf $Robot
    Append-Result $Robot "charge" $taskId "ok" "-" ("低电回充 {0}% -> {1} chargeStarted={2}" -f $bat, $charger.id, $chargeStarted) 0

    # 等充电确认（mode=charging 或电量回升，120s 内）；未确认则告警继续等电量（可能本体自充）
    if ($chargeStarted) {
        $deadline = (Get-Date).AddSeconds(120)
        while ((Get-Date) -lt $deadline -and -not (ShouldStop)) {
            Start-Sleep -Seconds 10
            $s = Get-RobotState $Robot
            if ($null -eq $s -or $null -eq $s.battery) { continue }
            if ($s.mode -eq "charging" -or [double]$s.battery -gt $batOnArrival) { break }
        }
    }

    # 等电量恢复到作业阈值（上限 2 小时）+ 充电保活监督：
    # RMS 充电任务是"启动即完成"语义（persistCharging=false，实测 1 秒报成功后充电被关），
    # 且可能有残留 CHARGING 会话拒绝新指令——电量停滞时清残会话并重发充电指令
    $chargeWaitDeadline = (Get-Date).AddHours(2)
    Write-Output ("[lane {0}] 充电中，等待电量 >= {1}%" -f $Robot, $ResumeBatteryPercent)
    $lastBat = $batOnArrival
    $stallCount = 0
    while (-not (ShouldStop) -and (Get-Date) -lt $chargeWaitDeadline) {
        Start-Sleep -Seconds 30
        $state = Get-RobotState $Robot
        if ($null -eq $state -or $null -eq $state.battery) { continue }
        $nowBat = [double]$state.battery
        if ($nowBat -ge $ResumeBatteryPercent) { break }
        if ($nowBat -le $lastBat + 0.05) { $stallCount++ } else { $stallCount = 0 }
        if ($stallCount -ge 2) {
            Write-Output ("[lane {0}] 充电停滞（{1}%），清残会话并重发充电指令" -f $Robot, $nowBat)
            $sb = ('{"running_cmd_id":"0","stop_cmd_id":"' + (Get-Random -Maximum 100000) + '"}')
            $null = Post-Json "$Rms/api/v1/robot-management/rmf/robots/$Robot/stop" $sb
            Start-Sleep -Seconds 5
            $tf2 = New-TaskFlowId
            $chgTaskId = "$tf2$(New-BizTs)"
            $desc2 = @{
                rmf_task_id = "stress.chg.$chgTaskId"; task_template_type = "charge"
                task_template_code = $ChargeTemplate; end_point = "$($charger.id)"
                destination = @{ x = [double]$charger.x; y = [double]$charger.y; yaw = [double](ThetaOf $charger) }
                task_id = $chgTaskId; taskflow_id = "$tf2"; nav_target_point = "$($charger.id)"
            }
            $payload2 = @{ activity = $ChargeTemplate; description = $desc2; label = "$tf2|$ChargeTemplate"; cmd_id = 2 }
            $r3 = Post-Json "$Rms/api/v1/robot-management/rmf/robots/$Robot/start-activity" ($payload2 | ConvertTo-Json -Depth 6)
            if (-not ($r3.ok -and $r3.body -and $r3.body.status -eq 0)) {
                Write-Output ("[lane {0}] 充电重发被拒: {1}" -f $Robot, (MsgOf $r3.body $r3.raw))
            }
            $stallCount = 0
        }
        $lastBat = $nowBat
    }
    if (ShouldStop) { return }

    # 取消充电：充电中机器人不可派发，先 RMS stop 让本体退出充电态，再等可派
    $state = Get-RobotState $Robot
    if ($state.mode -eq "charging") {
        Write-Output ("[lane {0}] 电量 {1}% >= {2}%，RMS stop 取消充电" -f $Robot, $state.battery, $ResumeBatteryPercent)
        $sb = ('{"running_cmd_id":"0","stop_cmd_id":"' + (Get-Random -Maximum 100000) + '"}')
        $null = Post-Json "$Rms/api/v1/robot-management/rmf/robots/$Robot/stop" $sb
        $deadline = (Get-Date).AddSeconds(60)
        while ((Get-Date) -lt $deadline -and -not (ShouldStop)) {
            Start-Sleep -Seconds 3
            $state = Get-RobotState $Robot
            if ($null -ne $state -and $state.mode -ne "charging") { break }
        }
    }
    Write-Output ("[lane {0}] 电量恢复 {1}%，继续作业" -f $Robot, (Get-RobotState $Robot).battery)
}

# ---------------- 车道模式 ----------------
function Run-Lane([string]$Robot) {
    Write-Output ("[lane] robot={0} start" -f $Robot)
    $wpAll = Get-Waypoints $null
    $wpWork = Get-Waypoints "workstation"
    $wpCharge = Get-Waypoints "charge"
    $wpHome = Get-Waypoints "parking"
    Write-Output ("[lane] waypoints: all={0} work={1} charge={2} home={3}" -f $wpAll.Count, $wpWork.Count, $wpCharge.Count, $wpHome.Count)

    for ($i = 1; $i -le $MaxRounds; $i++) {
        if (ShouldStop) { break }
        # 电量驱动：低电回充（到位自充 → ≥50% RMS stop 取消 → 恢复作业）
        Ensure-Charged $Robot $wpCharge
        if (ShouldStop) { break }
        if (-not (Wait-RobotReady $Robot)) { continue }
        # 作业类型：纯移动（交管模型对比压测不带 qc——start-activity 属业务动作链路，
        # 与交管容量无关且引入 RMS 网关时延噪声；qc 链路另行测试）
        $dice = Get-Random -Maximum 10
        # 5:5 混合质检/移动：质检链路带 RMS start-activity（作业动作占用 RMS 网关，贴合真实业务负载）；
        # 质检完成后 action 段二段移动让位（就近归巢）——作业完原地驻留会把作业点塞死（全场卡死根因）
        if ($dice -lt 5) { $type = "quality_inspection" } else { $type = "move" }
        $wp = $null
        # 移动目标排除充电位（占桩干扰回充链路）；排除其他机器人当前驻留位置附近（0.5m 内）的目标
        # （3 车 20 点小图上撞驻留目标概率 ~15%，快速失败会刷屏统计——那是目标
        # 选择失败不是交管失败；被驻留目标的交管行为由专职用例验证）
        $othersPos = @()
        try {
            $snap = Get-Json "$Scheduler/api/v1/runtime/fleets/snapshot"
            $othersPos = @($snap.data.robots | Where-Object { $_.robot_code -ne $Robot -and $_.pose } |
                ForEach-Object { @{ x = [double]$_.pose.x; y = [double]$_.pose.y } })
        } catch { }
        $candidates = @($wpAll | Where-Object { $_.type -ne "charge" } | Where-Object {
            $nearDwell = $false
            foreach ($p in $othersPos) {
                $dx = [double]$_.x - $p.x; $dy = [double]$_.y - $p.y
                if ([Math]::Sqrt($dx * $dx + $dy * $dy) -lt 0.5) { $nearDwell = $true; break }
            }
            -not $nearDwell
        })
        $wp = $candidates | Get-Random
        if ($null -eq $wp) { continue }

        $tf = New-TaskFlowId
        $taskId = "$tf$(New-BizTs)"
        $sw = [Diagnostics.Stopwatch]::StartNew()
        $stage = "assign"
        $failReason = ""
        $assigned = $false
        $skipAction = $false

        $assignBody = ('{"taskflow_id":' + $tf + ',"task_template_type_list":["quality_inspection"],"robot_code":"' + $Robot + '"}')
        $r = Post-Json "$Scheduler/api/v1/scheduler/assign-task" $assignBody
        if (-not $r.ok -and $r.raw -match 'unfinished') {
            # 409 = 机器人被内部充电任务/前一任务收尾短暂占用（"稍后再试"语义）：退避重试，
            # 不计失败轮次（内部任务间隙不应污染压测统计）
            $backoff = 0
            while (-not $r.ok -and $r.raw -match 'unfinished' -and $backoff -lt 5 -and -not (ShouldStop)) {
                Start-Sleep -Seconds (15 * (++$backoff))
                $r = Post-Json "$Scheduler/api/v1/scheduler/assign-task" $assignBody
            }
        }
        if (-not $r.ok) {
            $failReason = "assign HTTP " + $r.status + ": " + (DetailOf $r.body $r.raw)
        } else { $assigned = $true }

        if ($assigned -and $failReason -eq "") {
            $stage = "move"
            # 移动任务带 end_point（复合移动：到达目标让位后自动去就近归巢停靠，目标点不驻留）；
            # 质检任务不带——作业动作在目标点执行，完成后走二段移动让位（见 action 段）
            $endPointJson = ""
            if ($type -eq "move") {
                # $home 是 PS 只读自动变量（$HOME），赋值会静默失败导致取值恒空——必须用普通变量名
                $homeWp = Select-NearestHome $wp $wpHome
                if ($null -ne $homeWp) { $endPointJson = ',"parameters":{"end_point":"' + $homeWp.id + '"}' }
            }
            $gotoBody = ('{"taskflow_id":"' + $tf + '","task_id":"' + $taskId + '","robot_code":"' + $Robot + '","nav_target_point":"' + $wp.id + '"' + $endPointJson + '}')
            $r = Post-Json "$Scheduler/api/v1/scheduler/goto-place" $gotoBody
            if (-not $r.ok) {
                $failReason = "goto HTTP " + $r.status + ": " + (DetailOf $r.body $r.raw)
            } else {
                $m = Wait-MoveDone $taskId
                if (-not $m.ok) {
                    # 超时/失败都先等任务收尾：强停 + 等终态，保证释放能成功
                    Stop-And-WaitTerminal $taskId 90
                    $failReason = $m.reason
                }
            }
        }

            if ($assigned -and $failReason -eq "" -and $type -ne "move") {
                # 轮中电量检查点：到位后动作前——电量已跌破阈值则跳过动作直接回充（动作耗时 5-10 分钟，等不起）
                $midState = Get-RobotState $Robot
                if ($null -ne $midState -and $null -ne $midState.battery -and [double]$midState.battery -lt $LowBatteryPercent) {
                    $stage = "action"
                    $failReason = ""
                    $skipAction = $true
                    Write-Output ("[lane {0}] 低电跳过动作: {1}% < {2}%，直接释放回充" -f $Robot, $midState.battery, $LowBatteryPercent)
                }
                if (-not $skipAction) {
                $stage = "action"
            $activity = "quality_inspection"
            $template = $QcTemplate
            if ($type -eq "charge") { $activity = $ChargeTemplate; $template = $ChargeTemplate }
            $desc = @{
                rmf_task_id = "stress.$taskId"; task_template_type = $type
                task_template_code = $template; end_point = "$($wp.id)"
                destination = @{ x = [double]$wp.x; y = [double]$wp.y; yaw = [double](ThetaOf $wp) }
                task_id = $taskId; taskflow_id = "$tf"; nav_target_point = "$($wp.id)"
            }
            $payload = @{ activity = $activity; description = $desc; label = "$tf|$template"; cmd_id = 1 }
            $r = Post-Json "$Rms/api/v1/robot-management/rmf/robots/$Robot/start-activity" ($payload | ConvertTo-Json -Depth 6)
            if (-not $r.ok -or ($r.body -and $r.body.status -ne 0)) {
                $failReason = "start-activity: " + (MsgOf $r.body $r.raw)
            } else {
                $a = Wait-ActionDone $Robot $taskId
                if (-not $a.ok) { $failReason = $a.reason }
                # 模拟"作业完成离开作业点"（真实业务流 end_point 语义）：质检完 → 二段移动去就近归巢，
                # 释放作业点占用——否则 15 台做完一轮就把 9 个作业点塞死（全场卡死根因）
                if (-not $failReason) {
                    $homeWp = Select-NearestHome $wp $wpHome
                    if ($null -ne $homeWp) {
                        $tf2 = New-TaskFlowId
                        $taskId2 = "$tf2$(New-BizTs)"
                        $stage = "move2"
                        $gotoBody2 = ('{"taskflow_id":"' + $tf + '","task_id":"' + $taskId2 + '","robot_code":"' + $Robot + '","nav_target_point":"' + $homeWp.id + '"}')
                        $r2g = Post-Json "$Scheduler/api/v1/scheduler/goto-place" $gotoBody2
                        if (-not $r2g.ok) {
                            $failReason = "standby goto HTTP " + $r2g.status + ": " + (DetailOf $r2g.body $r2g.raw)
                        } else {
                            $m2 = Wait-MoveDone $taskId2
                            if (-not $m2.ok) {
                                Stop-And-WaitTerminal $taskId2 90
                                $failReason = "standby: " + $m2.reason
                            } else {
                                $taskId = $taskId2
                            }
                        }
                    }
                }
            }
                }
            }

        if ($assigned) {
            $stage = "release"
            $released = Release-WithRetry $tf $Robot
            if (-not $released -and $failReason -eq "") {
                $failReason = "release failed after retries"
            }
        }

        $sw.Stop()
        $ok = ($failReason -eq "")
        $resTxt = "fail"; $stageTxt = $stage; $reasonTxt = $failReason
        if ($skipAction) { $resTxt = "ok"; $stageTxt = "-"; $reasonTxt = "低电跳过动作（< $($LowBatteryPercent)%）" }
        elseif ($ok) { $resTxt = "ok"; $stageTxt = "-"; $reasonTxt = "-" }
        Append-Result $Robot $type $taskId $resTxt $stageTxt $reasonTxt $sw.ElapsedMilliseconds
        Write-Output ("[lane {0}] #{1} {2} {3} -> {4} {5}ms {6}" -f $Robot, $i, $type, $wp.id,
            $resTxt.ToUpper(), $sw.ElapsedMilliseconds, $reasonTxt)
        Start-Sleep -Seconds $GapSeconds
    }
    Write-Output ("[lane] robot={0} exit" -f $Robot)
}

# ---------------- 统计（父进程周期输出 + 终局汇总共用） ----------------
function Read-RoundRows() {
    $rows = @()
    $lines = @()
    try {
        $lines = Get-Content $ResultFile -Encoding UTF8 -ErrorAction Stop
    } catch {
        return $rows
    }
    foreach ($line in $lines) {
        if ($line.Trim()) { try { $rows += ($line | ConvertFrom-Json) } catch { } }
    }
    return $rows
}

function Write-Stats([string]$Tag) {
    $rows = Read-RoundRows
    $okRows = @($rows | Where-Object { $_.result -eq "ok" })
    $failRows = @($rows | Where-Object { $_.result -eq "fail" })
    $lines = @()
    $lines += "==== SIM STRESS [$Tag] $(Get-Date -Format 'HH:mm:ss') ===="
    $rate = 0
    if ($rows.Count) { $rate = $okRows.Count / $rows.Count }
    $lines += ("total: {0}  ok: {1}  fail: {2}  success rate: {3:P1}" -f $rows.Count, $okRows.Count, $failRows.Count, $rate)
    foreach ($g in ($rows | Group-Object type)) {
        $gok = @($g.Group | Where-Object { $_.result -eq "ok" }).Count
        $trate = 0
        if ($g.Count) { $trate = $gok / $g.Count }
        $lines += ("  {0}: total={1} ok={2} rate={3:P0}" -f $g.Name, $g.Count, $gok, $trate)
    }
    if ($failRows.Count) {
        $lines += "---- failure breakdown ----"
        $failRows | Group-Object reason | Sort-Object Count -Descending | Select-Object -First 8 | ForEach-Object {
            $lines += ("  [{0}] x{1}" -f $_.Name, $_.Count)
        }
    }
    if ($okRows.Count) {
        $avg = ($okRows | Measure-Object duration_ms -Average).Average
        $lines += ("avg ok duration: {0:N0} ms" -f $avg)
    }
    $text = $lines -join "`n"
    Write-Output $text
    Add-Content -Path (Join-Path $PSScriptRoot "..\logs\sim-stress-stats.log") -Value $text -Encoding UTF8
}

# ---------------- 父模式 ----------------
function Run-Parent {
    if (Test-Path $StopFile) { Remove-Item $StopFile -Force }
    New-Item -ItemType Directory -Path (Split-Path $ResultFile) -Force | Out-Null
    "" | Out-File $ResultFile -Encoding UTF8
    $j = Get-Json "$Scheduler/api/v1/runtime/fleets/snapshot"
    $onlineRobots = @($j.data.robots | Where-Object { $_.online_status -eq "online" })
    if ($RobotNamePrefix -ne "") {
        $onlineRobots = @($onlineRobots | Where-Object { $_.robot_name -like "$RobotNamePrefix*" })
    }
    # 地图不一致的机器人永不可派（异常样本留在车队观测，不建车道空转烧 15 分钟就绪超时）
    $mismatched = @($onlineRobots | Where-Object { $_.dispatch_blocked_reason -like "地图不一致*" } |
        Select-Object -ExpandProperty robot_code)
    if ($mismatched.Count -gt 0) { Write-Output ("[stress] map-mismatched (no lane): " + ($mismatched -join ", ")) }
    $online = @($onlineRobots | Where-Object { $_.dispatch_blocked_reason -notlike "地图不一致*" } |
        Select-Object -ExpandProperty robot_code)
    if ($online.Count -eq 0) { Write-Output "no online robot, exit"; return }
    if ($RobotNamePrefix -ne "") { Write-Output ("[stress] lane filter: robot_name like {0}* (real robots excluded)" -f $RobotNamePrefix) }
    Write-Output ("[stress] online robots: " + ($online -join ", "))
    $procs = @()
    foreach ($code in $online) {
        $procs += Start-Process powershell -PassThru -WindowStyle Minimized -ArgumentList @(
            "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", $PSCommandPath, "-LaneRobot", $code)
    }
    Write-Output ("[stress] lanes started: {0}; stop: {1} tasks / {2}h / stop file" -f $procs.Count, $MaxTotalTasks, $MaxRunHours)
    $startTime = Get-Date
    $lastStats = Get-Date
    # 监控循环：5000 任务 / 12 小时 / stop 文件 → 自动停；每 30 分钟统计落盘。
    # 循环体全部 try/catch：单次读文件异常（并发写锁等）绝不能中断监控，否则停止条件永久失效（实测两天卡死事故）
    while (@($procs | Where-Object { -not $_.HasExited }).Count -gt 0) {
        try {
            Start-Sleep -Seconds 60
            $elapsedHours = ((Get-Date) - $startTime).TotalHours
            $rows = @(Read-RoundRows)
            if ($elapsedHours -ge $MaxRunHours -or $rows.Count -ge $MaxTotalTasks) {
                Write-Output ("[stress] limit reached (hours={0:N1} tasks={1}), stopping" -f $elapsedHours, $rows.Count)
                New-Item -ItemType File -Path $StopFile -Force | Out-Null
            }
            if (((Get-Date) - $lastStats).TotalMinutes -ge $StatsIntervalMinutes) {
                $lastStats = Get-Date
                Write-Stats "PERIODIC"
            }
        } catch {
            Write-Output ("[stress] monitor cycle error (ignored): " + $_.Exception.Message)
        }
    }
    foreach ($p in $procs) { Wait-Process -Id $p.Id -ErrorAction SilentlyContinue }
    Start-Sleep -Seconds 2
    Write-Stats "FINAL"
    Write-Output ("detail log: {0}" -f $ResultFile)
}

if ($LaneRobot -ne "") { Run-Lane $LaneRobot } else { Run-Parent }
