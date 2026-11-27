# rename-xianxia: 32 台车队机器人批量改名（凡人修仙传群像，随机分配）
# 走 RMS PUT 重命名（权威路径：注册刷新只在 名字为空/等于code 时才覆盖，PUT 后不会被盖回）
# 用法: powershell -File rename-xianxia.ps1   （对当前分组内全部机器人随机分配名字）
$BaseUrl = "http://127.0.0.1:18083"
$Group = "RG_20260407_00001"

# 凡人修仙传群像（32 位在编）
$names = @(
  "韩立","墨大夫","合欢老魔","玄骨魔祖","极阴祖师","天星双圣","历飞雨",
  "南宫婉","银月","紫灵仙子","曲魂","元瑶","董萱儿","陈巧倩",
  "墨彩环","张铁","雷万鹤","李化元","钟卫娘","文思月",
  "王婵","青易居士","天机真人","火龙童子","金光上人","南陇候","天澜圣女","向之礼","魏无涯",
  "慕沛灵","杏大人","岳兆丹"
)

function Get-RmsJson([string]$Uri) {
  $resp = Invoke-WebRequest -Uri $Uri -UseBasicParsing
  [Text.Encoding]::UTF8.GetString($resp.RawContentStream.ToArray()) | ConvertFrom-Json
}

# 取分组内机器人（分页拉全）
$all = @()
for ($p = 1; $p -le 5; $p++) {
  $list = Get-RmsJson "$BaseUrl/api/v1/robot-management/robots?page_num=$p&page_size=100"
  $all += @($list.data.list)
  if ($all.Count -ge $list.data.total) { break }
}
# 只改当前车队（RB_SIM_1xx + SIM-xxx 命名的 32 台）；历史僵尸机器人保留原名
$targets = @($all | Where-Object { $_.group_no -eq $Group -and $_.robot_name -match '^(RB_SIM_1|SIM-)' })
"fleet size: $($targets.Count)"
if ($targets.Count -eq 0 -or $targets.Count -gt $names.Count) { Write-Error "unexpected fleet size"; exit 1 }

# 随机分配
$shuffled = $names | Get-Random -Count $names.Count
$i = 0
foreach ($robot in $targets) {
  $name = $shuffled[$i]; $i++
  $detail = (Get-RmsJson "$BaseUrl/api/v1/robot-management/robots/$($robot.id)").data
  $json = @{
    robot_name       = $name
    robot_sn         = $detail.robot_sn
    ip               = $detail.ip
    model            = $detail.model
    firmware_version = $detail.firmware_version
    robot_type       = $detail.robot_type
    robot_type_no    = $detail.robot_type_no
    group_no         = $detail.group_no
    status           = $detail.status
  } | ConvertTo-Json
  $tmp = Join-Path $env:TEMP "rename-$($robot.robot_code).json"
  [IO.File]::WriteAllText($tmp, $json, (New-Object Text.UTF8Encoding($false)))
  $raw = & "$env:SystemRoot\System32\curl.exe" -s -X PUT `
    "$BaseUrl/api/v1/robot-management/robots/$($robot.id)" `
    -H "Content-Type: application/json" --data-binary "@$tmp"
  Remove-Item $tmp -ErrorAction SilentlyContinue
  $resp = $raw | ConvertFrom-Json
  if ($resp.status -ne 0) { "FAIL $($robot.robot_code) -> $name : $($resp.msg)" }
  else { "OK   $($robot.robot_code) -> $name" }
}
