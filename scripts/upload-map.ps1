# 地图包上传脚本：解包 zip → 自动识别三件套 → multipart 上传到调度并激活
# 用法：
#   powershell -ExecutionPolicy Bypass -File upload-map.ps1 -ZipPath C:\Users\think\Downloads\map1111SK.zip
#   可选 -Scheduler http://127.0.0.1:8091
# 包内识别规则：
#   元数据 = 含 "mapInfo" 字段的 .json（必需要有，否则报错）
#   图片   = 优先 .png，其次 .pgm（可选；仅前端背景图用）
#   yaml   = .yaml/.yml，排除 .lxmap（可选；仅前端摆正背景图用）
#   其余文件（如 native/lightning.zip 机器人侧包）忽略
param(
    [Parameter(Mandatory = $true)]
    [string]$ZipPath,
    [string]$Scheduler = "http://127.0.0.1:8091"
)

$ErrorActionPreference = "Stop"
if (-not (Test-Path -LiteralPath $ZipPath)) { throw "zip 不存在: $ZipPath" }

# 1. 解包到临时目录（ASCII 路径，避免 curl @路径 中文问题）
$tmp = Join-Path $env:TEMP ("map-upload-" + (Get-Date -Format "yyyyMMddHHmmss"))
Expand-Archive -LiteralPath $ZipPath -DestinationPath $tmp
$files = Get-ChildItem $tmp -Recurse -File

# 2. 识别三件套
$metadata = $files | Where-Object {
    $_.Extension -eq ".json" -and (Select-String -Path $_.FullName -Pattern '"mapInfo"' -Quiet)
} | Select-Object -First 1
if (-not $metadata) {
    throw "包内未找到地图元数据 json（需含 mapInfo 字段），请确认 zip 是地图编辑器导出的地图包"
}
$image = $files | Where-Object {
    ($_.Extension -eq ".png" -or $_.Extension -eq ".pgm") -and $_.Name -notmatch "lxmap"
} | Sort-Object { if ($_.Extension -eq ".png") { 0 } else { 1 } } | Select-Object -First 1
$yaml = $files | Where-Object {
    ($_.Extension -eq ".yaml" -or $_.Extension -eq ".yml") -and $_.Name -notmatch "lxmap"
} | Select-Object -First 1

Write-Output "元数据: $($metadata.Name)"
Write-Output ("图片  : " + $(if ($image) { $image.Name } else { "（无，跳过）" }))
Write-Output ("YAML  : " + $(if ($yaml) { $yaml.Name } else { "（无，跳过）" }))

# 3. 连通性预检（调度未启动/端口不对时给出明确提示，而不是 curl 静默失败）
try {
    $null = Invoke-RestMethod -Uri "$Scheduler/api/v1/maps/current" -TimeoutSec 5
} catch {
    throw "调度不可达: $Scheduler（$($_.Exception.Message)）；请确认服务已启动且端口正确（默认 8091，可用 -Scheduler 覆盖）"
}

# 4. 上传并激活（curl.exe 原生 multipart，避免 PS5.1 Invoke-RestMethod 多部件坑）
$curlArgs = @("-s", "-S", "-X", "POST", "$Scheduler/api/v1/maps/upload",
    "-F", "metadata=@$($metadata.FullName);type=application/json")
if ($image) { $curlArgs += @("-F", "pgm=@$($image.FullName)") }
if ($yaml)  { $curlArgs += @("-F", "yaml=@$($yaml.FullName)") }
Write-Output "上传中: $Scheduler/api/v1/maps/upload"
& curl.exe @curlArgs
Write-Output ""

# 5. 验证当前激活地图
Write-Output "当前激活地图:"
& curl.exe -s -S "$Scheduler/api/v1/maps/current"
Write-Output ""

Remove-Item $tmp -Recurse -Force -ErrorAction SilentlyContinue
