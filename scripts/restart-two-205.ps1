# restart stuck mocks RB_SIM_110/113 via original ports (ASCII only, must run detached via schtasks)
Start-Process "C:\mock-fleet\jdk-21\bin\javaw.exe" -ArgumentList @(
  "-Xmx256m", "-jar", "C:\mock-fleet\qcrobotmock-0.0.1-SNAPSHOT.jar",
  "--config=C:\mock-fleet\sim-robot-config-205.yml", "--server.port=8104",
  "--robot.robot-code=RB_SIM_110", "--robot.serial-no=SN_RB_SIM_110", "--robot.robot-name=RB_SIM_110",
  "--motion.initial-x=18.7829", "--motion.initial-y=26.9419",
  "--motion.home-x=18.7829", "--motion.home-y=26.9419",
  "--simulation.initial-battery-percent=88"
) -RedirectStandardOutput "C:\mock-fleet\logs\mock-RB_SIM_110.log" -RedirectStandardError "C:\mock-fleet\logs\mock-RB_SIM_110-err.log"
Start-Process "C:\mock-fleet\jdk-21\bin\javaw.exe" -ArgumentList @(
  "-Xmx256m", "-jar", "C:\mock-fleet\qcrobotmock-0.0.1-SNAPSHOT.jar",
  "--config=C:\mock-fleet\sim-robot-config-205.yml", "--server.port=8107",
  "--robot.robot-code=RB_SIM_113", "--robot.serial-no=SN_RB_SIM_113", "--robot.robot-name=RB_SIM_113",
  "--motion.initial-x=6.2869", "--motion.initial-y=22.8107",
  "--motion.home-x=6.2869", "--motion.home-y=22.8107",
  "--simulation.initial-battery-percent=88"
) -RedirectStandardOutput "C:\mock-fleet\logs\mock-RB_SIM_113.log" -RedirectStandardError "C:\mock-fleet\logs\mock-RB_SIM_113-err.log"
"restart-two done"
