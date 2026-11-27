# 地图包上传脚本：zip 整包直传到调度 /api/v1/maps/upload-package（服务端解包识别三件套并激活）
# 用法：
#   powershell -ExecutionPolicy Bypass -File upload-map.ps1 -ZipPath C:\Users\think\Downloads\map1111SK.zip
#   可选 -Scheduler http://127.0.0.1:8877
# 包内识别规则（后端实现，前端/脚本零重复）：
#   元数据 = 含 "mapInfo" 字段的 .json（必需要有，否则 400）
#   图片   = 优先 .png，其次 .pgm（可选；仅前端背景图用）
#   yaml   = .yaml/.yml，排除 .lxmap（可选；仅前端摆正背景图用）
#   其余文件（如 native/lightning.zip 机器人侧包）忽略
param(
    [Parameter(Mandatory = $true)]
    [string]$ZipPath,
    [string]$Scheduler = "http://127.0.0.1:8877"
)

$ErrorActionPreference = "Stop"
if (-not (Test-Path -LiteralPath $ZipPath)) { throw "zip 不存在: $ZipPath" }

# 1. 连通性预检（调度未启动/端口不对时给出明确提示，而不是 curl 静默失败）
try {
    $null = Invoke-RestMethod -Uri "$Scheduler/api/v1/maps/current" -TimeoutSec 5
} catch {
    throw "调度不可达: $Scheduler（$($_.Exception.Message)）；请确认服务已启动且端口正确（默认 8877，可用 -Scheduler 覆盖）"
}

# 2. 整包直传（ASCII 路径避免 curl @路径 中文问题）
$zipItem = Get-Item -LiteralPath $ZipPath
Write-Output "地图包  : $($zipItem.Name)（$([math]::Round($zipItem.Length / 1MB, 1)) MB）"
Write-Output "上传中  : $Scheduler/api/v1/maps/upload-package"
& curl.exe -s -S -X POST "$Scheduler/api/v1/maps/upload-package" -F "package=@$($zipItem.FullName)"
Write-Output ""

# 3. 验证当前激活地图
Write-Output "当前激活地图:"
& curl.exe -s -S "$Scheduler/api/v1/maps/current"
Write-Output ""
