# 【本机 docker 备用启动脚本】日常启动用 start-dev.ps1；换新电脑 / 本机 docker 就绪后切回本脚本。
# 切回前把仓库根 .env 的 DB_*/REDIS_* 改成本机栈值（模板见 .env.example 尾部注释），本文件不放任何真实值。
$proc = Start-Process -FilePath "java" -ArgumentList "-Dfile.encoding=UTF-8","-Dsun.stdout.encoding=UTF-8","-Dsun.stderr.encoding=UTF-8","-jar","D:\robotscheduler\robot-scheduler\robot-scheduler-boot\target\robot-scheduler-boot-0.1.0-SNAPSHOT.jar" -WorkingDirectory "D:\robotscheduler\robot-scheduler" -RedirectStandardOutput "D:\robotscheduler\robot-scheduler\logs\server.log" -RedirectStandardError "D:\robotscheduler\robot-scheduler\logs\server-err.log" -PassThru
"PID=$($proc.Id)"
