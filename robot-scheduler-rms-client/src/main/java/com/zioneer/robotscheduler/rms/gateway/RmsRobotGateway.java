package com.zioneer.robotscheduler.rms.gateway;

import com.zioneer.robotscheduler.core.fleet.ActivityCommand;
import com.zioneer.robotscheduler.core.fleet.NavigateCommand;
import com.zioneer.robotscheduler.core.fleet.RobotCmdResult;
import com.zioneer.robotscheduler.core.fleet.RobotGateway;
import com.zioneer.robotscheduler.core.fleet.StopCommand;
import com.zioneer.robotscheduler.core.fleet.TaskControlCommand;
import com.zioneer.robotscheduler.rms.client.RobotManagementClient;
import com.zioneer.robotscheduler.rms.client.model.RmsCommandResult;
import lombok.RequiredArgsConstructor;

import java.util.Map;

/**
 * RobotGateway 端口的 RMS 适配：core 的命令三态 ↔ RMS 命令三态的直映射。
 *
 * <p>命令重试/串行/generation 取消策略在 core 命令执行器实现，本类保持单次调用的轻量转发
 * （命令 bean 直传，无需字段搬运）。</p>
 */
@RequiredArgsConstructor
public class RmsRobotGateway implements RobotGateway {

    private final RobotManagementClient client;

    @Override
    public RobotCmdResult navigate(NavigateCommand command) {
        return map(client.navigate(command));
    }

    @Override
    public RobotCmdResult startActivity(ActivityCommand command) {
        return map(client.startActivity(command));
    }

    @Override
    public RobotCmdResult stop(StopCommand command) {
        return map(client.stop(command));
    }

    @Override
    public RobotCmdResult pauseTask(TaskControlCommand command) {
        return map(client.pauseTask(command));
    }

    @Override
    public RobotCmdResult resumeTask(TaskControlCommand command) {
        return map(client.resumeTask(command));
    }

    @Override
    public RobotCmdResult ackCompletion(String robotCode, String completionId) {
        return map(client.ackCompletion(robotCode, completionId));
    }

    @Override
    public Map<String, Object> lastActivityResult(String robotCode) {
        // TODO(P2): 缓存最近一次 start-activity 的 path 覆写数据
        return Map.of();
    }

    private RobotCmdResult map(RmsCommandResult result) {
        if (result.isAccepted()) {
            return RobotCmdResult.SUCCESS;
        }
        return result.isRetryable() ? RobotCmdResult.RETRY : RobotCmdResult.IMPOSSIBLE;
    }
}
