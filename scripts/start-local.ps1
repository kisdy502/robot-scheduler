# 【本机 docker 备用启动脚本】2026-12-01 起默认连开发环境，日常启动用 start-dev.ps1；
# 换新电脑 / 本机 docker 就绪后切回本脚本（PG 127.0.0.1:55432 + Redis 127.0.0.1:6379）。
# 注意：此处账号为 scheduler/scheduler，与 application-idea.yml 的 robot_user/robot_password 不一致，切回时以实际库账号为准。
$env:SERVER_PORT = "8877"
$env:DB_HOST = "127.0.0.1"
$env:DB_PORT = "55432"
$env:DB_NAME = "scheduler_service"
$env:DB_USERNAME = "scheduler"
$env:DB_PASSWORD = "scheduler"
$env:REDIS_HOST = "127.0.0.1"
$env:REDIS_PORT = "6379"
$env:MAP_METADATA_PATH = "D:\robotscheduler\robot-scheduler\local-map\map_info.json"
# 返充阈值覆盖示例（默认 20）：$env:CHARGE_LOW_BATTERY = "101"
$proc = Start-Process -FilePath "java" -ArgumentList "-Dfile.encoding=UTF-8","-Dsun.stdout.encoding=UTF-8","-Dsun.stderr.encoding=UTF-8","-jar","D:\robotscheduler\robot-scheduler\robot-scheduler-boot\target\robot-scheduler-boot-0.1.0-SNAPSHOT.jar" -WorkingDirectory "D:\robotscheduler\robot-scheduler" -RedirectStandardOutput "D:\robotscheduler\robot-scheduler\logs\server.log" -RedirectStandardError "D:\robotscheduler\robot-scheduler\logs\server-err.log" -PassThru
"PID=$($proc.Id)"
