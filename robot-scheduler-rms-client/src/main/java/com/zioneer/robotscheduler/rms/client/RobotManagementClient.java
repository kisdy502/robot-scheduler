package com.zioneer.robotscheduler.rms.client;

import com.zioneer.robotscheduler.core.fleet.ActivityCommand;
import com.zioneer.robotscheduler.core.fleet.NavigateCommand;
import com.zioneer.robotscheduler.core.fleet.StopCommand;
import com.zioneer.robotscheduler.core.fleet.TaskControlCommand;
import com.zioneer.robotscheduler.rms.client.model.RmsCommandResult;
import com.zioneer.robotscheduler.rms.client.model.RmsInventoryRobot;
import com.zioneer.robotscheduler.rms.client.model.RmsRobotStatus;

import java.util.List;
import java.util.Map;

/**
 * RMS (robot-management-service) 客户端端口（8 端点契约，对齐原 fleet adapter 的 RobotAPI 报文体）。
 *
 * <p>命令参数复用 core 的领域命令 bean：接口签名稳定，字段演进只改 bean。</p>
 */
public interface RobotManagementClient {

    List<RmsInventoryRobot> fetchInventory(String fleetName);

    /**
     * 获取机器人名字真实映射（robotCode → 真实名）。
     * fleet status/inventory 接口返回的 robot_name 并非编码，真实名只在管理列表接口。
     */
    Map<String, String> fetchRobotNameMap();

    /**
     * 获取机器人 SLAM 地图标识映射（robotCode → current_map_code，管理列表接口），
     * 用于强一致地图校验（新版本禁止派发旧地图，一致的地图一致性校验）。
     */
    Map<String, String> fetchRobotMapCodeMap();

    /**
     * 获取机器人静态简况（管理列表接口：SLAM 地图标识 + 本体充电标记）。
     * bodyCharging 用于充电接管判定（机器人自动开始充电时接管等待）。
     */
    Map<String, RobotProfile> fetchRobotProfiles();

    /** 机器人简况（接口可稳定扩展的字段载体）。 */
    record RobotProfile(String mapCode, Boolean bodyCharging) {
    }

    /** 状态帧查询（robotName 为空时返回全车队）。 */
    List<RmsRobotStatus> fetchStatus(String fleetName, String robotName);

    RmsCommandResult navigate(NavigateCommand command);

    RmsCommandResult startActivity(ActivityCommand command);

    RmsCommandResult stop(StopCommand command);

    RmsCommandResult pauseTask(TaskControlCommand command);

    RmsCommandResult resumeTask(TaskControlCommand command);

    RmsCommandResult ackCompletion(String robotCode, String completionId);
}
