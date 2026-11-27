package com.zioneer.robotscheduler.core.fleet;

import java.util.Map;

/**
 * 机器人命令网关端口（对齐原 fleet adapter 的 RobotAPI：8 端点收敛为 5 命令 + 1 回执确认）。
 *
 * <p>实现放 rms-client 模块（HTTP）与 Mock 提供（本地开发/契约测试用）；
 * 命令重试、每机器人串行、generation 取消等执行策略在 core 命令执行器统一处理，
 * 实现类只保证单次调用的超时与三态映射。</p>
 *
 * <p>参数一律命令 bean（{@link NavigateCommand} 等）：接口签名稳定，字段演进只改 bean 定义。</p>
 */
public interface RobotGateway {

    /**
     * 导航命令：目标点坐标原样透传给机器人本体（导航由 RMS/机器人自主完成）。
     * speedLimit（m/s）为空不限速；description 仅对账字段（禁止模板字段，真机强校验拒绝）。
     */
    RobotCmdResult navigate(NavigateCommand command);

    /** 业务动作命令：dock/quality_inspection/charge/swap_battery 等。 */
    RobotCmdResult startActivity(ActivityCommand command);

    /** 停止命令（取消/止损）。 */
    RobotCmdResult stop(StopCommand command);

    /** 暂停业务任务（pause-task）。 */
    RobotCmdResult pauseTask(TaskControlCommand command);

    /** 恢复业务任务（resume-task）。 */
    RobotCmdResult resumeTask(TaskControlCommand command);

    /**
     * 确认完成回执（completions/{id}/ack），防止 RMS 重复推送。
     */
    RobotCmdResult ackCompletion(String robotCode, String completionId);

    /**
     * 最近一次 start-activity 的附加结果（如 RMS 返回的 path 覆写数据），无则返回空 map。
     */
    default Map<String, Object> lastActivityResult(String robotCode) {
        return Map.of();
    }
}
