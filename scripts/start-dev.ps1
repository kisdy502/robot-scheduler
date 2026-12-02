# 开发环境直跑启动脚本（2026-12-01 由本机 docker 切换）：PG / Redis / RMS 全部连开发环境
# 本机 docker 旧连接备用脚本：start-local.ps1
$env:SERVER_PORT = "8877"
$env:DB_HOST = "10.6.43.12"
$env:DB_PORT = "31543"
$env:DB_NAME = "scheduler_service"
$env:DB_USERNAME = "postgres"
$env:DB_PASSWORD = "postgres"
$env:REDIS_HOST = "10.6.43.16"
$env:REDIS_PORT = "6379"
$env:REDIS_PASSWORD = "redis_asrSrT"
$env:RMS_BASE_URL = "https://sz-robot-admin.zioneer.com/robot-management-service"
$env:MAP_METADATA_PATH = "D:\robotscheduler\robot-scheduler\local-map\map_info.json"
# 返充阈值覆盖示例（默认 20）：$env:CHARGE_LOW_BATTERY = "101"
$proc = Start-Process -FilePath "java" -ArgumentList "-Dfile.encoding=UTF-8","-Dsun.stdout.encoding=UTF-8","-Dsun.stderr.encoding=UTF-8","-jar","D:\robotscheduler\robot-scheduler\robot-scheduler-boot\target\robot-scheduler-boot-0.1.0-SNAPSHOT.jar" -WorkingDirectory "D:\robotscheduler\robot-scheduler" -RedirectStandardOutput "D:\robotscheduler\robot-scheduler\logs\server.log" -RedirectStandardError "D:\robotscheduler\robot-scheduler\logs\server-err.log" -PassThru
"PID=$($proc.Id)"
