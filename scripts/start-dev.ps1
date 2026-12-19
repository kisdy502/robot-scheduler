# 开发环境直跑启动脚本：连接地址/账号密码全部来自仓库根 .env（spring.config.import 自动加载）
# 本文件不放任何真实值；换环境只改 .env。本机 docker 备用脚本：start-local.ps1
$proc = Start-Process -FilePath "java" -ArgumentList "-Dfile.encoding=UTF-8","-Dsun.stdout.encoding=UTF-8","-Dsun.stderr.encoding=UTF-8","-jar","D:\robotscheduler\robot-scheduler\robot-scheduler-boot\target\robot-scheduler-boot-0.1.0-SNAPSHOT.jar" -WorkingDirectory "D:\robotscheduler\robot-scheduler" -RedirectStandardOutput "D:\robotscheduler\robot-scheduler\logs\server.log" -RedirectStandardError "D:\robotscheduler\robot-scheduler\logs\server-err.log" -PassThru
"PID=$($proc.Id)"
